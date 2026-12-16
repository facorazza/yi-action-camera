//! Command IDs and string constants observed in the Android app.
//!
//! Semantics marked `inferred` were mapped from call sites but have not been
//! verified against every camera model.

/// Command / notification IDs (classic Ambarella family).
pub mod msg {
    pub const GET_STATUS: u32 = 1;
    pub const SET_SETTING: u32 = 2;
    pub const GET_ALL_SETTINGS: u32 = 3;
    pub const LIST_DIRECTORIES: u32 = 4;
    pub const GET_SD_INFO: u32 = 5;
    pub const GET_OPTIONS: u32 = 9;
    pub const GET_DEVICE_INFO: u32 = 13;
    pub const GET_UPGRADE_PROGRESS: u32 = 15;

    pub const START_SESSION: u32 = 257;
    pub const END_SESSION: u32 = 258;
    /// Start preview/stream. Sent on resume and after leaving the album; it
    /// does not start recording. The Android app sends `param: "none_force"`.
    pub const START_PREVIEW: u32 = 259;
    pub const UNKNOWN_260: u32 = 260;
    pub const REPORT_CLIENT_IP: u32 = 261;
    /// Start the normal video recording. No parameters.
    pub const START_RECORD: u32 = 513;
    pub const STOP_RECORD: u32 = 514;
    pub const GET_RECORD_TIME: u32 = 515;
    pub const PREVIEW_EVENT: u32 = 769;
    pub const TIMELAPSE_TRIGGER: u32 = 770;

    pub const GET_THUMBNAIL: u32 = 1025;
    pub const GET_MEDIA_INFO: u32 = 1026;
    pub const DELETE_FILE: u32 = 1281;
    pub const LIST_FILES: u32 = 1282;
    pub const SET_UPGRADE_PATH: u32 = 1283;
    pub const UPLOAD_FILE: u32 = 1286;

    pub const REAUTH: u32 = 1793;

    pub const START_FIRMWARE_UPGRADE: u32 = 16_777_219;
    pub const CAPTURE: u32 = 16_777_220;
    pub const RESTART_WIFI: u32 = 16_777_224;
    pub const STOP_RECORD_PIV: u32 = 16_777_227;
    pub const SET_CAPTURE_MODE: u32 = 16_777_228;
    pub const ENTER_UPGRADE_MODE: u32 = 16_777_229;
    pub const EXIT_UPGRADE_MODE: u32 = 16_777_230;
    pub const STOP_SELF_TIMER: u32 = 16_777_238;
    pub const GET_TIMELAPSE_REC_TIME: u32 = 16_777_241;
    pub const FACTORY_RESET: u32 = 16_777_242;
    pub const FORMAT_SD: u32 = 16_777_243;
    pub const HEARTBEAT: u32 = 16_777_244;

    pub const NOTIFICATION: u32 = 7;
}

/// Firmware that does not report `model` is treated as the original Z13
/// family, matching the official Android app.
pub const DEFAULT_MODEL: &str = "Z13";

/// System mode strings used by `msg_id 2`, `type: "system_mode"`.
pub mod system_mode {
    pub const RECORD: &str = "record";
    pub const CAPTURE: &str = "capture";
}

/// Capture mode strings used in `"<mode>;<option>"` parameters.
pub mod capture_mode {
    pub const NORMAL: &str = "precise quality";
    pub const TIMER: &str = "precise self quality";
    pub const BURST: &str = "burst quality";
    pub const TIMELAPSE: &str = "precise quality cont.";
}

/// Record mode strings used by `msg_id 2`, `type: "rec_mode"`.
pub mod record_mode {
    pub const NORMAL: &str = "record";
    pub const TIMELAPSE: &str = "record_timelapse";
    pub const PHOTO: &str = "record_photo";
    pub const LOOP: &str = "record_loop";
    pub const SLOW_MOTION: &str = "record_slow_motion";
}

/// Map a user-friendly capture mode name to the camera string.
pub fn capture_mode_value(input: &str) -> &str {
    match input.to_ascii_lowercase().as_str() {
        "normal" | "photo" | "precise quality" => capture_mode::NORMAL,
        "timer" | "self" | "self-timer" | "precise self quality" => capture_mode::TIMER,
        "burst" | "burst quality" => capture_mode::BURST,
        "timelapse" | "time-lapse" | "cont" | "precise quality cont." => capture_mode::TIMELAPSE,
        other => {
            // Leak-free trick is impossible here; return the canonical value for
            // known names and fall back to the normal mode for anything else.
            let _ = other;
            capture_mode::NORMAL
        }
    }
}

/// Map a user-friendly record mode name to the camera string.
pub fn record_mode_value(input: &str) -> &str {
    match input.to_ascii_lowercase().as_str() {
        "normal" | "record" => record_mode::NORMAL,
        "timelapse" | "time-lapse" | "record_timelapse" => record_mode::TIMELAPSE,
        "photo" | "record_photo" => record_mode::PHOTO,
        "loop" | "record_loop" => record_mode::LOOP,
        "slow" | "slow-motion" | "record_slow_motion" => record_mode::SLOW_MOTION,
        _ => record_mode::NORMAL,
    }
}

/// Returns true when `value` is the camera's success code.
pub fn is_success(rval: i64) -> bool {
    rval == 0
}
