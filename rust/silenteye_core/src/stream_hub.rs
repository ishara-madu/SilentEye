use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use bytes::{BufMut, Bytes, BytesMut};
use tokio::sync::broadcast;

use crate::fmp4;

/// Binary WebSocket message tags for `/ws/video`
pub const TAG_INIT_SEGMENT: u8 = 0x01;
pub const TAG_MEDIA_FRAGMENT: u8 = 0x02;

#[derive(Debug, Clone)]
pub struct VideoBroadcastPacket {
    pub generation: u64,
    pub is_init: bool,
    pub is_keyframe: bool,
    pub payload: Bytes,
}

#[derive(Debug, Clone)]
struct CodecState {
    generation: u64,
    codec: String,
    width: u32,
    height: u32,
    init_packet: Option<Bytes>,
    seq_number: u32,
    first_pts_us: Option<i64>,
    last_pts_us: i64,
    last_dts_90k: u64,
}

impl Default for CodecState {
    fn default() -> Self {
        Self {
            generation: 0,
            codec: "avc1.42E01F".to_string(),
            width: 1280,
            height: 720,
            init_packet: None,
            seq_number: 0,
            first_pts_us: None,
            last_pts_us: 0,
            last_dts_90k: 0,
        }
    }
}

/// Manages incoming H.264 packets from Android's hardware `MediaCodec`, packages them into
/// fMP4 init/media segments, and broadcasts them to all `/ws/video` MSE browser clients.
pub struct H264StreamHub {
    tx: broadcast::Sender<VideoBroadcastPacket>,
    audio_tx: broadcast::Sender<Bytes>,
    codec_state: Mutex<CodecState>,
    viewer_count: AtomicUsize,
    eco_keyframes_only: AtomicBool,
    stream_width: AtomicU32,
    stream_height: AtomicU32,
    expected_fps: AtomicU32,
    packet_counter: AtomicU64,
}

impl H264StreamHub {
    pub fn new() -> Arc<Self> {
        let (tx, _) = broadcast::channel(64);
        let (audio_tx, _) = broadcast::channel(64);
        Arc::new(Self {
            tx,
            audio_tx,
            codec_state: Mutex::new(CodecState::default()),
            viewer_count: AtomicUsize::new(0),
            eco_keyframes_only: AtomicBool::new(false),
            stream_width: AtomicU32::new(1280),
            stream_height: AtomicU32::new(720),
            expected_fps: AtomicU32::new(30),
            packet_counter: AtomicU64::new(0),
        })
    }

    pub fn set_stream_dimensions(&self, width: u32, height: u32, fps: u32) {
        self.stream_width.store(width.max(16), Ordering::Relaxed);
        self.stream_height.store(height.max(16), Ordering::Relaxed);
        self.expected_fps.store(fps.clamp(1, 60), Ordering::Relaxed);
    }

    pub fn set_eco_keyframes_only(&self, eco: bool) {
        self.eco_keyframes_only.store(eco, Ordering::Relaxed);
    }

    pub fn reset_stream(&self) {
        let mut guard = self.codec_state.lock().unwrap();
        guard.generation += 1;
        guard.init_packet = None;
        guard.seq_number = 0;
        guard.first_pts_us = None;
        guard.last_pts_us = 0;
        guard.last_dts_90k = 0;
    }

    pub fn register_viewer(&self) -> usize {
        self.viewer_count.fetch_add(1, Ordering::SeqCst) + 1
    }

    pub fn unregister_viewer(&self) -> usize {
        self.viewer_count
            .fetch_update(Ordering::SeqCst, Ordering::SeqCst, |v| Some(v.saturating_sub(1)))
            .map(|prev| prev.saturating_sub(1))
            .unwrap_or(0)
    }

    #[allow(dead_code)]
    pub fn viewer_count(&self) -> usize {
        self.viewer_count.load(Ordering::SeqCst)
    }

    pub fn subscribe(&self) -> (Option<(u64, Bytes)>, broadcast::Receiver<VideoBroadcastPacket>) {
        let guard = self.codec_state.lock().unwrap();
        let init = guard.init_packet.clone().map(|p| (guard.generation, p));
        let rx = self.tx.subscribe();
        (init, rx)
    }

    pub fn subscribe_audio(&self) -> broadcast::Receiver<Bytes> {
        self.audio_tx.subscribe()
    }

    pub fn push_audio_pcm(&self, data: &[u8]) {
        if data.is_empty() || self.audio_tx.receiver_count() == 0 {
            return;
        }
        let _ = self.audio_tx.send(Bytes::copy_from_slice(data));
    }

    /// Processes a hardware-encoded H.264 Annex-B buffer from `MediaCodec`.
    pub fn push_h264_packet(&self, data: &[u8], pts_us: i64, is_config: bool, is_keyframe: bool) {
        if data.is_empty() {
            return;
        }
        self.packet_counter.fetch_add(1, Ordering::Relaxed);

        let width = self.stream_width.load(Ordering::Relaxed);
        let height = self.stream_height.load(Ordering::Relaxed);
        let fps = self.expected_fps.load(Ordering::Relaxed).max(1);

        let mut guard = self.codec_state.lock().unwrap();

        // Check for SPS/PPS either in explicit CODEC_CONFIG buffer or in-band with IDR.
        if is_config || is_keyframe {
            if let Some((sps, pps)) = fmp4::extract_sps_pps(data) {
                let codec = fmp4::avc_codec_string(&sps);
                let dims_changed = guard.width != width || guard.height != height || guard.codec != codec;
                if guard.init_packet.is_none() || is_config || dims_changed {
                    guard.generation += 1;
                    guard.codec = codec.clone();
                    guard.width = width;
                    guard.height = height;
                    guard.seq_number = 0;
                    guard.first_pts_us = None;
                    guard.last_pts_us = 0;
                    guard.last_dts_90k = 0;

                    let init_moov = fmp4::build_init_segment(&sps, &pps, width, height, 90_000);
                    let wrapped = wrap_init_packet(&codec, &init_moov);
                    guard.init_packet = Some(wrapped.clone());
                    let generation = guard.generation;
                    let _ = self.tx.send(VideoBroadcastPacket {
                        generation,
                        is_init: true,
                        is_keyframe: true,
                        payload: wrapped,
                    });
                }
            }
        }

        if is_config {
            return;
        }

        // Wait until we have a valid init segment (`ftyp` + `moov`) before sending fragments.
        if guard.init_packet.is_none() {
            return;
        }

        // In Eco Keyframes mode, only forward IDR keyframes to minimize Wi-Fi bandwidth during recording.
        let eco = self.eco_keyframes_only.load(Ordering::Relaxed);
        if eco && !is_keyframe {
            return;
        }

        let avcc = fmp4::annex_b_to_avcc_sample(data);
        if avcc.is_empty() {
            return;
        }

        let first_pts = match guard.first_pts_us {
            Some(p) => p,
            None => {
                guard.first_pts_us = Some(pts_us);
                guard.last_pts_us = pts_us;
                pts_us
            }
        };

        let rel_us = (pts_us - first_pts).max(0) as u64;
        let dts_90k = (rel_us * 90) / 1000;
        let default_dur = if eco { 90_000 } else { (90_000 / fps).max(1) };

        let (base_dts, duration) = if guard.seq_number == 0 {
            (0u64, default_dur)
        } else if dts_90k > guard.last_dts_90k {
            let delta = (dts_90k - guard.last_dts_90k).clamp(1, 180_000) as u32;
            (guard.last_dts_90k + delta as u64, delta)
        } else {
            (guard.last_dts_90k + default_dur as u64, default_dur)
        };

        guard.seq_number = guard.seq_number.wrapping_add(1);
        guard.last_pts_us = pts_us;
        guard.last_dts_90k = base_dts;

        let frag = fmp4::build_media_fragment(
            guard.seq_number,
            base_dts,
            duration,
            is_keyframe,
            &avcc,
        );
        let wrapped = wrap_fragment_packet(is_keyframe, &frag);
        let generation = guard.generation;
        let _ = self.tx.send(VideoBroadcastPacket {
            generation,
            is_init: false,
            is_keyframe,
            payload: wrapped,
        });
    }
}

fn wrap_init_packet(codec: &str, init_bytes: &Bytes) -> Bytes {
    let codec_bytes = codec.as_bytes();
    let codec_len = codec_bytes.len().min(255);
    let mut buf = BytesMut::with_capacity(2 + codec_len + init_bytes.len());
    buf.put_u8(TAG_INIT_SEGMENT);
    buf.put_u8(codec_len as u8);
    buf.put_slice(&codec_bytes[..codec_len]);
    buf.put_slice(init_bytes);
    buf.freeze()
}

fn wrap_fragment_packet(is_keyframe: bool, frag_bytes: &Bytes) -> Bytes {
    let mut buf = BytesMut::with_capacity(2 + frag_bytes.len());
    buf.put_u8(TAG_MEDIA_FRAGMENT);
    buf.put_u8(if is_keyframe { 1 } else { 0 });
    buf.put_slice(frag_bytes);
    buf.freeze()
}
