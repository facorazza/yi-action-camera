# YI Action Camera

A small, local-only Android client for YI action cameras from the Ambarella
Z13/Z16/Z18/J11 family. It replaces the useful parts of the abandoned official
app over the camera's own Wi-Fi: live control, a media gallery, and settings.

No cloud, no account, no analytics, no crash reporting. The only traffic is to
the camera on its access point.

| Connect | Live |
| --- | --- |
| ![Connect screen](docs/screenshots/connect.png) | ![Live screen](docs/screenshots/live.png) |
| **Gallery** | **Multi-select** |
| ![Gallery screen](docs/screenshots/gallery.png) | ![Gallery selection](docs/screenshots/gallery-selection.png) |
| **Settings** | **Camera info** |
| ![Settings screen](docs/screenshots/settings.png) | ![Camera info](docs/screenshots/settings-info.png) |

## Features

**Live**

- Connect to the camera at `192.168.42.1:7878`; the address and port are
  remembered.
- The connect screen checks whether the saved camera address is actually on the
  current Wi-Fi subnet (not merely that Wi-Fi is on), opens the system Wi-Fi
  picker, and only auto-reconnects to the last camera on a matching network.
  The toggle can be turned off.
- Inline RTSP live view starts as soon as the app connects, fills the screen
  width above the pinned photo/video controls, and pauses while another tab is
  open. If the codec cannot be played in-process, the RTSP URL
  (`rtsp://<host>/live`) opens in an external player.
- Battery percentage and free SD space in the header, refreshed on demand; the
  battery chip grows a bolt while the camera reports USB power.
- Switch between **Photo** and **Video** modes.
- Shutter with a recording timer; the gallery refreshes when the file lands.

**Gallery**

- Thumbnail grid of the newest 60 photos and clips.
- Tap a tile for a larger preview; download to `DCIM` / `Movies` or open it.
- Long-press to start a selection; tap more tiles, **Select all**, or **Done**.
- Share the selection through Android's share sheet.
- Delete after an explicit confirmation: the original plus its `.THM` /
  `_thm.mp4` sidecars, one item at a time. There is no automatic deletion.

**Settings**

- Reconnect or disconnect without restarting the app.
- Read and change the camera Wi-Fi SSID/password. The password is never stored.
- Automatic camera-clock sync on connect, plus a manual **Sync now**.
- Model, firmware, serial number, battery, storage, and app version.

## How it works

The repository is split so that every protocol decision is testable on a host:

```
core/       Rust crate yi_cam_core: framing, session, settings, capture,
            media, and a blocking UniFFI facade
bindgen/    Generates the Kotlin bindings (UniFFI JNI backend)
cli/        Host CLI (yi-cam) for smoke tests and debugging
app/        Thin Kotlin Android shell: UI, lifecycle, permissions, IO
docs/       protocol.md: command map, framing, media, firmware notes
```

The Kotlin layer never opens its own connection; it calls the Rust facade on
`Dispatchers.IO` through `CoreHolder`. Generated bindings and native libraries
are build outputs and are not committed.

## Build

Requirements: Rust 1.85+, JDK 17+, Android SDK 35, an NDK, and `cargo-ndk`.

```sh
# Host core and test suite
cargo test --workspace --locked

# Command-line client against a camera on its Wi-Fi
cargo run -p yi-cam -- info
cargo run -p yi-cam -- files --json
cargo run -p yi-cam -- photo --wait
cargo run -p yi-cam -- record start
cargo run -p yi-cam -- record stop

# Android debug APK (arm64-v8a + x86_64)
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.0.12077973"
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Release builds are arm64-only (`opt-level = "z"`, LTO, stripped, minified).
The Gradle build invokes `cargo ndk` and `bindgen` itself, so run it from the
repository root.

## Usage

1. Power on the camera and enable its Wi-Fi access point.
2. Join the camera network from the phone (usually `YI_...`).
3. Open **YI Action Camera**, keep `192.168.42.1:7878`, and tap **Connect**.
4. Use the bottom bar to move between **Live**, **Gallery**, and **Settings**.

The camera serializes control requests over TCP 7878, so only one app should
hold the session at a time. Closing the app ends the session.

## Safety and privacy

- Cleartext HTTP/RTSP is intentional: the camera protocol has no TLS and no
  authentication beyond a session handle.
- Wi-Fi credential changes restart the camera's access point and drop the
  session; the app warns before writing and never echoes or persists the
  password.
- Deleting media is only reachable from the Gallery's confirmation dialog and
  removes the original plus its derived sidecars.
- Format, factory reset, firmware upload, and raw commands are deliberately not
  exposed in the Android UI.
- Session tokens, serial numbers, and Wi-Fi passwords are never logged or
  persisted. `settings` output is for your own camera, not telemetry.
- Wi-Fi detection reads only the network transport type. The app never reads
  the SSID and does not request location or nearby-devices permission.
- The APK in the repository root is the untrusted original used for
  reverse-engineering; it is never built or executed by this project.

## Development

`./ci.sh` runs formatting, clippy with `-D warnings`, the Rust test suite, and
the Android lint/unit-test/debug build when `ANDROID_HOME` is set. Protocol
tests use the loopback mock camera in `core/tests/mock_camera.rs`; no test
contacts real hardware.

See [PLAN.md](PLAN.md) for the design and milestones, [docs/protocol.md](docs/protocol.md)
for the command map, and [AGENTS.md](AGENTS.md) for repository rules.

## License

MIT; see [LICENSE](LICENSE).
