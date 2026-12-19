# AGENTS.md

How to build, test and change this repository. `PLAN.md` is the design source of
truth; `docs/protocol.md` is the protocol reference; this file is the short
operational version.

## Layout

```
core/        Rust crate `yi_cam_core` — protocol core, host-testable
  protocol.rs  command IDs, mode strings, constants
  transport.rs TCP 7878 framing, session token, request correlation
  camera.rs    settings, status, capture/record, file operations
  media.rs     listing parsing + HTTP URL construction and download
  ffi.rs       blocking UniFFI facade exported to Kotlin
  build.rs     generates the JNI scaffolding included by lib.rs
bindgen/     Rust binary that generates the Kotlin bindings (UniFFI JNI backend)
cli/         host CLI `yi-cam` (hardware smoke tests and debugging)
app/         Android shell in Kotlin (bottom-nav Live/Gallery/Settings, no cloud)
docs/        protocol.md and screenshots/ for the README
README.md    user-facing overview, screenshots and build/run instructions
```

The shell is deliberately thin: UI, lifecycle, permissions and
`Dispatchers.IO` live in `app/`; every protocol decision lives in `core/`.

## Commands

`./ci.sh` is the one entry point; run it before you finish a change.

- `./ci.sh` — docs link check, `cargo fmt --check`, clippy `-D warnings`,
  `cargo test`, release build, `cargo audit`, then Android
  lint/unit-test/debug+release build and the generated-binding diff when
  `ANDROID_HOME` is set.
- `cargo test --workspace --locked` — host test suite (unit + mock camera).
- `cargo clippy --workspace --all-targets --locked -- -D warnings` — lint only.
- `cargo fmt --all` / `cargo fmt --all -- --check` — format / verify.
- `cargo run -p yi-cam -- info` — read model, firmware, battery, SD and mode
  from a camera at `192.168.42.1`.
- `cargo run -p yi-cam -- files` — list media; add `--json` for scripts.
- `cargo run -p yi-cam -- record start` / `record stop`, `photo`, `download`,
  `thumb`, `preview`, `watch`.
- `cargo run -p bindgen -- bindings src:yi_cam_core app/build/generated/uniffi`
  — regenerate the Kotlin bindings (never commit the output).
- `./gradlew :app:assembleDebug` — debug APK (arm64 + x86_64).
- `./gradlew :app:assembleRelease` — release APK (arm64), minified.
- `./gradlew :app:lintDebug :app:testDebugUnitTest` — Android checks only.
- `./gradlew :app:installDebug` — build and install on the current adb device.
- `git tag v<versionName>` and push — `release.yml` builds, signs with
  repository secrets and publishes the APK (`docs/release.md`).
- `adb install -r app/build/outputs/apk/debug/app-debug.apk` — install a built
  debug APK.

The Android build needs a JDK 17+, Android SDK 35, an NDK, and `cargo-ndk`.
Set `ANDROID_HOME` and `ANDROID_NDK_HOME` (or `local.properties`) before running
Gradle. Versions are pinned in `rust-toolchain.toml`, `gradle/libs.versions.toml`
and the Gradle wrapper; bump them in their own commits. The Gradle build invokes
`cargo ndk` and `bindgen` itself, so run it from the repo root.

The `.devcontainer/` image carries Rust and the analysis tools (JADX, apktool,
JDK). Mount the host Android SDK/NDK into it, or run the Gradle build on a host
that has them; the APK is never built from the untrusted APK itself.

## Rules

- Keep `core/` free of Android dependencies. If something needs a `Context`, it
  belongs in `app/`, not in `core/`.
- Never commit generated bindings (`app/build/generated/uniffi`) or native
  libraries; regenerate them with `bindgen` and `cargo ndk`.
- Only one control session at a time. The camera serializes requests on TCP
  7878; the Kotlin shell goes through `CoreHolder` rather than opening its own
  connection.
- Every behaviour change lands with a test in the same change. Protocol tests
  use the loopback mock camera in `core/tests/mock_camera.rs`; no test may
  contact real hardware.
- Tests must be deterministic: no wall-clock sleeps, no dependency on the
  host's network, no ordering assumptions in the mock.
- Format, factory reset, firmware upload and raw commands stay out of the
  Android UI. Deleting user media is allowed only through the Gallery's explicit
  confirmation flow, one original at a time with its derived sidecars; there is
  no automatic or background deletion. `yi-cam delete` requires `--yes`;
  `yi-cam raw` requires `--dangerous` or `YI_CAM_ALLOW_RAW=1`.
- Wi-Fi credential changes are destructive to the session: require the warning
  dialog, never echo or persist the password, then return to the connect screen
  because the camera restarts its AP.
- Clock sync is a normal setting write (`camera_clock`); it runs automatically
  after connect and from the Settings action.
- Never log or persist session tokens, serial numbers or Wi-Fi passwords.
  `settings` output is for the user's own camera, not telemetry.
- Cleartext HTTP/RTSP is intentional because the camera protocol has no TLS and
  no authentication beyond a session handle. Do not add cloud endpoints,
  analytics, crash reporting or any other outbound traffic.
- Treat the APK in the repo root as untrusted input. Decompile it in the
  disposable container, never execute extracted native code.
- Keep the APK small. Release builds are `opt-level = "z"`, LTO, stripped, and
  arm64-only; do not add a dependency without a concrete need.
- The workspace is edition 2024 with MSRV 1.85. The only `unsafe` is UniFFI's
  generated scaffolding, scoped to one module.
- Update `PLAN.md` and `docs/protocol.md` when a new command or setting is
  confirmed on hardware.
