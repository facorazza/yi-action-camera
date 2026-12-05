//! Integration tests against a tiny mock camera. No hardware required.

use std::time::Duration;

use serde_json::{Map, Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::time::timeout;

use yi_cam_core::error::Error;
use yi_cam_core::transport::{Connection, ConnectionConfig};

async fn read_request(socket: &mut TcpStream, buffer: &mut Vec<u8>) -> Value {
    let mut chunk = [0u8; 4096];
    loop {
        // Test requests are single flat JSON objects.
        if let Some(end) = buffer.iter().position(|byte| *byte == b'}') {
            let value = serde_json::from_slice(&buffer[..=end]).expect("valid request json");
            buffer.drain(..=end);
            return value;
        }

        let read = timeout(Duration::from_secs(2), socket.read(&mut chunk))
            .await
            .expect("server read timed out")
            .expect("server read failed");
        assert!(read > 0, "client closed unexpectedly");
        buffer.extend_from_slice(&chunk[..read]);
    }
}

#[tokio::test]
async fn session_correlation_and_error_response() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();

    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        assert_eq!(start["token"].as_u64(), Some(0));
        assert_eq!(start["param"].as_u64(), Some(0));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":42}"#)
            .await
            .unwrap();

        let settings = read_request(&mut socket, &mut buffer).await;
        assert_eq!(settings["msg_id"].as_u64(), Some(3));
        assert_eq!(settings["token"].as_u64(), Some(42));

        // An unsolicited notification must not be mistaken for the response.
        socket
            .write_all(
                br#"{"msg_id":7,"type":"photo_taken"}{"msg_id":3,"rval":0,"param":[{"model":"Z18"}]}"#,
            )
            .await
            .unwrap();

        let failing = read_request(&mut socket, &mut buffer).await;
        assert_eq!(failing["msg_id"].as_u64(), Some(2));
        socket
            .write_all(br#"{"msg_id":2,"rval":-21,"type":"system_mode"}"#)
            .await
            .unwrap();
    });

    let mut connection = Connection::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    assert_eq!(connection.start_session().await.unwrap(), 42);

    let response = connection.request(3, Map::new()).await.unwrap();
    assert_eq!(response["param"][0]["model"], json!("Z18"));

    let error = connection.request(2, Map::new()).await.unwrap_err();
    match error {
        Error::Command { msg_id, rval, .. } => {
            assert_eq!(msg_id, 2);
            assert_eq!(rval, -21);
        }
        other => panic!("expected a command error, got {other:?}"),
    }

    server.await.unwrap();
}
