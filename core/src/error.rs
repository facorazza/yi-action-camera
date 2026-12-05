use serde_json::Value;

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("connection timed out")]
    ConnectTimeout,

    #[error("timed out waiting for a response to msg_id {0}")]
    Timeout(u32),

    #[error("timed out waiting for a response")]
    ReadTimeout,

    #[error("timed out waiting for a camera notification")]
    NotificationTimeout,

    #[error("camera closed the connection")]
    ConnectionClosed,

    #[error("io error: {0}")]
    Io(#[from] std::io::Error),

    #[error("json error: {0}")]
    Json(#[from] serde_json::Error),

    #[error("http error: {0}")]
    Http(#[from] reqwest::Error),

    #[error("camera returned rval={rval} for msg_id {msg_id}: {body}")]
    Command { msg_id: u32, rval: i64, body: Value },

    #[error("camera did not return a valid session token")]
    NoToken,

    #[error("{0}")]
    Other(String),
}

pub type Result<T> = std::result::Result<T, Error>;
