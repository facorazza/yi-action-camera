//! TCP control transport: concatenated JSON framing, session token, serialized
//! request/response correlation.

use std::time::Duration;

use bytes::{Buf, BytesMut};
use serde_json::{Map, Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::time::Instant;

use crate::error::{Error, Result};
use crate::protocol::msg;

const READ_CHUNK: usize = 16 * 1024;
const MAX_FRAME: usize = 8 * 1024 * 1024;

#[derive(Debug, Clone)]
pub struct ConnectionConfig {
    pub host: String,
    pub port: u16,
    pub timeout: Duration,
}

impl Default for ConnectionConfig {
    fn default() -> Self {
        Self {
            host: "192.168.42.1".to_string(),
            port: 7878,
            timeout: Duration::from_secs(10),
        }
    }
}

impl ConnectionConfig {
    pub fn new(host: impl Into<String>, port: u16, timeout: Duration) -> Self {
        Self {
            host: host.into(),
            port,
            timeout,
        }
    }
}

pub struct Connection {
    stream: TcpStream,
    buf: BytesMut,
    token: Option<i64>,
    session_model: Option<String>,
    cfg: ConnectionConfig,
}

impl Connection {
    pub async fn connect(cfg: ConnectionConfig) -> Result<Self> {
        let stream = tokio::time::timeout(
            cfg.timeout,
            TcpStream::connect((cfg.host.as_str(), cfg.port)),
        )
        .await
        .map_err(|_| Error::ConnectTimeout)??;

        let _ = stream.set_nodelay(true);

        Ok(Self {
            stream,
            buf: BytesMut::with_capacity(READ_CHUNK),
            token: None,
            session_model: None,
            cfg,
        })
    }

    pub fn host(&self) -> &str {
        &self.cfg.host
    }

    pub fn port(&self) -> u16 {
        self.cfg.port
    }

    pub fn token(&self) -> Option<i64> {
        self.token
    }

    /// The model reported alongside the session start response, when present.
    ///
    /// Classic firmware may omit `model` from `GET_ALL_SETTINGS`; the official
    /// app reads it from the `257` response (falling back to `Z13`).
    pub fn session_model(&self) -> Option<&str> {
        self.session_model.as_deref()
    }

    /// Perform the 257 handshake and store the session token.
    pub async fn start_session(&mut self) -> Result<i64> {
        let mut params = Map::new();
        params.insert("param".to_string(), json!(0));
        params.insert("heartbeat".to_string(), json!(1));

        let response = self.request(msg::START_SESSION, params).await?;
        self.session_model = response
            .get("model")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|model| !model.is_empty())
            .map(str::to_string);
        let token = response
            .get("param")
            .and_then(|v| {
                v.as_i64()
                    .or_else(|| v.as_str().and_then(|s| s.parse::<i64>().ok()))
            })
            .ok_or(Error::NoToken)?;

        if token < 0 {
            return Err(Error::NoToken);
        }

        self.token = Some(token);
        Ok(token)
    }

    /// Send a request and wait for the response with the same `msg_id`.
    ///
    /// Notifications (`msg_id 7`) and unrelated responses are logged and skipped,
    /// matching the Android app's serialized request model.
    pub async fn request(&mut self, msg_id: u32, params: Map<String, Value>) -> Result<Value> {
        self.send(msg_id, params).await?;

        let deadline = Instant::now() + self.cfg.timeout;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err(Error::Timeout(msg_id));
            }

            let value = tokio::time::timeout(remaining, self.read_value())
                .await
                .map_err(|_| Error::Timeout(msg_id))??;

            let response_id = value
                .get("msg_id")
                .and_then(Value::as_u64)
                .unwrap_or_default() as u32;

            if response_id != msg_id {
                tracing::debug!(
                    msg_id = response_id,
                    waiting_for = msg_id,
                    "skipping unrelated frame"
                );
                continue;
            }

            let rval = value.get("rval").and_then(Value::as_i64).unwrap_or(0);
            if rval != 0 {
                return Err(Error::Command {
                    msg_id,
                    rval,
                    body: value,
                });
            }

            return Ok(value);
        }
    }

    /// Write a request without waiting for its response. Used for heartbeats.
    pub async fn send(&mut self, msg_id: u32, params: Map<String, Value>) -> Result<()> {
        let mut object = Map::new();
        object.insert("msg_id".to_string(), json!(msg_id));
        object.insert("token".to_string(), json!(self.token.unwrap_or(0)));
        for (key, value) in params {
            object.insert(key, value);
        }

        let text = serde_json::to_string(&Value::Object(object))?;
        tracing::debug!(msg_id, payload = %text, "camera request");

        self.stream.write_all(text.as_bytes()).await?;
        self.stream.flush().await?;
        Ok(())
    }

    pub async fn heartbeat(&mut self) -> Result<()> {
        self.send(msg::HEARTBEAT, Map::new()).await
    }

    /// Ask the camera to end the session, then close the socket.
    pub async fn end_session(&mut self) -> Result<()> {
        if self.token.is_some() {
            let _ =
                tokio::time::timeout(self.cfg.timeout, self.request(msg::END_SESSION, Map::new()))
                    .await;
        }
        let _ = self.stream.shutdown().await;
        Ok(())
    }

    /// Read the next `msg_id 7` notification. Other frames are skipped.
    pub async fn next_notification(&mut self) -> Result<Value> {
        loop {
            let value = self.read_value().await?;
            let id = value
                .get("msg_id")
                .and_then(Value::as_u64)
                .unwrap_or_default();
            if id == msg::NOTIFICATION as u64 {
                return Ok(value);
            }
        }
    }

    async fn read_value(&mut self) -> Result<Value> {
        loop {
            if let Some(parsed) = extract_frame(&mut self.buf) {
                return Ok(parsed?);
            }

            if self.buf.len() > MAX_FRAME {
                return Err(Error::Other(format!(
                    "control frame exceeded {MAX_FRAME} bytes"
                )));
            }

            let mut chunk = [0u8; READ_CHUNK];
            let read = tokio::time::timeout(self.cfg.timeout, self.stream.read(&mut chunk))
                .await
                .map_err(|_| Error::ReadTimeout)??;

            if read == 0 {
                return Err(Error::ConnectionClosed);
            }

            self.buf.extend_from_slice(&chunk[..read]);
        }
    }
}

/// Extract one balanced JSON object from the front of `buf`.
///
/// Scans for `{`, tracks nesting while ignoring braces inside strings, and
/// returns the parsed value. Returns `None` when the object is incomplete.
fn extract_frame(buf: &mut BytesMut) -> Option<std::result::Result<Value, serde_json::Error>> {
    let start = buf.iter().position(|byte| *byte == b'{')?;
    if start > 0 {
        buf.advance(start);
    }

    let mut depth = 0usize;
    let mut in_string = false;
    let mut escaped = false;
    let mut end = None;

    for (index, byte) in buf.iter().enumerate() {
        if in_string {
            if escaped {
                escaped = false;
            } else if *byte == b'\\' {
                escaped = true;
            } else if *byte == b'"' {
                in_string = false;
            }
            continue;
        }

        match *byte {
            b'"' => in_string = true,
            b'{' => depth += 1,
            b'}' => {
                depth = depth.saturating_sub(1);
                if depth == 0 {
                    end = Some(index + 1);
                    break;
                }
            }
            _ => {}
        }
    }

    let end = end?;
    let frame = buf.split_to(end);
    Some(serde_json::from_slice(&frame))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn parses_one_object() {
        let mut buf = BytesMut::from(br#"{"msg_id":1,"rval":0}"#.as_slice());
        let value = extract_frame(&mut buf).unwrap().unwrap();
        assert_eq!(value["msg_id"], json!(1));
        assert!(buf.is_empty());
    }

    #[test]
    fn parses_concatenated_objects() {
        let mut buf =
            BytesMut::from(br#"{"msg_id":7,"type":"photo_taken"}{"msg_id":2,"rval":0}"#.as_slice());

        let first = extract_frame(&mut buf).unwrap().unwrap();
        assert_eq!(first["type"], json!("photo_taken"));

        let second = extract_frame(&mut buf).unwrap().unwrap();
        assert_eq!(second["msg_id"], json!(2));
        assert!(buf.is_empty());
    }

    #[test]
    fn waits_for_partial_object() {
        let mut buf = BytesMut::from(br#"{"msg_id":3,"param":[{"model":"Z18"#.as_slice());
        assert!(extract_frame(&mut buf).is_none());

        buf.extend_from_slice(br#""}]}"#.as_slice());
        let value = extract_frame(&mut buf).unwrap().unwrap();
        assert_eq!(value["param"][0]["model"], json!("Z18"));
    }

    #[test]
    fn ignores_braces_in_strings_and_escapes() {
        let mut buf = BytesMut::from(
            br#"{"msg_id":2,"type":"setting_changed","param":"weird { brace }","value":"a\"}b"}"#
                .as_slice(),
        );
        let value = extract_frame(&mut buf).unwrap().unwrap();
        assert_eq!(value["param"], json!("weird { brace }"));
        assert_eq!(value["value"], json!("a\"}b"));
    }

    #[test]
    fn skips_leading_garbage() {
        let mut buf = BytesMut::from(b"\r\n  {\"msg_id\":1}".as_slice());
        let value = extract_frame(&mut buf).unwrap().unwrap();
        assert_eq!(value["msg_id"], json!(1));
    }

    #[test]
    fn handles_nested_arrays_of_objects() {
        let mut buf = BytesMut::from(
            br#"{"msg_id":1282,"listing":[{"a.jpg":"1|2020-01-01 00:00:00"},{"b.mp4":"2|2020-01-01 00:00:01"}]}"#
                .as_slice(),
        );
        let value = extract_frame(&mut buf).unwrap().unwrap();
        assert_eq!(value["listing"].as_array().unwrap().len(), 2);
    }
}
