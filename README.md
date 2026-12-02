# Silent Eye

**Zero-lag local Wi-Fi CCTV & hardware-encoded camera streaming server for Android**, powered by **Camera2**, **MediaCodec (H.264/AAC)**, and an embedded **Rust (Tokio + Axum)** HTTP/WebSocket + fMP4/MSE backend.

---

## Features

- **Zero-Lag Single Hardware Encode:** Streams live H.264 fMP4 over WebSockets (`/ws/video`) to any browser on your local network using Media Source Extensions (MSE), while simultaneously recording hardware-encoded MP4 (`MediaMuxer`) to phone storage.
- **Rust Native Core (`silenteye_core`):** Embedded `Tokio` + `Axum` server handling HTTP dashboard delivery, control WebSocket (`/ws`), live video (`/ws/video`), and live PCM16 audio (`/ws/audio`) via JNI (`RustServerBridge`).
- **Full Remote Camera Controls:**
  - Record Resolution (`480p` / `720p` / `1080p`), FPS (`15` / `24` / `30` / `60`), and Laptop Preview Quality (`Match Recording`, `480p`, `360p`, `Eco Keyframes`).
  - Tap-to-Focus (`FOCUS_AT`), Auto Focus toggle, OIS/EIS stabilization toggle, Zoom, Exposure (EV), ISO, and Night Mode.
  - Camera Power On/Off and Front/Back lens switching.
  - **Dual Audio Controls:** `System Mic` (hardware mic & MP4 recording audio) and `Live Voice` (low-latency `/ws/audio` Web Audio API stream to browser).
- **Stealth & Device Telemetry:**
  - Phone-wide system brightness slider (`WRITE_SETTINGS`), Auto Do Not Disturb (`ACCESS_NOTIFICATION_POLICY`), and silent background foreground service.
  - Live phone telemetry every 3 seconds: Battery %, Charging status, Temperature (°C), Free Storage (GB), and Wi-Fi RSSI (dBm).
  - Minimal phone UI that hides the local URL once a viewer connects.

---

## Tech Stack

- **Android (Kotlin):** Camera2 API, `MediaCodec` (H.264 + AAC), `MediaMuxer`, `LifecycleService`, `StateFlow`
- **Rust (`silenteye_core`):** `tokio`, `axum`, `serde`, `bytes`, custom fMP4 (`ftyp`/`moov`/`moof`/`mdat`) packager, `jni`
- **Web Dashboard:** Vanilla HTML/CSS/JS, MSE (`MediaSource`), WebSockets (`/ws`, `/ws/video`, `/ws/audio`), Web Audio API, accessible `[popover="auto"]` custom dropdowns

---

## Building

### 1. Build Rust Native Library (`arm64-v8a`)
```bash
cd rust/silenteye_core
cargo test
cargo ndk -t arm64-v8a -P 29 -o ../../app/src/main/jniLibs build --release
```

### 2. Build Android APK
```bash
./gradlew testDebugUnitTest assembleRelease
```
