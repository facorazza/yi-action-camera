//! High-level camera operations built on the control transport.

use std::collections::BTreeMap;
use std::time::Duration;

use serde_json::{Map, Value, json};

use crate::error::{Error, Result};
use crate::media::{self, DirEntry, MediaEntry};
use crate::protocol::{msg, record_mode, system_mode};
use crate::transport::{Connection, ConnectionConfig};

pub struct Camera {
    conn: Connection,
    settings: BTreeMap<String, String>,
    session_model: Option<String>,
    battery_charging: bool,
}

impl Camera {
    /// Connect and open a control session (msg 257).
    pub async fn connect(config: ConnectionConfig) -> Result<Self> {
        let mut conn = Connection::connect(config).await?;
        conn.start_session().await?;
        let session_model = conn.session_model().map(str::to_string);
        Ok(Self {
            conn,
            settings: BTreeMap::new(),
            session_model,
            battery_charging: false,
        })
    }

    pub fn host(&self) -> &str {
        self.conn.host()
    }

    pub fn token(&self) -> Option<i64> {
        self.conn.token()
    }

    pub async fn close(&mut self) -> Result<()> {
        self.conn.end_session().await
    }

    pub async fn heartbeat(&mut self) -> Result<()> {
        self.conn.heartbeat().await
    }

    /// Send an arbitrary command. The caller is responsible for semantics.
    pub async fn raw_request(&mut self, msg_id: u32, params: Map<String, Value>) -> Result<Value> {
        self.conn.request(msg_id, params).await
    }

    /// Read the next raw notification (`msg_id 7`).
    pub async fn next_notification(&mut self) -> Result<Value> {
        self.conn.next_notification().await
    }

    /// Wait for one of `types`; an empty slice accepts any notification.
    pub async fn wait_for_notification(
        &mut self,
        types: &[&str],
        timeout: Duration,
    ) -> Result<Value> {
        tokio::time::timeout(timeout, async {
            loop {
                let value = self.conn.next_notification().await?;
                let notification_type = value
                    .get("type")
                    .and_then(Value::as_str)
                    .unwrap_or_default();

                if types.is_empty() || types.contains(&notification_type) {
                    return Ok(value);
                }

                tracing::debug!(notification_type, "ignoring notification");
            }
        })
        .await
        .map_err(|_| Error::NotificationTimeout)?
    }

    // ---------------------------------------------------------------------
    // Settings
    // ---------------------------------------------------------------------

    pub async fn refresh_settings(&mut self) -> Result<()> {
        let response = self.conn.request(msg::GET_ALL_SETTINGS, Map::new()).await?;

        let mut settings = BTreeMap::new();
        if let Some(param) = response.get("param") {
            collect_settings(param, &mut settings);
        }
        self.settings = settings;
        Ok(())
    }

    pub fn settings(&self) -> &BTreeMap<String, String> {
        &self.settings
    }

    pub fn setting(&self, name: &str) -> Option<&str> {
        self.settings.get(name).map(String::as_str)
    }

    pub fn require_setting(&self, name: &str) -> Result<&str> {
        self.setting(name)
            .ok_or_else(|| Error::Other(format!("camera did not report setting `{name}`")))
    }

    pub fn model(&self) -> &str {
        self.setting("model")
            .filter(|model| !model.is_empty())
            .or(self.session_model.as_deref())
            .unwrap_or(crate::protocol::DEFAULT_MODEL)
    }

    pub fn serial_number(&self) -> Option<&str> {
        self.setting("serial_number")
    }

    pub async fn set_setting(&mut self, name: &str, value: &str) -> Result<()> {
        let mut params = Map::new();
        params.insert("type".to_string(), json!(name));
        params.insert("param".to_string(), json!(value));
        self.conn.request(msg::SET_SETTING, params).await?;
        self.settings.insert(name.to_string(), value.to_string());
        Ok(())
    }

    pub async fn set_system_mode(&mut self, mode: &str) -> Result<()> {
        let mode = match mode.to_ascii_lowercase().as_str() {
            "record" | "video" => system_mode::RECORD,
            "capture" | "photo" => system_mode::CAPTURE,
            other => {
                return Err(Error::Other(format!(
                    "unknown system mode `{other}` (use record or capture)"
                )));
            }
        };
        self.set_setting("system_mode", mode).await
    }

    pub async fn set_record_mode(&mut self, mode: &str) -> Result<()> {
        self.set_setting("rec_mode", record_mode_value(mode)).await
    }

    /// Write the camera clock (`camera_clock`, `yyyy-MM-dd HH:mm:ss`). The
    /// Android shell formats the phone's local time and calls this on connect.
    pub async fn sync_clock(&mut self, datetime: &str) -> Result<()> {
        let datetime = datetime.trim();
        if datetime.is_empty() {
            return Err(Error::Other("camera clock value is empty".to_string()));
        }
        self.set_setting("camera_clock", datetime).await
    }

    /// Update the camera's access-point credentials.
    ///
    /// Firmware that exposes a `wifi_update` setting takes both values in one
    /// `msg_id 2` request and reboots itself. Older firmware only has
    /// `wifi_ssid`/`wifi_password`, so those are written separately and then
    /// `16777224` restarts the access point.
    pub async fn set_wifi_credentials(&mut self, ssid: &str, password: &str) -> Result<()> {
        validate_wifi_credentials(ssid, password)?;

        if self.settings.contains_key("wifi_update") {
            let mut params = Map::new();
            params.insert("type".to_string(), json!("wifi_update"));
            params.insert(
                "param".to_string(),
                json!(wifi_update_param(ssid, password)),
            );
            self.conn.request(msg::SET_SETTING, params).await?;
            self.settings
                .insert("wifi_ssid".to_string(), ssid.to_string());
            self.settings
                .insert("wifi_password".to_string(), password.to_string());
            self.settings
                .insert("wifi_update".to_string(), "on".to_string());
        } else {
            self.set_setting("wifi_ssid", ssid).await?;
            self.set_setting("wifi_password", password).await?;
            self.conn.request(msg::RESTART_WIFI, Map::new()).await?;
        }

        Ok(())
    }

    /// Ask the camera for adapter/battery state (`msg_id 13`).
    ///
    /// Some firmware pushes an unsolicited `adapter` frame before the actual
    /// `battery` response, so a second request is made when the first frame
    /// does not carry a level. A valid level is cached in the settings map.
    /// USB power can report `param: -1` (level unknown); that still marks the
    /// camera as charging without caching a bogus level.
    pub async fn probe_battery(&mut self) -> Result<Option<BatteryReading>> {
        for _ in 0..2 {
            let response = self.conn.request(msg::GET_DEVICE_INFO, Map::new()).await?;
            if let Some(reading) = battery_from_response(&response) {
                self.settings
                    .insert("battery".to_string(), reading.level.clone());
                self.battery_charging = reading.charging;
                return Ok(Some(reading));
            }
            if is_adapter_frame(&response) {
                self.battery_charging = true;
                self.settings.remove("battery");
            }
        }
        Ok(None)
    }

    /// Whether the last `msg_id 13` frame reported USB power.
    pub fn battery_charging(&self) -> bool {
        self.battery_charging
    }

    pub async fn set_capture_mode(&mut self, mode: &str, option: &str) -> Result<()> {
        let mut params = Map::new();
        params.insert(
            "param".to_string(),
            json!(format!(
                "{};{}",
                crate::protocol::capture_mode_value(mode),
                option
            )),
        );
        self.conn.request(msg::SET_CAPTURE_MODE, params).await?;
        Ok(())
    }

    pub async fn get_options(&mut self, name: &str) -> Result<Vec<Value>> {
        let mut params = Map::new();
        params.insert("param".to_string(), json!(name));
        let response = self.conn.request(msg::GET_OPTIONS, params).await?;
        Ok(response
            .get("options")
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default())
    }

    // ---------------------------------------------------------------------
    // Status
    // ---------------------------------------------------------------------

    pub async fn status(&mut self, kind: &str) -> Result<Value> {
        let mut params = Map::new();
        params.insert("type".to_string(), json!(kind));
        self.conn.request(msg::GET_STATUS, params).await
    }

    pub async fn app_status(&mut self) -> Result<String> {
        let response = self.status("app_status").await?;
        Ok(response
            .get("param")
            .map(value_to_string)
            .unwrap_or_default())
    }

    pub async fn sd_card_status(&mut self) -> Result<String> {
        let response = self.status("sd_card_status").await?;
        Ok(response
            .get("param")
            .map(value_to_string)
            .unwrap_or_default())
    }

    pub async fn sd_info(&mut self, kind: &str) -> Result<Value> {
        let mut params = Map::new();
        params.insert("type".to_string(), json!(kind));
        self.conn.request(msg::GET_SD_INFO, params).await
    }

    // ---------------------------------------------------------------------
    // Capture / record
    // ---------------------------------------------------------------------

    /// Trigger a capture. `mode` is a user-friendly name or a raw camera string.
    pub async fn take_photo(&mut self, mode: &str, option: &str) -> Result<()> {
        // The shutter only fires when the camera is in capture mode. The
        // Android app reaches this state through its mode UI; the simplified
        // client does not have one, so switch first and select the requested
        // capture mode when it differs from the cached setting.
        if self.setting("system_mode") != Some(system_mode::CAPTURE) {
            self.set_system_mode(system_mode::CAPTURE).await?;
        }

        let mode_value = crate::protocol::capture_mode_value(mode);
        if self.setting("capture_mode") != Some(mode_value) {
            match self.set_capture_mode(mode, option).await {
                Ok(()) => {}
                // -23 means the firmware rejected the mode switch (for
                // example because the camera is busy); still try the shutter,
                // matching the Android app's fallback.
                Err(Error::Command { rval: -23, .. }) => {}
                Err(error) => return Err(error),
            }
        }

        let mut params = Map::new();
        params.insert(
            "param".to_string(),
            json!(format!("{};{}", mode_value, option)),
        );
        self.conn.request(msg::CAPTURE, params).await?;
        Ok(())
    }

    pub async fn start_recording(&mut self) -> Result<()> {
        // The shutter's start path (msg 513) takes no parameters. `259` is
        // preview start/keepalive, not record start.
        self.conn.request(msg::START_RECORD, Map::new()).await?;
        Ok(())
    }

    /// Start the RTSP preview stream (`msg_id 259`).
    ///
    /// The camera does not always send RTP data just because an RTSP client
    /// issued PLAY; the official app sends this preview request first.
    pub async fn start_preview(&mut self) -> Result<()> {
        let mut params = Map::new();
        params.insert("param".to_string(), json!("none_force"));
        self.conn.request(msg::START_PREVIEW, params).await?;
        Ok(())
    }

    pub async fn stop_recording(&mut self) -> Result<()> {
        self.conn.request(msg::STOP_RECORD, Map::new()).await?;
        Ok(())
    }

    pub async fn trigger_timelapse(&mut self) -> Result<()> {
        self.conn
            .request(msg::TIMELAPSE_TRIGGER, Map::new())
            .await?;
        Ok(())
    }

    pub async fn stop_self_timer(&mut self) -> Result<()> {
        self.conn.request(msg::STOP_SELF_TIMER, Map::new()).await?;
        Ok(())
    }

    // ---------------------------------------------------------------------
    // Media
    // ---------------------------------------------------------------------

    pub async fn list_directories(&mut self) -> Result<Vec<DirEntry>> {
        // The media browser lists the DCIM root with 1282 as well; the simple
        // `msg_id 4`/`D:` query is only used by the SD-card UI and does not
        // carry the per-directory counts on every firmware.
        let mut params = Map::new();
        params.insert(
            "param".to_string(),
            json!(media::list_param(media::CAMERA_DCIM)),
        );
        params.insert("from".to_string(), json!(0));
        params.insert("to".to_string(), json!(1000));
        let response = self.conn.request(msg::LIST_FILES, params).await?;

        let mut directories = Vec::new();
        for item in response
            .get("listing")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
        {
            let Some(object) = item.as_object() else {
                continue;
            };
            for (name, value) in object {
                let name = name.trim_end_matches('/');
                if !media::is_media_dir(name) {
                    continue;
                }
                let (count, date) = media::parse_count_value(&value_to_string(value));
                directories.push(DirEntry {
                    name: name.to_string(),
                    path: format!("{}{name}", media::CAMERA_DCIM),
                    count,
                    date,
                });
            }
        }

        directories.sort_by(|left, right| left.name.cmp(&right.name));
        Ok(directories)
    }

    pub async fn list_dir(&mut self, path: &str, from: u32, to: u32) -> Result<Vec<MediaEntry>> {
        let mut params = Map::new();
        params.insert("param".to_string(), json!(media::list_param(path)));
        params.insert("from".to_string(), json!(from));
        params.insert("to".to_string(), json!(to));

        let response = self.conn.request(msg::LIST_FILES, params).await?;
        let mut entries = Vec::new();

        for item in response
            .get("listing")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
        {
            let Some(object) = item.as_object() else {
                continue;
            };
            for (name, value) in object {
                if media::is_derived_sidecar(name) {
                    continue;
                }
                let (size, date) = media::parse_file_value(&value_to_string(value));
                entries.push(MediaEntry {
                    dir: path.trim_end_matches('/').to_string(),
                    name: name.clone(),
                    path: format!("{}/{}", path.trim_end_matches('/'), name),
                    size,
                    date,
                    kind: media::MediaKind::from_name(name),
                });
            }
        }

        // Newest first; fall back to name for entries without a date.
        entries.sort_by(|left, right| match (&right.date, &left.date) {
            (Some(right_date), Some(left_date)) => right_date
                .cmp(left_date)
                .then_with(|| right.name.cmp(&left.name)),
            _ => right.name.cmp(&left.name),
        });

        Ok(entries)
    }

    /// List all media, paging in blocks of 500 like the Android app.
    pub async fn list_all_media(&mut self, limit: usize) -> Result<Vec<MediaEntry>> {
        if limit == 0 {
            return Ok(Vec::new());
        }

        let mut all = Vec::new();
        for directory in self.list_directories().await? {
            let mut from = 0u32;

            loop {
                if all.len() >= limit {
                    break;
                }

                let page_size = 500u32.min((limit - all.len()) as u32);
                let to = from + page_size - 1;
                let mut page = self.list_dir(&directory.path, from, to).await?;
                let received = page.len() as u32;
                all.append(&mut page);

                // The root listing reports `0 bytes` for directories instead
                // of a file count, so only a short (or empty) page tells us
                // that this directory is exhausted.
                if received < page_size {
                    break;
                }
                from = to + 1;
            }
        }

        all.truncate(limit);
        Ok(all)
    }

    pub async fn delete_file(&mut self, path: &str) -> Result<()> {
        let mut params = Map::new();
        params.insert("param".to_string(), json!(path));
        self.conn.request(msg::DELETE_FILE, params).await?;
        Ok(())
    }

    /// Delete a media file and the thumbnails/sidecars stored beside it.
    ///
    /// The original must delete successfully; missing sidecars are ignored
    /// because not every type has one and firmware rejects absent paths.
    pub async fn delete_media(&mut self, path: &str) -> Result<()> {
        self.delete_file(path).await?;
        for sidecar in media::sidecar_candidates(path) {
            if let Err(error) = self.delete_file(&sidecar).await {
                tracing::debug!(path = %sidecar, %error, "sidecar delete skipped");
            }
        }
        Ok(())
    }
}

/// A charge level reported by `msg_id 13`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BatteryReading {
    pub level: String,
    /// `true` when the frame came from `type: "adapter"` (USB power).
    pub charging: bool,
}

/// Whether a `msg_id 13` frame reports USB power (`type: "adapter"`),
/// including the unknown-level `param: -1` variant.
pub fn is_adapter_frame(value: &Value) -> bool {
    value.get("type").and_then(Value::as_str) == Some("adapter")
}

/// Extract a 0-100 charge level from a `msg_id 13` response.
///
/// Firmware on battery sends `type: battery`; on USB power it sends
/// `type: adapter` with the same charge level, or `param: -1` when the level is
/// unknown. Both carry a percentage, so only the 0-100 range decides whether a
/// frame is usable.
pub fn battery_from_response(value: &Value) -> Option<BatteryReading> {
    let kind = value.get("type").and_then(Value::as_str)?;
    let charging = match kind {
        "battery" => false,
        "adapter" => true,
        _ => return None,
    };
    let level = value.get("param").map(value_to_string)?;
    let level = level.trim().parse::<i64>().ok()?;
    (0..=100).contains(&level).then(|| BatteryReading {
        level: level.to_string(),
        charging,
    })
}

/// Build the combined `wifi_update` parameter understood by newer firmware.
pub fn wifi_update_param(ssid: &str, password: &str) -> String {
    format!("wifi_ssid:{ssid},wifi_password:{password},reboot:1")
}

fn validate_wifi_credentials(ssid: &str, password: &str) -> Result<()> {
    if ssid.trim().is_empty() {
        return Err(Error::Other("Wi-Fi name cannot be empty".to_string()));
    }
    if password.is_empty() {
        return Err(Error::Other("Wi-Fi password cannot be empty".to_string()));
    }
    for (label, value) in [("Wi-Fi name", ssid), ("Wi-Fi password", password)] {
        if value.contains(',') || value.contains('\n') || value.contains('\r') {
            return Err(Error::Other(format!(
                "{label} cannot contain commas or newlines"
            )));
        }
    }
    Ok(())
}

fn collect_settings(value: &Value, out: &mut BTreeMap<String, String>) {
    match value {
        Value::Array(items) => {
            for item in items {
                collect_settings(item, out);
            }
        }
        Value::Object(map) => {
            for (key, value) in map {
                out.insert(key.clone(), value_to_string(value));
            }
        }
        _ => {}
    }
}

fn value_to_string(value: &Value) -> String {
    match value {
        Value::String(text) => text.clone(),
        other => other.to_string(),
    }
}

fn record_mode_value(input: &str) -> &'static str {
    match input.to_ascii_lowercase().as_str() {
        "normal" | "record" => record_mode::NORMAL,
        "timelapse" | "time-lapse" | "record_timelapse" => record_mode::TIMELAPSE,
        "photo" | "record_photo" => record_mode::PHOTO,
        "loop" | "record_loop" => record_mode::LOOP,
        "slow" | "slow-motion" | "record_slow_motion" => record_mode::SLOW_MOTION,
        _ => record_mode::NORMAL,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn collects_flat_settings_array() {
        let value = json!([
            {"model": "Z18"},
            {"serial_number": "ABC"},
            {"battery": 87}
        ]);
        let mut settings = BTreeMap::new();
        collect_settings(&value, &mut settings);
        assert_eq!(settings.get("model").unwrap(), "Z18");
        assert_eq!(settings.get("battery").unwrap(), "87");
    }

    #[test]
    fn parses_only_real_battery_levels() {
        let reading = |level: &str, charging: bool| BatteryReading {
            level: level.to_string(),
            charging,
        };
        assert_eq!(
            battery_from_response(&json!({"msg_id": 13, "type": "battery", "param": "87"})),
            Some(reading("87", false))
        );
        assert_eq!(
            battery_from_response(&json!({"msg_id": 13, "type": "battery", "param": 0})),
            Some(reading("0", false))
        );
        // USB power reports the same level through `adapter`, and marks it as
        // charging; -1 is "unknown".
        assert_eq!(
            battery_from_response(&json!({"msg_id": 13, "type": "adapter", "param": "100"})),
            Some(reading("100", true))
        );
        assert_eq!(
            battery_from_response(&json!({"msg_id": 13, "type": "adapter", "param": "-1"})),
            None
        );
        assert_eq!(
            battery_from_response(&json!({"msg_id": 13, "type": "battery", "param": "101"})),
            None
        );
        assert_eq!(
            battery_from_response(&json!({"msg_id": 13, "type": "battery", "param": "n/a"})),
            None
        );
        assert_eq!(
            battery_from_response(&json!({"msg_id": 13, "type": "wifi", "param": "42"})),
            None
        );
    }

    #[test]
    fn builds_wifi_update_parameter() {
        assert_eq!(
            wifi_update_param("YI_CAM_1234", "secret123"),
            "wifi_ssid:YI_CAM_1234,wifi_password:secret123,reboot:1"
        );
    }

    #[test]
    fn rejects_wifi_values_that_break_the_parameter_format() {
        assert!(validate_wifi_credentials("", "secret123").is_err());
        assert!(validate_wifi_credentials("YI_CAM", "").is_err());
        assert!(validate_wifi_credentials("YI,CAM", "secret123").is_err());
        assert!(validate_wifi_credentials("YI_CAM", "secret,123").is_err());
        assert!(validate_wifi_credentials("YI_CAM", "secret123").is_ok());
    }
}
