//! Integration tests against a tiny mock camera. No hardware required.

use std::time::Duration;

use serde_json::{Map, Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::time::timeout;

use yi_cam_core::camera::{BatteryReading, Camera};
use yi_cam_core::error::Error;
use yi_cam_core::media;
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

#[tokio::test]
async fn lists_media_even_when_root_counts_are_sizes() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();

    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":7}"#)
            .await
            .unwrap();

        // Root listing: the firmware reports `0 bytes` for directories, not
        // the number of files, so the client must not trust it as a count.
        let root = read_request(&mut socket, &mut buffer).await;
        assert_eq!(root["msg_id"].as_u64(), Some(1282));
        assert_eq!(root["param"], json!("/tmp/fuse_d/DCIM/ -D -S"));
        assert_eq!(root["from"].as_u64(), Some(0));
        assert_eq!(root["token"].as_u64(), Some(7));
        socket
            .write_all(
                br#"{"msg_id":1282,"rval":0,"listing":[{"100MEDIA/":"0 bytes|2008-01-01 00:10:14"}]}"#,
            )
            .await
            .unwrap();

        // The directory page must be requested even though the root count was
        // zero.
        let directory = read_request(&mut socket, &mut buffer).await;
        assert_eq!(directory["msg_id"].as_u64(), Some(1282));
        assert_eq!(
            directory["param"],
            json!("/tmp/fuse_d/DCIM/100MEDIA/ -D -S")
        );
        assert_eq!(directory["from"].as_u64(), Some(0));
        assert_eq!(directory["to"].as_u64(), Some(9));
        socket
            .write_all(
                br#"{"msg_id":1282,"rval":0,"listing":[{"YDXJ0351.jpg":"2907879 bytes|2008-01-01 00:10:16"}]}"#,
            )
            .await
            .unwrap();

        let close = read_request(&mut socket, &mut buffer).await;
        assert_eq!(close["msg_id"].as_u64(), Some(258));
        socket
            .write_all(br#"{"msg_id":258,"rval":0}"#)
            .await
            .unwrap();
    });

    let mut camera = Camera::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    let entries = camera.list_all_media(10).await.unwrap();
    assert_eq!(entries.len(), 1);
    assert_eq!(entries[0].name, "YDXJ0351.jpg");
    assert_eq!(entries[0].size, 2_907_879);
    assert_eq!(entries[0].path, "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0351.jpg");

    camera.close().await.unwrap();
    server.await.unwrap();
}

#[tokio::test]
async fn starts_preview_with_none_force() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();

    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":11}"#)
            .await
            .unwrap();

        let preview = read_request(&mut socket, &mut buffer).await;
        assert_eq!(preview["msg_id"].as_u64(), Some(259));
        assert_eq!(preview["token"].as_u64(), Some(11));
        assert_eq!(preview["param"], json!("none_force"));
        socket
            .write_all(br#"{"msg_id":259,"rval":0}"#)
            .await
            .unwrap();

        let close = read_request(&mut socket, &mut buffer).await;
        assert_eq!(close["msg_id"].as_u64(), Some(258));
        socket
            .write_all(br#"{"msg_id":258,"rval":0}"#)
            .await
            .unwrap();
    });

    let mut camera = Camera::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    camera.start_preview().await.unwrap();
    camera.close().await.unwrap();
    server.await.unwrap();
}

#[tokio::test]
async fn reads_battery_after_an_unsolicited_adapter_frame() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();

    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":9}"#)
            .await
            .unwrap();

        // Some firmware pushes adapter state through `msg_id 13` before the
        // actual battery response. The client must look past it.
        let info = read_request(&mut socket, &mut buffer).await;
        assert_eq!(info["msg_id"].as_u64(), Some(13));
        socket
            .write_all(
                br#"{"msg_id":13,"rval":0,"type":"adapter","param":"-1"}{"msg_id":13,"rval":0,"type":"battery","param":"87"}"#,
            )
            .await
            .unwrap();

        // The battery frame is already buffered, so the retry request is only
        // read by the mock before the session closes.
        let retry = read_request(&mut socket, &mut buffer).await;
        assert_eq!(retry["msg_id"].as_u64(), Some(13));

        let close = read_request(&mut socket, &mut buffer).await;
        assert_eq!(close["msg_id"].as_u64(), Some(258));
        socket
            .write_all(br#"{"msg_id":258,"rval":0}"#)
            .await
            .unwrap();
    });

    let mut camera = Camera::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    assert_eq!(
        camera.probe_battery().await.unwrap(),
        Some(BatteryReading {
            level: "87".to_string(),
            charging: false,
        })
    );
    assert_eq!(camera.setting("battery"), Some("87"));
    assert!(!camera.battery_charging());

    camera.close().await.unwrap();
    server.await.unwrap();
}

#[tokio::test]
async fn reports_usb_power_as_charging() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();

    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":12}"#)
            .await
            .unwrap();

        let info = read_request(&mut socket, &mut buffer).await;
        assert_eq!(info["msg_id"].as_u64(), Some(13));
        socket
            .write_all(br#"{"msg_id":13,"rval":0,"type":"adapter","param":"100"}"#)
            .await
            .unwrap();

        let close = read_request(&mut socket, &mut buffer).await;
        assert_eq!(close["msg_id"].as_u64(), Some(258));
        socket
            .write_all(br#"{"msg_id":258,"rval":0}"#)
            .await
            .unwrap();
    });

    let mut camera = Camera::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    assert_eq!(
        camera.probe_battery().await.unwrap(),
        Some(BatteryReading {
            level: "100".to_string(),
            charging: true,
        })
    );
    assert!(camera.battery_charging());

    camera.close().await.unwrap();
    server.await.unwrap();
}

#[tokio::test]
async fn reports_unknown_usb_level_as_charging() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();

    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":12}"#)
            .await
            .unwrap();

        // USB power on this firmware: two `adapter` frames with an unknown
        // level (`param: -1`); no numeric battery is available.
        for _ in 0..2 {
            let info = read_request(&mut socket, &mut buffer).await;
            assert_eq!(info["msg_id"].as_u64(), Some(13));
            socket
                .write_all(br#"{"msg_id":13,"rval":0,"type":"adapter","param":"-1"}"#)
                .await
                .unwrap();
        }

        let close = read_request(&mut socket, &mut buffer).await;
        assert_eq!(close["msg_id"].as_u64(), Some(258));
        socket
            .write_all(br#"{"msg_id":258,"rval":0}"#)
            .await
            .unwrap();
    });

    let mut camera = Camera::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    assert_eq!(camera.probe_battery().await.unwrap(), None);
    assert!(camera.battery_charging());
    assert_eq!(camera.setting("battery"), None);

    camera.close().await.unwrap();
    server.await.unwrap();
}

#[tokio::test]
async fn deletes_media_with_its_sidecars() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let path = "/tmp/fuse_d/DCIM/100MEDIA/YDXJ0353.MP4";

    let expected = media::sidecar_candidates(path);
    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":3}"#)
            .await
            .unwrap();

        let original = read_request(&mut socket, &mut buffer).await;
        assert_eq!(original["msg_id"].as_u64(), Some(1281));
        assert_eq!(original["param"], json!(path));
        socket
            .write_all(br#"{"msg_id":1281,"rval":0}"#)
            .await
            .unwrap();

        for sidecar in &expected {
            let request = read_request(&mut socket, &mut buffer).await;
            assert_eq!(request["msg_id"].as_u64(), Some(1281));
            assert_eq!(request["param"], json!(sidecar));
            socket
                .write_all(br#"{"msg_id":1281,"rval":0}"#)
                .await
                .unwrap();
        }

        let close = read_request(&mut socket, &mut buffer).await;
        assert_eq!(close["msg_id"].as_u64(), Some(258));
        socket
            .write_all(br#"{"msg_id":258,"rval":0}"#)
            .await
            .unwrap();
    });

    let mut camera = Camera::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    camera.delete_media(path).await.unwrap();
    camera.close().await.unwrap();
    server.await.unwrap();
}

#[tokio::test]
async fn updates_wifi_with_the_combined_setting() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();

    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":4}"#)
            .await
            .unwrap();

        let settings = read_request(&mut socket, &mut buffer).await;
        assert_eq!(settings["msg_id"].as_u64(), Some(3));
        socket
            .write_all(
                br#"{"msg_id":3,"rval":0,"param":[{"wifi_update":"on"},{"wifi_ssid":"OLD"}]}"#,
            )
            .await
            .unwrap();

        let update = read_request(&mut socket, &mut buffer).await;
        assert_eq!(update["msg_id"].as_u64(), Some(2));
        assert_eq!(update["type"], json!("wifi_update"));
        assert_eq!(
            update["param"],
            json!("wifi_ssid:NEW_SSID,wifi_password:secret123,reboot:1")
        );
        socket
            .write_all(br#"{"msg_id":2,"rval":0,"type":"wifi_update"}"#)
            .await
            .unwrap();

        let close = read_request(&mut socket, &mut buffer).await;
        assert_eq!(close["msg_id"].as_u64(), Some(258));
        socket
            .write_all(br#"{"msg_id":258,"rval":0}"#)
            .await
            .unwrap();
    });

    let mut camera = Camera::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    camera.refresh_settings().await.unwrap();
    camera
        .set_wifi_credentials("NEW_SSID", "secret123")
        .await
        .unwrap();
    camera.close().await.unwrap();
    server.await.unwrap();
}

#[tokio::test]
async fn reads_model_from_session_start_when_settings_omit_it() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();

    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":4,"model":"Z18"}"#)
            .await
            .unwrap();

        let settings = read_request(&mut socket, &mut buffer).await;
        assert_eq!(settings["msg_id"].as_u64(), Some(3));
        socket
            .write_all(br#"{"msg_id":3,"rval":0,"param":[{"serial_number":"ABC"}]}"#)
            .await
            .unwrap();

        let close = read_request(&mut socket, &mut buffer).await;
        assert_eq!(close["msg_id"].as_u64(), Some(258));
        socket
            .write_all(br#"{"msg_id":258,"rval":0}"#)
            .await
            .unwrap();
    });

    let mut camera = Camera::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    assert_eq!(camera.model(), "Z18");
    camera.refresh_settings().await.unwrap();
    assert_eq!(camera.setting("model"), None);
    assert_eq!(camera.model(), "Z18");
    camera.close().await.unwrap();
    server.await.unwrap();
}

#[tokio::test]
async fn defaults_missing_model_to_z13() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();

    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let mut buffer = Vec::new();

        let start = read_request(&mut socket, &mut buffer).await;
        assert_eq!(start["msg_id"].as_u64(), Some(257));
        socket
            .write_all(br#"{"msg_id":257,"rval":0,"param":9}"#)
            .await
            .unwrap();

        let settings = read_request(&mut socket, &mut buffer).await;
        assert_eq!(settings["msg_id"].as_u64(), Some(3));
        socket
            .write_all(br#"{"msg_id":3,"rval":0,"param":[{"model":""},{"serial_number":"ABC"}]}"#)
            .await
            .unwrap();

        let close = read_request(&mut socket, &mut buffer).await;
        assert_eq!(close["msg_id"].as_u64(), Some(258));
        socket
            .write_all(br#"{"msg_id":258,"rval":0}"#)
            .await
            .unwrap();
    });

    let mut camera = Camera::connect(ConnectionConfig::new(
        address.ip().to_string(),
        address.port(),
        Duration::from_secs(2),
    ))
    .await
    .unwrap();

    camera.refresh_settings().await.unwrap();
    assert_eq!(camera.model(), "Z13");
    camera.close().await.unwrap();
    server.await.unwrap();
}
