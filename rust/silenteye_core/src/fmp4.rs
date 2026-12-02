use bytes::{BufMut, Bytes, BytesMut};

/// Splits an Annex-B byte stream (`00 00 00 01` or `00 00 01` start codes) into individual NAL units.
pub fn split_annex_b_nals(data: &[u8]) -> Vec<&[u8]> {
    let mut nals = Vec::new();
    let len = data.len();
    let mut i = 0;
    let mut current_start: Option<usize> = None;

    while i < len {
        let start_code_len = if i + 3 < len && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1 {
            4
        } else if i + 2 < len && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            3
        } else {
            0
        };

        if start_code_len > 0 {
            if let Some(start) = current_start {
                if i > start {
                    nals.push(&data[start..i]);
                }
            }
            i += start_code_len;
            current_start = Some(i);
        } else {
            i += 1;
        }
    }

    if let Some(start) = current_start {
        if start < len {
            nals.push(&data[start..len]);
        }
    } else if !data.is_empty() {
        // Fallback if caller already passed a single raw NAL without start code.
        nals.push(data);
    }

    nals
}

/// Extracts `(sps, pps)` from Annex-B codec config bytes (`NAL type 7` and `NAL type 8`).
pub fn extract_sps_pps(annex_b: &[u8]) -> Option<(Vec<u8>, Vec<u8>)> {
    let mut sps: Option<Vec<u8>> = None;
    let mut pps: Option<Vec<u8>> = None;

    for nal in split_annex_b_nals(annex_b) {
        if nal.is_empty() {
            continue;
        }
        match nal[0] & 0x1F {
            7 => sps = Some(nal.to_vec()),
            8 => pps = Some(nal.to_vec()),
            _ => {}
        }
    }

    match (sps, pps) {
        (Some(s), Some(p)) if s.len() >= 4 => Some((s, p)),
        _ => None,
    }
}

/// Computes the RFC 6381 codec string (e.g. `avc1.42E01F`) from an H.264 SPS NAL unit.
pub fn avc_codec_string(sps: &[u8]) -> String {
    if sps.len() >= 4 {
        format!("avc1.{:02X}{:02X}{:02X}", sps[1], sps[2], sps[3])
    } else {
        "avc1.42E01E".to_string()
    }
}

/// Converts Annex-B frame bytes into AVCC (`[4-byte BE length][NAL]`), omitting SPS/PPS/AUD.
pub fn annex_b_to_avcc_sample(annex_b: &[u8]) -> Vec<u8> {
    let nals = split_annex_b_nals(annex_b);
    let mut out = Vec::with_capacity(annex_b.len() + 16);
    for nal in nals {
        if nal.is_empty() {
            continue;
        }
        let nal_type = nal[0] & 0x1F;
        // Strip SPS (7), PPS (8), and Access Unit Delimiter (9) from sample mdat payload.
        if matches!(nal_type, 7 | 8 | 9) {
            continue;
        }
        let len_u32 = nal.len() as u32;
        out.extend_from_slice(&len_u32.to_be_bytes());
        out.extend_from_slice(nal);
    }
    out
}

fn write_box(out: &mut BytesMut, box_type: &[u8; 4], body: impl FnOnce(&mut BytesMut)) {
    let start = out.len();
    out.put_u32(0); // placeholder size
    out.put_slice(box_type);
    body(out);
    let size = (out.len() - start) as u32;
    out[start..start + 4].copy_from_slice(&size.to_be_bytes());
}

fn write_full_box(
    out: &mut BytesMut,
    box_type: &[u8; 4],
    version: u8,
    flags: u32,
    body: impl FnOnce(&mut BytesMut),
) {
    write_box(out, box_type, |b| {
        b.put_u8(version);
        b.put_u8(((flags >> 16) & 0xFF) as u8);
        b.put_u8(((flags >> 8) & 0xFF) as u8);
        b.put_u8((flags & 0xFF) as u8);
        body(b);
    });
}

/// Builds an ISO BMFF fMP4 initialization segment (`ftyp` + `moov`) suitable for Media Source Extensions.
pub fn build_init_segment(sps: &[u8], pps: &[u8], width: u32, height: u32, timescale: u32) -> Bytes {
    let mut out = BytesMut::with_capacity(512);

    // ftyp
    write_box(&mut out, b"ftyp", |b| {
        b.put_slice(b"iso5");
        b.put_u32(0x0000_0200);
        b.put_slice(b"iso5");
        b.put_slice(b"iso6");
        b.put_slice(b"mp41");
    });

    // moov
    write_box(&mut out, b"moov", |moov| {
        // mvhd
        write_full_box(moov, b"mvhd", 0, 0, |b| {
            b.put_u32(0); // creation_time
            b.put_u32(0); // modification_time
            b.put_u32(timescale);
            b.put_u32(0); // duration
            b.put_u32(0x0001_0000); // rate 1.0
            b.put_u16(0x0100); // volume 1.0
            b.put_u16(0); // reserved
            b.put_u32(0);
            b.put_u32(0);
            // identity matrix
            for &val in &[0x0001_0000u32, 0, 0, 0, 0x0001_0000, 0, 0, 0, 0x4000_0000] {
                b.put_u32(val);
            }
            for _ in 0..6 {
                b.put_u32(0); // pre_defined
            }
            b.put_u32(2); // next_track_ID
        });

        // trak
        write_box(moov, b"trak", |trak| {
            // tkhd (flags = 7: enabled | in_movie | in_preview)
            write_full_box(trak, b"tkhd", 0, 7, |b| {
                b.put_u32(0); // creation_time
                b.put_u32(0); // modification_time
                b.put_u32(1); // track_ID
                b.put_u32(0); // reserved
                b.put_u32(0); // duration
                b.put_u32(0);
                b.put_u32(0);
                b.put_u16(0); // layer
                b.put_u16(0); // alternate_group
                b.put_u16(0); // volume (video = 0)
                b.put_u16(0);
                for &val in &[0x0001_0000u32, 0, 0, 0, 0x0001_0000, 0, 0, 0, 0x4000_0000] {
                    b.put_u32(val);
                }
                b.put_u32(width << 16);
                b.put_u32(height << 16);
            });

            // mdia
            write_box(trak, b"mdia", |mdia| {
                write_full_box(mdia, b"mdhd", 0, 0, |b| {
                    b.put_u32(0);
                    b.put_u32(0);
                    b.put_u32(timescale);
                    b.put_u32(0);
                    b.put_u16(0x55C4); // language "und"
                    b.put_u16(0);
                });

                write_full_box(mdia, b"hdlr", 0, 0, |b| {
                    b.put_u32(0); // pre_defined
                    b.put_slice(b"vide");
                    b.put_u32(0);
                    b.put_u32(0);
                    b.put_u32(0);
                    b.put_slice(b"VideoHandler\0");
                });

                write_box(mdia, b"minf", |minf| {
                    write_full_box(minf, b"vmhd", 0, 1, |b| {
                        b.put_u16(0);
                        b.put_u16(0);
                        b.put_u16(0);
                        b.put_u16(0);
                    });

                    write_box(minf, b"dinf", |dinf| {
                        write_full_box(dinf, b"dref", 0, 0, |b| {
                            b.put_u32(1); // entry_count
                            write_full_box(b, b"url ", 0, 1, |_| {});
                        });
                    });

                    write_box(minf, b"stbl", |stbl| {
                        write_full_box(stbl, b"stsd", 0, 0, |b| {
                            b.put_u32(1); // entry_count
                            write_box(b, b"avc1", |avc1| {
                                for _ in 0..6 {
                                    avc1.put_u8(0); // reserved
                                }
                                avc1.put_u16(1); // data_reference_index
                                avc1.put_u16(0); // pre_defined
                                avc1.put_u16(0); // reserved
                                avc1.put_u32(0);
                                avc1.put_u32(0);
                                avc1.put_u32(0);
                                avc1.put_u16(width as u16);
                                avc1.put_u16(height as u16);
                                avc1.put_u32(0x0048_0000); // 72 dpi
                                avc1.put_u32(0x0048_0000); // 72 dpi
                                avc1.put_u32(0); // reserved
                                avc1.put_u16(1); // frame_count
                                for _ in 0..32 {
                                    avc1.put_u8(0); // compressorname
                                }
                                avc1.put_u16(0x0018); // depth 24
                                avc1.put_i16(-1); // pre_defined

                                write_box(avc1, b"avcC", |avcc| {
                                    avcc.put_u8(1); // configurationVersion
                                    avcc.put_u8(sps.get(1).copied().unwrap_or(0x42));
                                    avcc.put_u8(sps.get(2).copied().unwrap_or(0xE0));
                                    avcc.put_u8(sps.get(3).copied().unwrap_or(0x1F));
                                    avcc.put_u8(0xFF); // 4-byte NAL length size minus 1 = 3
                                    avcc.put_u8(0xE1); // 1 SPS
                                    avcc.put_u16(sps.len() as u16);
                                    avcc.put_slice(sps);
                                    avcc.put_u8(1); // 1 PPS
                                    avcc.put_u16(pps.len() as u16);
                                    avcc.put_slice(pps);
                                });
                            });
                        });

                        write_full_box(stbl, b"stts", 0, 0, |b| b.put_u32(0));
                        write_full_box(stbl, b"stsc", 0, 0, |b| b.put_u32(0));
                        write_full_box(stbl, b"stsz", 0, 0, |b| {
                            b.put_u32(0);
                            b.put_u32(0);
                        });
                        write_full_box(stbl, b"stco", 0, 0, |b| b.put_u32(0));
                    });
                });
            });
        });

        // mvex
        write_box(moov, b"mvex", |mvex| {
            write_full_box(mvex, b"trex", 0, 0, |b| {
                b.put_u32(1); // track_ID
                b.put_u32(1); // default_sample_description_index
                b.put_u32(0); // default_sample_duration
                b.put_u32(0); // default_sample_size
                b.put_u32(0x0001_0000); // default_sample_flags
            });
        });
    });

    out.freeze()
}

/// Builds a single-sample fMP4 media fragment (`moof` + `mdat`) for low-latency MSE playback.
pub fn build_media_fragment(
    sequence_number: u32,
    base_decode_time: u64,
    sample_duration: u32,
    is_keyframe: bool,
    avcc_sample: &[u8],
) -> Bytes {
    let mut out = BytesMut::with_capacity(128 + avcc_sample.len());
    let mut data_offset_pos = 0usize;

    let moof_start = out.len();
    write_box(&mut out, b"moof", |moof| {
        write_full_box(moof, b"mfhd", 0, 0, |b| {
            b.put_u32(sequence_number);
        });

        write_box(moof, b"traf", |traf| {
            // tfhd: flags = 0x020000 (default-base-is-moof)
            write_full_box(traf, b"tfhd", 0, 0x02_0000, |b| {
                b.put_u32(1); // track_ID
            });

            // tfdt: version 1 (64-bit baseMediaDecodeTime)
            write_full_box(traf, b"tfdt", 1, 0, |b| {
                b.put_u64(base_decode_time);
            });

            // trun: flags = 0x000701 (data-offset + sample-duration + sample-size + sample-flags)
            write_full_box(traf, b"trun", 0, 0x00_0701, |b| {
                b.put_u32(1); // sample_count
                data_offset_pos = b.len();
                b.put_i32(0); // placeholder for data_offset
                b.put_u32(sample_duration.max(1));
                b.put_u32(avcc_sample.len() as u32);
                let flags: u32 = if is_keyframe { 0x0200_0000 } else { 0x0101_0000 };
                b.put_u32(flags);
            });
        });
    });

    let moof_size = out.len() - moof_start;
    let data_offset = (moof_size + 8) as i32; // moof size + mdat 8-byte header
    out[data_offset_pos..data_offset_pos + 4].copy_from_slice(&data_offset.to_be_bytes());

    write_box(&mut out, b"mdat", |b| {
        b.put_slice(avcc_sample);
    });

    out.freeze()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_sps_pps_and_codec_string() {
        let annex_b = [
            0, 0, 0, 1, 0x67, 0x42, 0xE0, 0x1F, 0x8D,
            0, 0, 0, 1, 0x68, 0xCE, 0x3C, 0x80,
        ];
        let (sps, pps) = extract_sps_pps(&annex_b).unwrap();
        assert_eq!(sps, vec![0x67, 0x42, 0xE0, 0x1F, 0x8D]);
        assert_eq!(pps, vec![0x68, 0xCE, 0x3C, 0x80]);
        assert_eq!(avc_codec_string(&sps), "avc1.42E01F");
    }

    #[test]
    fn converts_annex_b_to_avcc_and_strips_sps_pps() {
        let annex_b = [
            0, 0, 0, 1, 0x67, 0x42, 0xE0, 0x1F,
            0, 0, 1, 0x65, 0x88, 0x84, 0x21,
        ];
        let avcc = annex_b_to_avcc_sample(&annex_b);
        assert_eq!(avcc, vec![0, 0, 0, 4, 0x65, 0x88, 0x84, 0x21]);
    }

    #[test]
    fn builds_valid_init_and_fragment_with_exact_data_offset() {
        let sps = [0x67, 0x42, 0xE0, 0x1F, 0x8D];
        let pps = [0x68, 0xCE, 0x3C, 0x80];
        let init = build_init_segment(&sps, &pps, 1280, 720, 90_000);
        assert_eq!(&init[4..8], b"ftyp");
        assert!(init.windows(4).any(|w| w == b"moov"));
        assert!(init.windows(4).any(|w| w == b"avcC"));

        let sample = [0, 0, 0, 4, 0x65, 0x88, 0x84, 0x21];
        let frag = build_media_fragment(1, 0, 3000, true, &sample);
        assert_eq!(&frag[4..8], b"moof");
        let moof_len = u32::from_be_bytes([frag[0], frag[1], frag[2], frag[3]]) as usize;
        assert_eq!(&frag[moof_len + 4..moof_len + 8], b"mdat");
        assert_eq!(&frag[moof_len + 8..], &sample);
    }
}
