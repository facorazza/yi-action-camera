use std::path::PathBuf;
use std::process::Command as ProcessCommand;
use std::time::Duration;

use anyhow::{Context, Result as AnyResult, bail};
use clap::{Parser, Subcommand};
use serde_json::{Map, Value, json};

use yi_cam_core::camera::Camera;
use yi_cam_core::media;
use yi_cam_core::protocol::msg;
use yi_cam_core::transport::ConnectionConfig;

#[derive(Debug, Parser)]
#[command(
    name = "yi-cam",
    version,
    about = "Minimal Rust client for YI action cameras (TCP 7878 JSON protocol)"
)]
struct Cli {
    /// Camera address (the camera is usually the Wi-Fi AP at 192.168.42.1).
    #[arg(long, default_value = "192.168.42.1", global = true)]
    host: String,

    /// Control port.
    #[arg(long, default_value_t = 7878, global = true)]
    port: u16,

    /// Per-request timeout in seconds.
    #[arg(long, default_value_t = 10, global = true)]
    timeout: u64,

    #[command(subcommand)]
    command: Cmd,
}

#[derive(Debug, Subcommand)]
enum Cmd {
    /// Show model, firmware, battery, SD state and current mode.
    Info {
        #[arg(long)]
        json: bool,
    },

    /// Read or write settings.
    Settings {
        #[command(subcommand)]
        cmd: SettingsCmd,
    },

    /// Send msg_id 1 for an arbitrary status type.
    Status {
        kind: String,
        #[arg(long)]
        json: bool,
    },

    /// Show SD card total/free space.
    Sd {
        #[arg(long)]
        json: bool,
    },

    /// Switch system mode (`record` or `capture`).
    Mode { mode: String },

    /// Take a photo with the selected capture mode.
    Photo {
        /// normal, timer, burst, timelapse
        #[arg(long, default_value = "normal")]
        capture_mode: String,

        /// Mode option, e.g. `off`, `5s`, `10`, `0.5`.
        #[arg(long, default_value = "off")]
        option: String,

        /// Wait for the camera's completion notification.
        #[arg(long)]
        wait: bool,
    },

    /// Start or stop video recording.
    Record {
        #[command(subcommand)]
        cmd: RecordCmd,
    },

    /// List media. Without --dir, all DCIM directories are paged.
    Files {
        /// Directory path or name, e.g. `100MEDIA` or `/tmp/fuse_d/DCIM/100MEDIA`.
        #[arg(long)]
        dir: Option<String>,

        #[arg(long, default_value_t = 200)]
        limit: usize,

        #[arg(long)]
        json: bool,
    },

    /// Download an original over HTTP.
    Download {
        /// Full camera path, bare filename, or path suffix.
        path: String,

        #[arg(long, default_value = "downloads")]
        out: PathBuf,
    },

    /// Download a thumbnail over HTTP.
    Thumb {
        /// Full camera path, bare filename, or path suffix.
        path: String,

        /// `thumb` or `screen` (photos); videos always use their `.THM` sidecar.
        #[arg(long, default_value = "thumb")]
        kind: String,

        #[arg(long)]
        out: Option<PathBuf>,

        /// Override the listing date used for the `time` query parameter.
        #[arg(long)]
        time: Option<String>,
    },

    /// Delete a file. Requires --yes.
    Delete {
        path: String,

        #[arg(long)]
        yes: bool,
    },

    /// Print the RTSP preview URL, optionally opening it in a player.
    Preview {
        #[arg(long)]
        open: bool,
    },

    /// Send a raw command. Requires --dangerous or YI_CAM_ALLOW_RAW=1.
    Raw {
        msg_id: u32,

        /// JSON object with extra request fields.
        #[arg(long)]
        params: Option<String>,

        #[arg(long)]
        dangerous: bool,
    },

    /// Print raw notification frames (msg_id 7).
    Watch {
        #[arg(long, default_value_t = 60)]
        seconds: u64,
    },
}

#[derive(Debug, Subcommand)]
enum SettingsCmd {
    /// Read all settings.
    List {
        #[arg(long)]
        json: bool,
    },
    /// Read one setting.
    Get { name: String },
    /// Write one setting.
    Set { name: String, value: String },
}

#[derive(Debug, Subcommand)]
enum RecordCmd {
    Start,
    Stop,
}

#[tokio::main]
async fn main() {
    init_tracing();

    if let Err(error) = run().await {
        eprintln!("error: {error:#}");
        std::process::exit(1);
    }
}

fn init_tracing() {
    let filter = tracing_subscriber::EnvFilter::try_from_default_env()
        .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("warn"));
    tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_writer(std::io::stderr)
        .without_time()
        .init();
}

async fn run() -> AnyResult<()> {
    let cli = Cli::parse();
    let config = ConnectionConfig::new(
        cli.host.clone(),
        cli.port,
        Duration::from_secs(cli.timeout.max(1)),
    );

    let mut camera = Camera::connect(config)
        .await
        .with_context(|| format!("connect to camera at {}", cli.host))?;

    let result = dispatch(&mut camera, cli.command).await;
    let _ = camera.close().await;
    result
}

async fn dispatch(camera: &mut Camera, command: Cmd) -> AnyResult<()> {
    match command {
        Cmd::Info { json } => info(camera, json).await,
        Cmd::Settings { cmd } => settings(camera, cmd).await,
        Cmd::Status { kind, json } => {
            let response = camera.status(&kind).await?;
            if json {
                println!("{}", serde_json::to_string_pretty(&response)?);
            } else if let Some(param) = response.get("param") {
                println!("{}", display_value(param));
            } else {
                println!("{}", serde_json::to_string_pretty(&response)?);
            }
            Ok(())
        }
        Cmd::Sd { json } => sd(camera, json).await,
        Cmd::Mode { mode } => {
            camera.set_system_mode(&mode).await?;
            println!("system_mode = {}", mode);
            Ok(())
        }
        Cmd::Photo {
            capture_mode,
            option,
            wait,
        } => {
            camera.take_photo(&capture_mode, &option).await?;
            println!("capture requested ({capture_mode};{option})");

            if wait {
                let notification = camera
                    .wait_for_notification(
                        &[
                            "photo_taken",
                            "precise_cont_complete",
                            "burst_complete",
                            "self_capture_stop",
                        ],
                        Duration::from_secs(30),
                    )
                    .await?;
                println!("{}", serde_json::to_string_pretty(&notification)?);
            }
            Ok(())
        }
        Cmd::Record { cmd } => match cmd {
            RecordCmd::Start => {
                camera.start_recording().await?;
                println!("recording start requested");
                Ok(())
            }
            RecordCmd::Stop => {
                camera.stop_recording().await?;
                println!("recording stop requested");
                Ok(())
            }
        },
        Cmd::Files { dir, limit, json } => files(camera, dir, limit, json).await,
        Cmd::Download { path, out } => download(camera, &path, &out).await,
        Cmd::Thumb {
            path,
            kind,
            out,
            time,
        } => thumb(camera, &path, &kind, out, time).await,
        Cmd::Delete { path, yes } => {
            if !yes {
                bail!("refusing to delete without --yes");
            }
            let (path, _) = resolve_media(camera, &path).await?;
            camera.delete_file(&path).await?;
            println!("deleted {path}");
            Ok(())
        }
        Cmd::Preview { open } => preview(camera.host(), open),
        Cmd::Raw {
            msg_id,
            params,
            dangerous,
        } => raw(camera, msg_id, params, dangerous).await,
        Cmd::Watch { seconds } => watch(camera, seconds).await,
    }
}

async fn info(camera: &mut Camera, json: bool) -> AnyResult<()> {
    camera.refresh_settings().await?;

    let app_status = camera
        .app_status()
        .await
        .unwrap_or_else(|_| "unknown".to_string());
    let total = sd_bytes(camera, "total").await;
    let free = sd_bytes(camera, "free").await;

    let model = camera.setting("model").unwrap_or("-");
    let serial = camera.setting("serial_number").unwrap_or("-");
    let firmware = camera.setting("sw_version").unwrap_or("-");
    let battery = camera.setting("battery").unwrap_or("-");
    let sd_card = camera.setting("sd_card_status").unwrap_or("-");
    let system_mode = camera.setting("system_mode").unwrap_or("-");
    let capture_mode = camera.setting("capture_mode").unwrap_or("-");
    let record_mode = camera.setting("rec_mode").unwrap_or("-");
    let wifi = camera.setting("wifi_ssid").unwrap_or("-");

    if json {
        let value = json!({
            "host": camera.host(),
            "model": model,
            "serial_number": serial,
            "firmware": firmware,
            "battery": battery,
            "sd_card_status": sd_card,
            "sd_total_bytes": total,
            "sd_free_bytes": free,
            "system_mode": system_mode,
            "capture_mode": capture_mode,
            "record_mode": record_mode,
            "wifi_ssid": wifi,
            "app_status": app_status,
        });
        println!("{}", serde_json::to_string_pretty(&value)?);
        return Ok(());
    }

    println!("host:           {}", camera.host());
    println!("model:          {model}");
    println!("serial:         {serial}");
    println!("firmware:       {firmware}");
    println!("battery:        {battery}");
    println!("sd card:        {sd_card}");
    if let (Some(total), Some(free)) = (total, free) {
        println!(
            "sd space:       {} free of {}",
            human_size(free),
            human_size(total)
        );
    }
    println!("system mode:    {system_mode}");
    println!("capture mode:   {capture_mode}");
    println!("record mode:    {record_mode}");
    println!("wifi ssid:      {wifi}");
    println!("app status:     {app_status}");
    Ok(())
}

async fn settings(camera: &mut Camera, command: SettingsCmd) -> AnyResult<()> {
    match command {
        SettingsCmd::List { json } => {
            camera.refresh_settings().await?;
            if json {
                println!("{}", serde_json::to_string_pretty(camera.settings())?);
            } else {
                for (name, value) in camera.settings() {
                    println!("{name} = {value}");
                }
            }
            Ok(())
        }
        SettingsCmd::Get { name } => {
            camera.refresh_settings().await?;
            match camera.setting(&name) {
                Some(value) => println!("{value}"),
                None => bail!("camera did not report setting `{name}`"),
            }
            Ok(())
        }
        SettingsCmd::Set { name, value } => {
            camera.set_setting(&name, &value).await?;
            println!("{name} = {value}");
            Ok(())
        }
    }
}

async fn sd(camera: &mut Camera, json: bool) -> AnyResult<()> {
    let total = sd_bytes(camera, "total").await.context("read SD total")?;
    let free = sd_bytes(camera, "free").await.context("read SD free")?;

    if json {
        let value = json!({ "total_bytes": total, "free_bytes": free });
        println!("{}", serde_json::to_string_pretty(&value)?);
    } else {
        println!("total: {}", human_size(total));
        println!("free:  {}", human_size(free));
        if total > 0 {
            println!(
                "used:  {:.1}%",
                (total - free.min(total)) as f64 / total as f64 * 100.0
            );
        }
    }
    Ok(())
}

async fn sd_bytes(camera: &mut Camera, kind: &str) -> Option<u64> {
    let response = camera.sd_info(kind).await.ok()?;
    response.get("param").and_then(|value| {
        value
            .as_u64()
            .or_else(|| value.as_str().and_then(|text| text.parse().ok()))
    })
}

async fn files(
    camera: &mut Camera,
    dir: Option<String>,
    limit: usize,
    json: bool,
) -> AnyResult<()> {
    if limit == 0 {
        println!("no media found");
        return Ok(());
    }

    let entries = match dir {
        Some(dir) => {
            let path = normalize_dir(&dir);
            let to = (limit - 1) as u32;
            camera.list_dir(&path, 0, to).await?
        }
        None => camera.list_all_media(limit).await?,
    };

    if json {
        println!("{}", serde_json::to_string_pretty(&entries)?);
        return Ok(());
    }

    if entries.is_empty() {
        println!("no media found");
        return Ok(());
    }

    println!("{:<8} {:>10}  {:<19}  path", "kind", "size", "date");
    for entry in entries {
        println!(
            "{:<8} {:>10}  {:<19}  {}",
            entry.kind.as_str(),
            human_size(entry.size),
            entry.date.as_deref().unwrap_or("-"),
            entry.path
        );
    }
    Ok(())
}

async fn download(camera: &mut Camera, input: &str, out: &std::path::Path) -> AnyResult<()> {
    let (path, _) = resolve_media(camera, input).await?;
    let url = media::original_url(camera.host(), &path);
    let name = media::default_output_name(&path);
    let destination = out.join(name);
    let client = http_client()?;

    let bytes = media::download(&client, &url, &destination)
        .await
        .with_context(|| format!("download {url}"))?;

    println!(
        "downloaded {url} -> {} ({})",
        destination.display(),
        human_size(bytes)
    );
    Ok(())
}

async fn thumb(
    camera: &mut Camera,
    input: &str,
    kind: &str,
    out: Option<PathBuf>,
    time: Option<String>,
) -> AnyResult<()> {
    if kind != "thumb" && kind != "screen" {
        bail!("--kind must be `thumb` or `screen`");
    }

    let (path, listing_date) = resolve_media(camera, input).await?;
    // Only Z18/J11/J22 accept (and need) `time`/`sn`; appending them on other
    // models makes the camera return the original instead of a thumbnail.
    let signed = media::uses_signed_media_urls(camera.model());
    let date = if signed {
        time.as_deref().or(listing_date.as_deref())
    } else {
        None
    };
    let serial = if signed {
        camera.serial_number().map(str::to_string)
    } else {
        None
    };
    let url = media::thumbnail_url(
        camera.host(),
        &path,
        kind,
        date,
        if signed { serial.as_deref() } else { None },
    );
    let destination = out.unwrap_or_else(|| {
        let name = media::default_output_name(&path);
        let stem = std::path::Path::new(&name)
            .file_stem()
            .map(|stem| stem.to_string_lossy().into_owned())
            .unwrap_or(name);
        PathBuf::from(format!("{kind}_{stem}.jpg"))
    });
    let client = http_client()?;

    let bytes = media::download(&client, &url, &destination)
        .await
        .with_context(|| format!("download thumbnail {url}"))?;

    println!(
        "downloaded {url} -> {} ({})",
        destination.display(),
        human_size(bytes)
    );
    Ok(())
}

fn preview(host: &str, open: bool) -> AnyResult<()> {
    let url = format!("rtsp://{host}/live");
    println!("{url}");

    if !open {
        return Ok(());
    }

    let players: [(&str, Vec<&str>); 2] = [
        ("mpv", vec!["--no-terminal", url.as_str()]),
        (
            "ffplay",
            vec!["-autoexit", "-rtsp_transport", "tcp", url.as_str()],
        ),
    ];

    for (program, arguments) in players {
        match ProcessCommand::new(program).args(arguments).spawn() {
            Ok(mut child) => {
                let status = child.wait()?;
                if !status.success() {
                    bail!("{program} exited with {status}");
                }
                return Ok(());
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => return Err(error.into()),
        }
    }

    bail!("no supported player found (install mpv or ffplay), or use the printed URL")
}

async fn raw(
    camera: &mut Camera,
    msg_id: u32,
    params: Option<String>,
    dangerous: bool,
) -> AnyResult<()> {
    if !dangerous && std::env::var("YI_CAM_ALLOW_RAW").as_deref() != Ok("1") {
        bail!(
            "raw commands can change camera state destructively; pass --dangerous \
             or set YI_CAM_ALLOW_RAW=1"
        );
    }

    let params: Map<String, Value> = match params {
        Some(text) => serde_json::from_str::<Value>(&text)
            .context("parse --params as JSON")?
            .as_object()
            .cloned()
            .context("--params must be a JSON object")?,
        None => Map::new(),
    };

    let response = camera.raw_request(msg_id, params).await?;
    println!("{}", serde_json::to_string_pretty(&response)?);
    Ok(())
}

async fn watch(camera: &mut Camera, seconds: u64) -> AnyResult<()> {
    let result = tokio::time::timeout(Duration::from_secs(seconds.max(1)), async {
        loop {
            let notification = camera.next_notification().await?;
            println!("{}", serde_json::to_string(&notification)?);
        }
        #[allow(unreachable_code)]
        Ok::<(), anyhow::Error>(())
    })
    .await;

    match result {
        Ok(value) => value,
        Err(_) => Ok(()),
    }
}

async fn resolve_media(camera: &mut Camera, input: &str) -> AnyResult<(String, Option<String>)> {
    if input.starts_with('/') {
        return Ok((input.to_string(), None));
    }
    if let Some(rest) = input.strip_prefix("DCIM/") {
        return Ok((format!("{}{rest}", media::CAMERA_DCIM), None));
    }

    let matches = camera.list_all_media(5000).await?;
    if let Some(entry) = matches
        .into_iter()
        .find(|entry| entry.name.eq_ignore_ascii_case(input) || entry.path.ends_with(input))
    {
        return Ok((entry.path, entry.date));
    }

    bail!("no media file matching `{input}`; run `yi-cam files` to list names")
}

fn normalize_dir(dir: &str) -> String {
    if dir.starts_with('/') {
        dir.to_string()
    } else if let Some(rest) = dir.strip_prefix("DCIM/") {
        format!("{}{rest}", media::CAMERA_DCIM)
    } else {
        format!("{}{dir}", media::CAMERA_DCIM)
    }
}

fn http_client() -> AnyResult<reqwest::Client> {
    Ok(reqwest::Client::builder()
        .user_agent(concat!("yi-cam/", env!("CARGO_PKG_VERSION")))
        .timeout(Duration::from_secs(300))
        .build()?)
}

fn display_value(value: &Value) -> String {
    match value {
        Value::String(text) => text.clone(),
        other => other.to_string(),
    }
}

fn human_size(bytes: u64) -> String {
    const UNITS: [&str; 5] = ["B", "KB", "MB", "GB", "TB"];
    let mut value = bytes as f64;
    let mut unit = 0usize;
    while value >= 1024.0 && unit < UNITS.len() - 1 {
        value /= 1024.0;
        unit += 1;
    }
    if unit == 0 {
        format!("{bytes} B")
    } else {
        format!("{value:.1} {}", UNITS[unit])
    }
}

// Keep the raw command IDs easy to discover in `--help` context.
#[allow(dead_code)]
fn documented_command_ids() -> [(u32, &'static str); 6] {
    [
        (msg::CAPTURE, "capture"),
        (msg::START_RECORD, "start record"),
        (msg::STOP_RECORD, "stop record"),
        (msg::LIST_FILES, "list files"),
        (msg::DELETE_FILE, "delete file"),
        (msg::HEARTBEAT, "heartbeat"),
    ]
}
