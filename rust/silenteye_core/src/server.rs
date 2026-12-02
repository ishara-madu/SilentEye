use std::net::SocketAddr;
use std::sync::Arc;

use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::State;
use axum::http::{header, StatusCode};
use axum::response::{Html, IntoResponse, Response};
use axum::routing::{get, post};
use axum::Router;
use bytes::Bytes;
use tokio::sync::{broadcast, watch, Notify};

use crate::protocol::{parse_command, CommandAck};
use crate::stream_hub::H264StreamHub;

pub type CommandCallback = Arc<dyn Fn(&str) -> String + Send + Sync>;
pub type ViewerChangeCallback = Arc<dyn Fn(usize) + Send + Sync>;
pub type KeyframeRequestCallback = Arc<dyn Fn() + Send + Sync>;

#[derive(Clone)]
pub struct ServerAppState {
    pub html: Arc<String>,
    pub logo_png: Bytes,
    pub state_rx: watch::Receiver<String>,
    pub ack_tx: broadcast::Sender<String>,
    pub hub: Arc<H264StreamHub>,
    pub on_command: CommandCallback,
    pub on_viewers_changed: ViewerChangeCallback,
    pub on_request_keyframe: KeyframeRequestCallback,
}

pub async fn run_http_server(
    port: u16,
    app_state: ServerAppState,
    shutdown: Arc<Notify>,
) -> Result<(), String> {
    let app = Router::new()
        .route("/", get(index_handler))
        .route("/logo.png", get(logo_handler))
        .route("/api/status", get(status_handler))
        .route("/api/command", post(command_http_handler))
        .route("/ws", get(ws_control_handler))
        .route("/ws/video", get(ws_video_handler))
        .route("/ws/audio", get(ws_audio_handler))
        .with_state(app_state);

    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .map_err(|e| format!("Failed to bind {addr}: {e}"))?;

    axum::serve(listener, app)
        .with_graceful_shutdown(async move {
            shutdown.notified().await;
        })
        .await
        .map_err(|e| format!("Server error: {e}"))
}

async fn index_handler(State(state): State<ServerAppState>) -> Response {
    (
        [
            (header::CACHE_CONTROL, "no-store"),
            (header::CONTENT_TYPE, "text/html; charset=utf-8"),
        ],
        Html(state.html.as_str().to_owned()),
    )
        .into_response()
}

async fn logo_handler(State(state): State<ServerAppState>) -> Response {
    if state.logo_png.is_empty() {
        return StatusCode::NOT_FOUND.into_response();
    }
    (
        StatusCode::OK,
        [
            (header::CACHE_CONTROL, "public, max-age=3600"),
            (header::CONTENT_TYPE, "image/png"),
        ],
        state.logo_png.clone(),
    )
        .into_response()
}

async fn status_handler(State(state): State<ServerAppState>) -> Response {
    let json = state.state_rx.borrow().clone();
    (
        StatusCode::OK,
        [
            (header::CACHE_CONTROL, "no-store"),
            (header::CONTENT_TYPE, "application/json; charset=utf-8"),
        ],
        json,
    )
        .into_response()
}

async fn command_http_handler(State(state): State<ServerAppState>, body: String) -> Response {
    if let Err(err) = parse_command(&body) {
        let ack = serde_json::to_string(&CommandAck::err("UNKNOWN", err)).unwrap_or_default();
        return (
            StatusCode::BAD_REQUEST,
            [(header::CONTENT_TYPE, "application/json; charset=utf-8")],
            ack,
        )
            .into_response();
    }

    let on_cmd = Arc::clone(&state.on_command);
    let resp_json = tokio::task::spawn_blocking(move || on_cmd(&body))
        .await
        .unwrap_or_else(|e| {
            serde_json::to_string(&CommandAck::err("INTERNAL", e.to_string())).unwrap_or_default()
        });

    (
        StatusCode::OK,
        [
            (header::CACHE_CONTROL, "no-store"),
            (header::CONTENT_TYPE, "application/json; charset=utf-8"),
        ],
        resp_json,
    )
        .into_response()
}

async fn ws_control_handler(
    ws: WebSocketUpgrade,
    State(state): State<ServerAppState>,
) -> impl IntoResponse {
    ws.on_upgrade(move |socket| handle_control_socket(socket, state))
}

async fn handle_control_socket(mut socket: WebSocket, state: ServerAppState) {
    let mut state_rx = state.state_rx.clone();
    let mut ack_rx = state.ack_tx.subscribe();

    // Send initial state immediately.
    let initial = state_rx.borrow().clone();
    if socket.send(Message::Text(initial.into())).await.is_err() {
        return;
    }

    loop {
        tokio::select! {
            changed = state_rx.changed() => {
                if changed.is_err() {
                    break;
                }
                let latest = state_rx.borrow().clone();
                if socket.send(Message::Text(latest.into())).await.is_err() {
                    break;
                }
            }
            ack = ack_rx.recv() => {
                if let Ok(ack_json) = ack {
                    if socket.send(Message::Text(ack_json.into())).await.is_err() {
                        break;
                    }
                }
            }
            incoming = socket.recv() => {
                match incoming {
                    Some(Ok(Message::Text(text))) => {
                        let text_str = text.as_str().to_owned();
                        if let Err(err) = parse_command(&text_str) {
                            let err_json = serde_json::to_string(&CommandAck::err("UNKNOWN", err)).unwrap_or_default();
                            if socket.send(Message::Text(err_json.into())).await.is_err() {
                                break;
                            }
                            continue;
                        }
                        if text_str.contains("\"PING\"") {
                            let pong = serde_json::json!({"type": "PONG"}).to_string();
                            if socket.send(Message::Text(pong.into())).await.is_err() {
                                break;
                            }
                            continue;
                        }
                        let on_cmd = Arc::clone(&state.on_command);
                        let resp = tokio::task::spawn_blocking(move || on_cmd(&text_str)).await;
                        if let Ok(ack_or_state) = resp {
                            if !ack_or_state.is_empty() && socket.send(Message::Text(ack_or_state.into())).await.is_err() {
                                break;
                            }
                        }
                    }
                    Some(Ok(Message::Close(_))) | None => break,
                    Some(Ok(_)) => {}
                    Some(Err(_)) => break,
                }
            }
        }
    }
}

async fn ws_video_handler(
    ws: WebSocketUpgrade,
    State(state): State<ServerAppState>,
) -> impl IntoResponse {
    ws.on_upgrade(move |socket| handle_video_socket(socket, state))
}

async fn handle_video_socket(mut socket: WebSocket, state: ServerAppState) {
    let viewers = state.hub.register_viewer();
    (state.on_viewers_changed)(viewers);
    (state.on_request_keyframe)();

    let (init_opt, mut rx) = state.hub.subscribe();
    let mut current_gen = 0u64;
    let mut wait_for_keyframe = true;

    if let Some((gen_id, init_bytes)) = init_opt {
        current_gen = gen_id;
        if socket.send(Message::Binary(init_bytes)).await.is_err() {
            let rem = state.hub.unregister_viewer();
            (state.on_viewers_changed)(rem);
            return;
        }
    }

    loop {
        tokio::select! {
            pkt = rx.recv() => {
                match pkt {
                    Ok(packet) => {
                        if packet.is_init {
                            current_gen = packet.generation;
                            wait_for_keyframe = true;
                            if socket.send(Message::Binary(packet.payload)).await.is_err() {
                                break;
                            }
                            continue;
                        }
                        if packet.generation != current_gen {
                            continue;
                        }
                        if wait_for_keyframe && !packet.is_keyframe {
                            continue;
                        }
                        if packet.is_keyframe {
                            wait_for_keyframe = false;
                        }
                        if socket.send(Message::Binary(packet.payload)).await.is_err() {
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {
                        // Drop stale frames cleanly and resync at next IDR keyframe.
                        wait_for_keyframe = true;
                    }
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            incoming = socket.recv() => {
                match incoming {
                    Some(Ok(Message::Close(_))) | None | Some(Err(_)) => break,
                    Some(Ok(_)) => {}
                }
            }
        }
    }

    let rem = state.hub.unregister_viewer();
    (state.on_viewers_changed)(rem);
}

async fn ws_audio_handler(
    ws: WebSocketUpgrade,
    State(state): State<ServerAppState>,
) -> impl IntoResponse {
    ws.on_upgrade(move |socket| handle_audio_socket(socket, state))
}

async fn handle_audio_socket(mut socket: WebSocket, state: ServerAppState) {
    let mut rx = state.hub.subscribe_audio();
    loop {
        tokio::select! {
            pkt = rx.recv() => {
                match pkt {
                    Ok(pcm_bytes) => {
                        if socket.send(Message::Binary(pcm_bytes)).await.is_err() {
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            incoming = socket.recv() => {
                match incoming {
                    Some(Ok(Message::Close(_))) | None | Some(Err(_)) => break,
                    Some(Ok(_)) => {}
                }
            }
        }
    }
}
