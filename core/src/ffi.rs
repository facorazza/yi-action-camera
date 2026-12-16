//! Blocking facade exported to Kotlin through UniFFI.
//!
//! Kotlin calls these methods on `Dispatchers.IO`; the core owns a small Tokio
//! runtime and a single camera session, matching the Android app's serialized
//! request model. Keeping the facade synchronous keeps the generated bindings
//! simple and the JNI boundary easy to reason about.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::camera::Camera;
use crate::media::{self, MediaEntry};
use crate::transport::ConnectionConfig;

/// Errors surfaced to the Android shell.
///
/// The field is `reason`, not `message`: the JNI Kotlin backend renders a field
/// named `message` as `val message: String` on an `Exception` subclass, which
/// collides with `Throwable.message`.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CameraError {
    #[error("{reason}")]
    Camera { reason: String },
}

impl From<crate::error::Error> for CameraError {
    fn from(error: crate::error::Error) -> Self {
        Self::Camera {
            reason: error.to_string(),
        }
    }
}

impl From<reqwest::Error> for CameraError {
    fn from(error: reqwest::Error) -> Self {
        Self::Camera {
            reason: error.to_string(),
        }
    }
}

/// A snapshot of the camera state shown on the home screen.
#[derive(Debug, Clone, uniffi::Record)]
pub struct CameraInfo {
    pub host: String,
    pub model: String,
    pub serial_number: String,
    pub firmware: String,
    pub battery: String,
    /// Whether the camera reports USB power (`msg_id 13`, `type: "adapter"`).
    pub charging: bool,
    pub sd_card_status: String,
    pub sd_total_bytes: u64,
    pub sd_free_bytes: u64,
    pub system_mode: String,
    pub capture_mode: String,
    pub record_mode: String,
    pub wifi_ssid: String,
    pub app_status: String,
}

/// One key/value pair from `GET_ALL_SETTINGS`.
#[derive(Debug, Clone, uniffi::Record)]
pub struct SettingItem {
    pub name: String,
    pub value: String,
}

/// Remaining and total space on the SD card.
#[derive(Debug, Clone, uniffi::Record)]
pub struct SdSpace {
    pub total_bytes: u64,
    pub free_bytes: u64,
}

/// One media file, with ready-to-use HTTP URLs.
#[derive(Debug, Clone, uniffi::Record)]
pub struct MediaItem {
    pub name: String,
    pub path: String,
    pub size: u64,
    pub date: String,
    /// `photo`, `video`, or `other`.
    pub kind: String,
    /// Direct HTTP URL for the original file.
    pub url: String,
    /// Small grid thumbnail: a photo `thumb` or the video `.THM` sidecar.
    pub thumbnail_url: String,
    /// Larger detail image: a photo `screen` or the video `.THM` sidecar.
    pub screen_url: String,
}

/// A live camera session.
#[derive(uniffi::Object)]
pub struct CameraClient {
    runtime: tokio::runtime::Runtime,
    inner: Mutex<Camera>,
    http: reqwest::Client,
    host: String,
}

#[uniffi::export]
impl CameraClient {
    /// Connect and open the 257 control session.
    #[uniffi::constructor]
    pub fn connect(host: String, port: u16, timeout_secs: u64) -> Result<Arc<Self>, CameraError> {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|error| CameraError::Camera {
                reason: format!("tokio runtime: {error}"),
            })?;

        let config =
            ConnectionConfig::new(host.clone(), port, Duration::from_secs(timeout_secs.max(1)));
        let camera = runtime
            .block_on(Camera::connect(config))
            .map_err(CameraError::from)?;

        let http = reqwest::Client::builder()
            .user_agent(concat!("yi-cam/", env!("CARGO_PKG_VERSION")))
            .timeout(Duration::from_secs(300))
            .build()
            .map_err(CameraError::from)?;

        Ok(Arc::new(Self {
            runtime,
            inner: Mutex::new(camera),
            http,
            host,
        }))
    }

    /// The camera address this client is connected to.
    pub fn host(&self) -> String {
        self.host.clone()
    }

    /// Read settings, status and SD space in one pass.
    pub fn info(&self) -> Result<CameraInfo, CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.refresh_settings())
            .map_err(CameraError::from)?;

        // `msg_id 13` is where the classic firmware reports the charge level;
        // failure here must not make the rest of the status unavailable.
        let _ = self.runtime.block_on(camera.probe_battery());

        let app_status = self
            .runtime
            .block_on(camera.app_status())
            .unwrap_or_else(|_| "unknown".to_string());

        let sd_total = self
            .runtime
            .block_on(camera.sd_info("total"))
            .ok()
            .and_then(|value| param_u64(&value))
            .unwrap_or(0);
        let sd_free = self
            .runtime
            .block_on(camera.sd_info("free"))
            .ok()
            .and_then(|value| param_u64(&value))
            .unwrap_or(0);

        let setting = |name: &str| camera.setting(name).unwrap_or_default().to_string();

        Ok(CameraInfo {
            host: self.host.clone(),
            model: camera.model().to_string(),
            serial_number: setting("serial_number"),
            firmware: setting("sw_version"),
            battery: battery_text(&setting("battery")),
            charging: camera.battery_charging(),
            sd_card_status: setting("sd_card_status"),
            sd_total_bytes: sd_total,
            sd_free_bytes: sd_free,
            system_mode: setting("system_mode"),
            capture_mode: setting("capture_mode"),
            record_mode: setting("rec_mode"),
            wifi_ssid: setting("wifi_ssid"),
            app_status,
        })
    }

    /// All current settings, sorted by name.
    pub fn settings(&self) -> Result<Vec<SettingItem>, CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.refresh_settings())
            .map_err(CameraError::from)?;
        Ok(camera
            .settings()
            .iter()
            .map(|(name, value)| SettingItem {
                name: name.clone(),
                value: value.clone(),
            })
            .collect())
    }

    /// Write one setting (`msg_id 2`).
    pub fn set_setting(&self, name: String, value: String) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.set_setting(&name, &value))
            .map_err(CameraError::from)
    }

    /// Switch between `record` and `capture` system modes.
    pub fn set_system_mode(&self, mode: String) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.set_system_mode(&mode))
            .map_err(CameraError::from)
    }

    /// Write the camera clock. `datetime` is the phone's local time formatted
    /// as `yyyy-MM-dd HH:mm:ss`.
    pub fn sync_clock(&self, datetime: String) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.sync_clock(&datetime))
            .map_err(CameraError::from)
    }

    /// Change the camera access point. On most firmware this reboots Wi-Fi, so
    /// the caller must expect the control connection to drop.
    pub fn set_wifi_credentials(&self, ssid: String, password: String) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.set_wifi_credentials(&ssid, &password))
            .map_err(CameraError::from)
    }

    /// Delete a media file together with its thumbnails and sidecars.
    pub fn delete_media(&self, path: String) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.delete_media(&path))
            .map_err(CameraError::from)
    }

    /// Trigger a photo capture. `capture_mode` accepts the friendly names
    /// (`normal`, `timer`, `burst`, `timelapse`) or the raw camera string.
    pub fn take_photo(&self, capture_mode: String, option: String) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.take_photo(&capture_mode, &option))
            .map_err(CameraError::from)
    }

    /// Start recording (`msg_id 513`).
    pub fn start_recording(&self) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.start_recording())
            .map_err(CameraError::from)
    }

    /// Ask the camera to start the RTSP preview (`msg_id 259`).
    pub fn start_preview(&self) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.start_preview())
            .map_err(CameraError::from)
    }

    /// Stop recording (`msg_id 514`).
    pub fn stop_recording(&self) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.stop_recording())
            .map_err(CameraError::from)
    }

    /// List media across all DCIM directories, newest first.
    pub fn list_media(&self, limit: u32) -> Result<Vec<MediaItem>, CameraError> {
        let mut camera = self.lock();
        if camera.serial_number().is_none() {
            self.runtime
                .block_on(camera.refresh_settings())
                .map_err(CameraError::from)?;
        }
        let serial = camera.serial_number().map(str::to_string);
        let signed = media::uses_signed_media_urls(camera.model());
        let entries = self
            .runtime
            .block_on(camera.list_all_media(limit as usize))
            .map_err(CameraError::from)?;

        Ok(entries
            .into_iter()
            .map(|entry| media_item(&self.host, signed, serial.as_deref(), entry))
            .collect())
    }

    /// Remaining and total SD space.
    pub fn sd_space(&self) -> Result<SdSpace, CameraError> {
        let mut camera = self.lock();
        let total = self
            .runtime
            .block_on(camera.sd_info("total"))
            .ok()
            .and_then(|value| param_u64(&value))
            .unwrap_or(0);
        let free = self
            .runtime
            .block_on(camera.sd_info("free"))
            .ok()
            .and_then(|value| param_u64(&value))
            .unwrap_or(0);
        Ok(SdSpace {
            total_bytes: total,
            free_bytes: free,
        })
    }

    /// Download an original to `destination`. Returns the byte count.
    pub fn download(&self, path: String, destination: String) -> Result<u64, CameraError> {
        let url = media::original_url(&self.host, &path);
        self.runtime
            .block_on(media::download(
                &self.http,
                &url,
                std::path::Path::new(&destination),
            ))
            .map_err(CameraError::from)
    }

    /// Download a thumbnail. `kind` is `thumb` or `screen`; `date` is the
    /// listing date used by newer firmware's `time` query parameter (empty to
    /// omit it).
    pub fn thumbnail(
        &self,
        path: String,
        kind: String,
        date: String,
        destination: String,
    ) -> Result<u64, CameraError> {
        let (serial, signed) = {
            let mut camera = self.lock();
            if camera.serial_number().is_none() {
                self.runtime
                    .block_on(camera.refresh_settings())
                    .map_err(CameraError::from)?;
            }
            (
                camera.serial_number().map(str::to_string),
                media::uses_signed_media_urls(camera.model()),
            )
        };

        let date = date.trim();
        let url = media::thumbnail_url(
            &self.host,
            &path,
            if kind == "screen" { "screen" } else { "thumb" },
            (signed && !date.is_empty()).then_some(date),
            if signed { serial.as_deref() } else { None },
        );

        self.runtime
            .block_on(media::download(
                &self.http,
                &url,
                std::path::Path::new(&destination),
            ))
            .map_err(CameraError::from)
    }

    /// RTSP preview URL (`rtsp://<host>/live`).
    pub fn preview_url(&self) -> String {
        format!("rtsp://{}/live", self.host)
    }

    /// Send `msg_id 258` and close the socket. Safe to call more than once.
    /// Named `end_session` rather than `close` because `close` collides with
    /// `AutoCloseable.close()` in the generated Kotlin.
    pub fn end_session(&self) -> Result<(), CameraError> {
        let mut camera = self.lock();
        self.runtime
            .block_on(camera.close())
            .map_err(CameraError::from)
    }
}

impl CameraClient {
    fn lock(&self) -> std::sync::MutexGuard<'_, Camera> {
        self.inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

fn media_item(host: &str, signed: bool, serial: Option<&str>, entry: MediaEntry) -> MediaItem {
    let date = entry.date.clone().unwrap_or_default();
    let url = media::original_url(host, &entry.path);
    let query_date = (signed && !date.is_empty()).then_some(date.as_str());
    let query_serial = if signed { serial } else { None };
    let thumbnail_url = media::thumbnail_url(host, &entry.path, "thumb", query_date, query_serial);
    let screen_url = media::thumbnail_url(host, &entry.path, "screen", query_date, query_serial);

    MediaItem {
        name: entry.name,
        path: entry.path,
        size: entry.size,
        date,
        kind: entry.kind.as_str().to_string(),
        url,
        thumbnail_url,
        screen_url,
    }
}

/// Keep only a real 0-100 charge level. Older builds stored the adapter's -1
/// in the `battery` setting, which must render as unavailable, not as a value.
fn battery_text(raw: &str) -> String {
    let raw = raw.trim();
    if raw.is_empty() || raw == "-1" {
        return String::new();
    }
    match raw.parse::<i64>() {
        Ok(level) if (0..=100).contains(&level) => level.to_string(),
        _ => String::new(),
    }
}

fn param_u64(value: &serde_json::Value) -> Option<u64> {
    value.get("param").and_then(|param| {
        param
            .as_u64()
            .or_else(|| param.as_str().and_then(|text| text.parse().ok()))
    })
}
