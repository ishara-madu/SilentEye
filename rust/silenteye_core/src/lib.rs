mod fmp4;
mod protocol;
mod server;
mod stream_hub;

use std::sync::{Arc, Mutex, OnceLock};

use android_logger::Config;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{Global, JByteArray, JByteBuffer, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use jni::{jni_sig, jni_str, Env, EnvUnowned, JavaVM};
use log::{error, info, LevelFilter};
use tokio::runtime::Runtime;
use tokio::sync::{broadcast, watch, Notify};

use crate::server::{run_http_server, ServerAppState};
use crate::stream_hub::H264StreamHub;

struct NativeContext {
    runtime: Runtime,
    shutdown: Arc<Notify>,
    state_tx: watch::Sender<String>,
    ack_tx: broadcast::Sender<String>,
    hub: Arc<H264StreamHub>,
}

static SERVER_CTX: OnceLock<Mutex<Option<NativeContext>>> = OnceLock::new();
static LOGGER_INIT: OnceLock<()> = OnceLock::new();

fn ctx_slot() -> &'static Mutex<Option<NativeContext>> {
    SERVER_CTX.get_or_init(|| Mutex::new(None))
}

fn init_logger_once() {
    LOGGER_INIT.get_or_init(|| {
        android_logger::init_once(
            Config::default()
                .with_max_level(LevelFilter::Info)
                .with_tag("SilentEyeRust"),
        );
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_pixeleye_silenteye_server_RustServerBridge_nativeStartServer<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    port: jint,
    html: JString<'caller>,
    logo_bytes: JByteArray<'caller>,
    callback: JObject<'caller>,
) -> jboolean {
    init_logger_once();

    let outcome = unowned_env.with_env(|env| -> Result<jboolean, jni::errors::Error> {
        let html_str = html.to_string();
        let logo_vec = env.convert_byte_array(&logo_bytes).unwrap_or_default();
        let vm: JavaVM = env.get_java_vm()?;
        let callback_ref: Global<JObject<'static>> = env.new_global_ref(callback)?;
        let callback_arc = Arc::new(callback_ref);

        let mut slot = ctx_slot().lock().unwrap();
        if slot.is_some() {
            info!("SilentEye Rust server already running");
            return Ok(true);
        }

        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .expect("Failed to create Tokio runtime");

        let (state_tx, state_rx) = watch::channel("{\"type\":\"STATE\",\"status\":\"IDLE\"}".to_string());
        let (ack_tx, _) = broadcast::channel(32);
        let hub = H264StreamHub::new();
        let shutdown = Arc::new(Notify::new());

        let vm_cmd = vm.clone();
        let cb_cmd = Arc::clone(&callback_arc);
        let on_command = Arc::new(move |json_cmd: &str| -> String {
            call_kotlin_command(&vm_cmd, cb_cmd.as_obj(), json_cmd)
        });

        let vm_viewers = vm.clone();
        let cb_viewers = Arc::clone(&callback_arc);
        let on_viewers_changed = Arc::new(move |count: usize| {
            call_kotlin_viewers(&vm_viewers, cb_viewers.as_obj(), count as jint);
        });

        let vm_kf = vm.clone();
        let cb_kf = Arc::clone(&callback_arc);
        let on_request_keyframe = Arc::new(move || {
            call_kotlin_keyframe(&vm_kf, cb_kf.as_obj());
        });

        let app_state = ServerAppState {
            html: Arc::new(html_str),
            logo_png: bytes::Bytes::from(logo_vec),
            state_rx,
            ack_tx: ack_tx.clone(),
            hub: Arc::clone(&hub),
            on_command,
            on_viewers_changed,
            on_request_keyframe,
        };

        let shutdown_clone = Arc::clone(&shutdown);
        let listen_port = port.clamp(1, 65535) as u16;
        runtime.spawn(async move {
            info!("Starting SilentEye Rust Axum server on 0.0.0.0:{listen_port}");
            if let Err(err) = run_http_server(listen_port, app_state, shutdown_clone).await {
                error!("Rust server exited with error: {err}");
            }
        });

        *slot = Some(NativeContext {
            runtime,
            shutdown,
            state_tx,
            ack_tx,
            hub,
        });

        Ok(true)
    });

    outcome.resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_pixeleye_silenteye_server_RustServerBridge_nativeStopServer<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    let outcome = unowned_env.with_env(|_env| -> Result<(), jni::errors::Error> {
        let taken = {
            let mut slot = ctx_slot().lock().unwrap();
            slot.take()
        };
        if let Some(ctx) = taken {
            info!("Stopping SilentEye Rust Axum server");
            ctx.shutdown.notify_waiters();
            ctx.runtime.shutdown_timeout(std::time::Duration::from_millis(800));
        }
        Ok(())
    });
    outcome.resolve::<ThrowRuntimeExAndDefault>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_pixeleye_silenteye_server_RustServerBridge_nativeUpdateState<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    state_json: JString<'caller>,
) {
    let outcome = unowned_env.with_env(|_env| -> Result<(), jni::errors::Error> {
        let json = state_json.to_string();
        if let Some(ctx) = ctx_slot().lock().unwrap().as_ref() {
            let _ = ctx.state_tx.send(json);
        }
        Ok(())
    });
    outcome.resolve::<ThrowRuntimeExAndDefault>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_pixeleye_silenteye_server_RustServerBridge_nativePushAck<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    ack_json: JString<'caller>,
) {
    let outcome = unowned_env.with_env(|_env| -> Result<(), jni::errors::Error> {
        let json = ack_json.to_string();
        if let Some(ctx) = ctx_slot().lock().unwrap().as_ref() {
            let _ = ctx.ack_tx.send(json);
        }
        Ok(())
    });
    outcome.resolve::<ThrowRuntimeExAndDefault>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_pixeleye_silenteye_server_RustServerBridge_nativeConfigureStream<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    width: jint,
    height: jint,
    fps: jint,
    eco_keyframes_only: jboolean,
    reset_stream: jboolean,
) {
    let outcome = unowned_env.with_env(|_env| -> Result<(), jni::errors::Error> {
        if let Some(ctx) = ctx_slot().lock().unwrap().as_ref() {
            ctx.hub.set_stream_dimensions(width.max(16) as u32, height.max(16) as u32, fps.max(1) as u32);
            ctx.hub.set_eco_keyframes_only(eco_keyframes_only);
            if reset_stream {
                ctx.hub.reset_stream();
            }
        }
        Ok(())
    });
    outcome.resolve::<ThrowRuntimeExAndDefault>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_pixeleye_silenteye_server_RustServerBridge_nativePushDirectVideoBuffer<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    direct_buf: JByteBuffer<'caller>,
    offset: jint,
    size: jint,
    pts_us: jlong,
    is_config: jboolean,
    is_keyframe: jboolean,
) {
    let outcome = unowned_env.with_env(|env| -> Result<(), jni::errors::Error> {
        if size <= 0 {
            return Ok(());
        }
        let ptr = env.get_direct_buffer_address(&direct_buf)?;
        let cap = env.get_direct_buffer_capacity(&direct_buf)?;
        let start = offset.max(0) as usize;
        let len = size as usize;
        if start.saturating_add(len) > cap {
            return Ok(());
        }
        let slice = unsafe { std::slice::from_raw_parts(ptr.add(start), len) };
        if let Some(ctx) = ctx_slot().lock().unwrap().as_ref() {
            ctx.hub.push_h264_packet(slice, pts_us, is_config, is_keyframe);
        }
        Ok(())
    });
    outcome.resolve::<ThrowRuntimeExAndDefault>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_pixeleye_silenteye_server_RustServerBridge_nativePushVideoBytes<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    data: JByteArray<'caller>,
    size: jint,
    pts_us: jlong,
    is_config: jboolean,
    is_keyframe: jboolean,
) {
    let outcome = unowned_env.with_env(|env| -> Result<(), jni::errors::Error> {
        if size <= 0 {
            return Ok(());
        }
        let vec = env.convert_byte_array(&data)?;
        let len = (size as usize).min(vec.len());
        if let Some(ctx) = ctx_slot().lock().unwrap().as_ref() {
            ctx.hub.push_h264_packet(&vec[..len], pts_us, is_config, is_keyframe);
        }
        Ok(())
    });
    outcome.resolve::<ThrowRuntimeExAndDefault>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_pixeleye_silenteye_server_RustServerBridge_nativePushAudioPcm<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    data: JByteArray<'caller>,
    size: jint,
) {
    let outcome = unowned_env.with_env(|env| -> Result<(), jni::errors::Error> {
        if size <= 0 {
            return Ok(());
        }
        let vec = env.convert_byte_array(&data)?;
        let len = (size as usize).min(vec.len());
        if let Some(ctx) = ctx_slot().lock().unwrap().as_ref() {
            ctx.hub.push_audio_pcm(&vec[..len]);
        }
        Ok(())
    });
    outcome.resolve::<ThrowRuntimeExAndDefault>();
}

fn call_kotlin_command(vm: &JavaVM, callback: &JObject<'_>, cmd_json: &str) -> String {
    let result = vm.attach_current_thread(|env: &mut Env<'_>| -> Result<String, jni::errors::Error> {
        let j_cmd = JString::from_str(env, cmd_json)?;
        let ret = env.call_method(
            callback,
            jni_str!("onRemoteCommand"),
            jni_sig!("(Ljava/lang/String;)Ljava/lang/String;"),
            &[JValue::Object(j_cmd.as_ref())],
        )?;
        let ret_obj = ret.l()?;
        let ret_str = env.cast_local::<JString>(ret_obj)?;
        Ok(ret_str.to_string())
    });

    match result {
        Ok(s) => s,
        Err(e) => {
            error!("JNI onRemoteCommand call failed: {e}");
            String::new()
        }
    }
}

fn call_kotlin_viewers(vm: &JavaVM, callback: &JObject<'_>, count: jint) {
    let _ = vm.attach_current_thread(|env: &mut Env<'_>| -> Result<(), jni::errors::Error> {
        env.call_method(
            callback,
            jni_str!("onViewerCountChanged"),
            jni_sig!("(I)V"),
            &[JValue::Int(count)],
        )?;
        Ok(())
    });
}

fn call_kotlin_keyframe(vm: &JavaVM, callback: &JObject<'_>) {
    let _ = vm.attach_current_thread(|env: &mut Env<'_>| -> Result<(), jni::errors::Error> {
        env.call_method(
            callback,
            jni_str!("onRequestKeyFrame"),
            jni_sig!("()V"),
            &[],
        )?;
        Ok(())
    });
}
