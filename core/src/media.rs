//! Media listing parsing and HTTP URL construction.

use std::path::Path;

use futures_util::StreamExt;
use serde::Serialize;
use tokio::io::AsyncWriteExt;

use crate::error::Result;

pub const CAMERA_DCIM: &str = "/tmp/fuse_d/DCIM/";

/// Files the camera stores next to real media but that should not appear as
/// separate gallery entries: video thumbnails (`.THM`) and the low-bitrate
/// `_thm.mp4` sidecar written alongside recordings.
pub fn is_derived_sidecar(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    lower.ends_with(".thm") || lower.ends_with("_thm.mp4")
}

/// Paths the camera may keep next to a media file: the video/photo thumbnail
/// (`.THM`) and the low-bitrate preview clip (`_thm.mp4`). Deleting an item
/// should take these with it so no orphaned metadata remains.
///
/// The camera filesystem is case-sensitive and firmware variants disagree on
/// the extension case, so both spellings are returned. Callers ignore missing
/// candidates.
pub fn sidecar_candidates(path: &str) -> Vec<String> {
    let (directory, name) = match path.rsplit_once('/') {
        Some((directory, name)) => (directory, name),
        None => ("", path),
    };
    let stem = name.rsplit_once('.').map_or(name, |(stem, _)| stem);
    let prefix = if directory.is_empty() {
        String::new()
    } else {
        format!("{directory}/")
    };

    let mut candidates = Vec::new();
    for suffix in [".THM", ".thm", "_thm.mp4", "_thm.MP4", "_THM.MP4"] {
        let candidate = format!("{prefix}{stem}{suffix}");
        if candidate != path && !candidates.contains(&candidate) {
            candidates.push(candidate);
        }
    }
    candidates
}

/// Build the `param` for `msg_id 1282`.
///
/// The camera firmware does not take a plain path here: the Android app sends
/// the path followed by `-D -S` (list directories and sort). Sending only the
/// path returns an empty `listing` on the classic models.
pub fn list_param(path: &str) -> String {
    format!("{}/ -D -S", path.trim_end_matches('/'))
}

#[derive(Debug, Clone, Serialize)]
pub struct DirEntry {
    pub name: String,
    pub path: String,
    pub count: u32,
    pub date: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum MediaKind {
    Photo,
    Video,
    Other,
}

impl MediaKind {
    pub fn from_name(name: &str) -> Self {
        let lower = name.to_ascii_lowercase();
        if lower.ends_with(".jpg") || lower.ends_with(".jpeg") || lower.ends_with(".png") {
            Self::Photo
        } else if lower.ends_with(".mp4")
            || lower.ends_with(".sec")
            || lower.ends_with(".mov")
            || lower.ends_with(".thm")
        {
            Self::Video
        } else {
            Self::Other
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Photo => "photo",
            Self::Video => "video",
            Self::Other => "other",
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct MediaEntry {
    pub dir: String,
    pub name: String,
    pub path: String,
    pub size: u64,
    pub date: Option<String>,
    pub kind: MediaKind,
}

impl MediaEntry {
    pub fn is_video(&self) -> bool {
        self.kind == MediaKind::Video
    }
}

/// Directory names used by the camera: `100MEDIA`, `101MEDIA`, ...
pub fn is_media_dir(name: &str) -> bool {
    if name.len() < 8 || !name.contains("MEDIA") {
        return false;
    }
    name.as_bytes()[..3].iter().all(u8::is_ascii_digit)
}

/// Parse a directory value such as `1234|2020-08-01 12:00:00`.
pub fn parse_count_value(value: &str) -> (u32, Option<String>) {
    let (count, date) = match value.split_once('|') {
        Some((count, date)) => (count, Some(date.trim().to_string())),
        None => (value, None),
    };

    let count = count
        .trim()
        .trim_end_matches("bytes")
        .trim_end_matches("byte")
        .trim()
        .parse()
        .unwrap_or(0);

    (count, date.filter(|date| !date.is_empty()))
}

/// Parse a file value such as `123456bytes|2020-08-01 12:00:00`.
pub fn parse_file_value(value: &str) -> (u64, Option<String>) {
    let (size, date) = match value.split_once('|') {
        Some((size, date)) => (size, Some(date.trim().to_string())),
        None => (value, None),
    };

    let size = size
        .trim()
        .trim_end_matches("bytes")
        .trim_end_matches("byte")
        .trim()
        .parse()
        .unwrap_or(0);

    (size, date.filter(|date| !date.is_empty()))
}

/// Strip the camera prefix and return the path relative to the HTTP document root.
pub fn relative_dcim(path: &str) -> String {
    path.strip_prefix(CAMERA_DCIM)
        .or_else(|| path.strip_prefix("DCIM/"))
        .unwrap_or_else(|| path.trim_start_matches('/'))
        .to_string()
}

pub fn original_url(host: &str, path: &str) -> String {
    format!("http://{host}/DCIM/{}", relative_dcim(path))
}

/// Z18/J11/J22 expect `time` and `sn` on media URLs. Other firmware treats
/// those parameters as an unknown request and serves the original file even
/// for `?type=thumb`, so only add them on the models that need them.
pub fn uses_signed_media_urls(model: &str) -> bool {
    matches!(model, "Z18" | "J11" | "J22")
}

/// Build an HTTP thumbnail URL.
///
/// `kind` is `thumb` or `screen` for photos. Videos are always fetched as their
/// `.THM` sidecar. Newer models also need `time` and `sn` query parameters.
pub fn thumbnail_url(
    host: &str,
    path: &str,
    kind: &str,
    time: Option<&str>,
    serial: Option<&str>,
) -> String {
    let is_video = MediaKind::from_name(path) == MediaKind::Video;
    let mut url = if is_video {
        let mut replaced = path.to_string();
        for extension in [".mp4", ".MP4", ".sec", ".SEC", ".mov", ".MOV"] {
            if replaced.ends_with(extension) {
                replaced.truncate(replaced.len() - extension.len());
                replaced.push_str(".THM");
                break;
            }
        }
        original_url(host, &replaced)
    } else {
        original_url(host, path)
    };

    let mut query: Vec<String> = Vec::new();
    if !is_video {
        query.push(format!("type={kind}"));
    }
    if let Some(time) = time {
        query.push(format!("time={}", urlencoding::encode(time)));
    }
    if let Some(serial) = serial {
        query.push(format!("sn={}", urlencoding::encode(serial)));
    }

    if !query.is_empty() {
        url.push('?');
        url.push_str(&query.join("&"));
    }

    url
}

pub fn default_output_name(path: &str) -> String {
    Path::new(path)
        .file_name()
        .map(|name| name.to_string_lossy().into_owned())
        .unwrap_or_else(|| "download.bin".to_string())
}

/// Download a URL to `dest`, creating parent directories as needed.
pub async fn download(client: &reqwest::Client, url: &str, dest: &Path) -> Result<u64> {
    if let Some(parent) = dest.parent() {
        if !parent.as_os_str().is_empty() {
            tokio::fs::create_dir_all(parent).await?;
        }
    }

    let response = client.get(url).send().await?.error_for_status()?;
    let mut file = tokio::fs::File::create(dest).await?;
    let mut stream = response.bytes_stream();
    let mut written = 0u64;

    while let Some(chunk) = stream.next().await {
        let chunk = chunk?;
        file.write_all(&chunk).await?;
        written += chunk.len() as u64;
    }

    file.flush().await?;
    Ok(written)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_plain_value() {
        assert_eq!(
            parse_file_value("1234|2020-08-01 12:00:00"),
            (1234, Some("2020-08-01 12:00:00".to_string()))
        );
    }

    #[test]
    fn hides_derived_sidecars() {
        assert!(is_derived_sidecar("YDXJ0353.THM"));
        assert!(is_derived_sidecar("YDXJ0353_thm.mp4"));
        assert!(is_derived_sidecar("YDXJ0353_thm.MP4"));
        assert!(!is_derived_sidecar("YDXJ0353.mp4"));
        assert!(!is_derived_sidecar("QUICK_YDXJ0353.mp4"));
    }

    #[test]
    fn derives_sidecar_paths_for_deletion() {
        assert_eq!(
            sidecar_candidates("/tmp/fuse_d/DCIM/100MEDIA/YDXJ0353.MP4"),
            vec![
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0353.THM".to_string(),
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0353.thm".to_string(),
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0353_thm.mp4".to_string(),
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0353_thm.MP4".to_string(),
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0353_THM.MP4".to_string(),
            ]
        );
        assert_eq!(
            sidecar_candidates("/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001.JPG"),
            vec![
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001.THM".to_string(),
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001.thm".to_string(),
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001_thm.mp4".to_string(),
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001_thm.MP4".to_string(),
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001_THM.MP4".to_string(),
            ]
        );
    }

    #[test]
    fn signs_media_urls_only_for_models_that_need_it() {
        for model in ["Z18", "J11", "J22"] {
            assert!(uses_signed_media_urls(model));
        }
        for model in ["", "Z13", "Z16", "Z26L"] {
            assert!(!uses_signed_media_urls(model));
        }
    }

    #[test]
    fn parses_bytes_value() {
        assert_eq!(
            parse_file_value("98765bytes|2020-08-01 12:00:00"),
            (98765, Some("2020-08-01 12:00:00".to_string()))
        );
    }

    #[test]
    fn parses_byte_value() {
        assert_eq!(parse_file_value("42byte|2020-08-01 12:00:00").0, 42);
    }

    #[test]
    fn parses_directory_count() {
        assert_eq!(
            parse_count_value("123|2020-08-01 12:00:00"),
            (123, Some("2020-08-01 12:00:00".to_string()))
        );
        assert!(is_media_dir("100MEDIA"));
        // The app uses a substring match, so `.bak` still counts.
        assert!(is_media_dir("100MEDIA.bak"));
        assert!(!is_media_dir("MEDIA100"));
        assert!(!is_media_dir("abcMEDIA"));
    }

    #[test]
    fn builds_photo_urls() {
        assert_eq!(
            original_url("192.168.42.1", "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001.jpg"),
            "http://192.168.42.1/DCIM/100MEDIA/YDXJ0001.jpg"
        );
        assert_eq!(
            thumbnail_url(
                "192.168.42.1",
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001.jpg",
                "thumb",
                None,
                None
            ),
            "http://192.168.42.1/DCIM/100MEDIA/YDXJ0001.jpg?type=thumb"
        );
        assert_eq!(
            thumbnail_url(
                "192.168.42.1",
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001.jpg",
                "screen",
                None,
                None
            ),
            "http://192.168.42.1/DCIM/100MEDIA/YDXJ0001.jpg?type=screen"
        );
    }

    #[test]
    fn builds_video_thumb_url() {
        assert_eq!(
            thumbnail_url(
                "192.168.42.1",
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0002.MP4",
                "thumb",
                Some("2020-08-01 12:00:00"),
                Some("ABC123")
            ),
            "http://192.168.42.1/DCIM/100MEDIA/YDXJ0002.THM?time=2020-08-01%2012%3A00%3A00&sn=ABC123"
        );
        assert_eq!(
            thumbnail_url(
                "192.168.42.1",
                "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0002.MP4",
                "screen",
                None,
                None
            ),
            "http://192.168.42.1/DCIM/100MEDIA/YDXJ0002.THM"
        );
    }

    #[test]
    fn classifies_media() {
        assert_eq!(MediaKind::from_name("a.JPG"), MediaKind::Photo);
        assert_eq!(MediaKind::from_name("a.mp4"), MediaKind::Video);
        assert_eq!(MediaKind::from_name("a.THM"), MediaKind::Video);
        assert_eq!(MediaKind::from_name("a.txt"), MediaKind::Other);
    }
}
