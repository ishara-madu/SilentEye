use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum PreviewQuality {
    #[serde(rename = "DIRECT")]
    Direct,
    #[serde(rename = "MEDIUM_480P")]
    Medium480p,
    #[serde(rename = "LOW_360P")]
    Low360p,
    #[serde(rename = "ECO_KEYFRAMES")]
    EcoKeyframes,
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(tag = "command", rename_all = "SCREAMING_SNAKE_CASE")]
pub enum RemoteCommand {
    StartRecord,
    StopRecord,
    SwitchCamera,
    SetCamera {
        facing: String,
    },
    SetZoom {
        zoom: f32,
    },
    SetRecordConfig {
        resolution: String,
        fps: u32,
    },
    SetPreviewQuality {
        quality: PreviewQuality,
    },
    SetNightMode {
        enabled: bool,
    },
    SetIso {
        iso: i32,
    },
    #[serde(alias = "SET_AUTO_FOCUS")]
    SetAutoFocus {
        enabled: bool,
    },
    SetCameraPower {
        enabled: bool,
    },
    SetScreenBrightness {
        brightness: i32,
    },
    SetAudioEnabled {
        enabled: bool,
    },
    SetLiveAudioEnabled {
        enabled: bool,
    },
    SetEv {
        ev: f32,
    },
    SetStabilization {
        enabled: bool,
    },
    FocusAt {
        x: f32,
        y: f32,
    },
    Ping,
}

#[derive(Debug, Clone, Serialize)]
pub struct CommandAck {
    #[serde(rename = "type")]
    pub msg_type: &'static str,
    pub ok: bool,
    pub command: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

impl CommandAck {
    #[allow(dead_code)]
    pub fn ok(command: impl Into<String>, message: Option<String>) -> Self {
        Self {
            msg_type: "ACK",
            ok: true,
            command: command.into(),
            message,
        }
    }

    pub fn err(command: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            msg_type: "ERROR",
            ok: false,
            command: command.into(),
            message: Some(message.into()),
        }
    }
}

pub fn parse_command(raw: &str) -> Result<RemoteCommand, String> {
    let cmd: RemoteCommand = serde_json::from_str(raw)
        .map_err(|e| format!("Invalid command JSON: {e}"))?;

    match &cmd {
        RemoteCommand::SetZoom { zoom } => {
            if !zoom.is_finite() || *zoom <= 0.0 {
                return Err("Zoom must be a positive finite number".into());
            }
        }
        RemoteCommand::SetRecordConfig { resolution, fps } => {
            let r = resolution.trim().to_ascii_uppercase();
            if !matches!(r.as_str(), "LOW" | "MEDIUM" | "HIGH" | "480P" | "720P" | "1080P") {
                return Err(format!("Unsupported recording resolution '{resolution}'"));
            }
            if !(1..=60).contains(fps) {
                return Err(format!("FPS must be between 1 and 60 (got {fps})"));
            }
        }
        RemoteCommand::SetCamera { facing } => {
            let f = facing.trim().to_ascii_uppercase();
            if !matches!(f.as_str(), "BACK" | "FRONT") {
                return Err(format!("Invalid camera facing '{facing}'"));
            }
        }
        RemoteCommand::SetIso { iso } => {
            if *iso != 0 && !(25..=25600).contains(iso) {
                return Err(format!("ISO must be 0 (Auto) or 25..25600 (got {iso})"));
            }
        }
        RemoteCommand::SetScreenBrightness { brightness } => {
            if !(0..=100).contains(brightness) {
                return Err(format!("Brightness must be 0..100 (got {brightness})"));
            }
        }
        RemoteCommand::SetEv { ev } => {
            if !ev.is_finite() || !(-4.0..=4.0).contains(ev) {
                return Err("EV must be in [-4.0, +4.0]".into());
            }
        }
        RemoteCommand::FocusAt { x, y } => {
            if !x.is_finite() || !y.is_finite() || !(0.0..=1.0).contains(x) || !(0.0..=1.0).contains(y) {
                return Err("Focus coordinates (x, y) must be in [0.0, 1.0]".into());
            }
        }
        _ => {}
    }

    Ok(cmd)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_all_remote_commands() {
        assert_eq!(
            parse_command(r#"{"command":"START_RECORD"}"#).unwrap(),
            RemoteCommand::StartRecord
        );
        assert_eq!(
            parse_command(r#"{"command":"STOP_RECORD"}"#).unwrap(),
            RemoteCommand::StopRecord
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_RECORD_CONFIG","resolution":"HIGH","fps":60}"#).unwrap(),
            RemoteCommand::SetRecordConfig {
                resolution: "HIGH".into(),
                fps: 60
            }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_PREVIEW_QUALITY","quality":"MEDIUM_480P"}"#).unwrap(),
            RemoteCommand::SetPreviewQuality {
                quality: PreviewQuality::Medium480p
            }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_PREVIEW_QUALITY","quality":"LOW_360P"}"#).unwrap(),
            RemoteCommand::SetPreviewQuality {
                quality: PreviewQuality::Low360p
            }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_PREVIEW_QUALITY","quality":"ECO_KEYFRAMES"}"#).unwrap(),
            RemoteCommand::SetPreviewQuality {
                quality: PreviewQuality::EcoKeyframes
            }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_NIGHT_MODE","enabled":true}"#).unwrap(),
            RemoteCommand::SetNightMode { enabled: true }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_ISO","iso":1600}"#).unwrap(),
            RemoteCommand::SetIso { iso: 1600 }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_AUTO_FOCUS","enabled":false}"#).unwrap(),
            RemoteCommand::SetAutoFocus { enabled: false }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_CAMERA_POWER","enabled":false}"#).unwrap(),
            RemoteCommand::SetCameraPower { enabled: false }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_SCREEN_BRIGHTNESS","brightness":10}"#).unwrap(),
            RemoteCommand::SetScreenBrightness { brightness: 10 }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_AUDIO_ENABLED","enabled":false}"#).unwrap(),
            RemoteCommand::SetAudioEnabled { enabled: false }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_LIVE_AUDIO_ENABLED","enabled":true}"#).unwrap(),
            RemoteCommand::SetLiveAudioEnabled { enabled: true }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_EV","ev":1.5}"#).unwrap(),
            RemoteCommand::SetEv { ev: 1.5 }
        );
        assert_eq!(
            parse_command(r#"{"command":"SET_STABILIZATION","enabled":true}"#).unwrap(),
            RemoteCommand::SetStabilization { enabled: true }
        );
        assert_eq!(
            parse_command(r#"{"command":"FOCUS_AT","x":0.42,"y":0.73}"#).unwrap(),
            RemoteCommand::FocusAt { x: 0.42, y: 0.73 }
        );
    }

    #[test]
    fn rejects_invalid_ranges() {
        assert!(parse_command(r#"{"command":"SET_RECORD_CONFIG","resolution":"HIGH","fps":120}"#).is_err());
        assert!(parse_command(r#"{"command":"FOCUS_AT","x":1.2,"y":0.5}"#).is_err());
        assert!(parse_command(r#"{"command":"SET_ZOOM","zoom":0}"#).is_err());
        assert!(parse_command(r#"{"command":"SET_ISO","iso":-1}"#).is_err());
    }
}
