# ACTIONS

Ordered, checkable work plan. Each phase ends with an acceptance check.
Do not skip the safety gate in Phase 0.

Legend: `[ ]` todo, `[~]` in progress, `[x]` done.

---

## Phase 0 — Isolated analysis environment

- [x] Extract APK and inspect manifest, resources, native libs.
- [x] Decompile with JADX 1.5.7 `--deobf` into a temporary directory.
- [x] Map control transport (TCP 7878), data port (8787), HTTP media, RTSP.
- [x] Map command IDs, session flow, notifications, listing format.
- [ ] Confirm the dev container builds with Podman.
- [ ] Confirm `jadx` and `apktool` are available inside the container.
- [x] Keep `*.apk` and `target/` out of git.

Acceptance: `podman build` succeeds; `podman run ... jadx --version` prints 1.5.7.

## Phase 1 — Repo and docs

- [x] Write `PLAN.md` (architecture, scope, security, milestones).
- [x] Write `ACTIONS.md` (this file).
- [x] Write `AGENTS.md` (layout, commands, rules).
- [x] Write `docs/protocol.md` (command map, framing, media, firmware).
- [ ] Add `README.md` with quick-start and hardware warning.
- [ ] Add license (choose with the owner; default: MIT or Apache-2.0).

Acceptance: a new contributor can understand scope and protocol from the docs alone.

## Phase 2 — Dev container

- [x] Add `.devcontainer/Containerfile` (Rust + JADX + apktool + Java).
- [x] Add `.devcontainer/devcontainer.json` (Podman-compatible, rust-analyzer).
- [x] Add `.containerignore` / `.gitignore`.
- [ ] Verify `cargo test` runs inside the container.
- [ ] Document mounting the host Android SDK/NDK into the container.

Acceptance: `devcontainer up` (or manual `podman build`/`podman run`) works on a clean
machine; no host-installed Java/Android tools required.

## Phase 3 — Protocol core (M1)

- [x] Scaffold the Cargo workspace with edition 2024 and MSRV 1.85.
- [x] Implement incremental JSON framing:
  - [x] handles concatenated objects;
  - [x] handles nested objects/arrays;
  - [x] ignores braces inside strings and escaped quotes;
  - [x] buffers partial frames.
- [x] Implement `start_session` (257) and token validation.
- [x] Implement serialized `request(msg_id, fields)` with matching by `msg_id`.
- [x] Skip/log `msg_id 7` notifications while waiting.
- [x] Map `rval != 0` to a typed command error.
- [x] Implement `end_session` (258) and heartbeat (16777244).
- [x] Unit tests for all framing edge cases.
- [x] Mock-camera integration test (notification before response, error response).

Acceptance: `cargo test` passes; mock camera test proves correlation and token handling.

## Phase 4 — Read-only operations (M2)

- [x] `GET_ALL_SETTINGS` (3) → `BTreeMap<String, String>`.
- [x] `GET_STATUS` (1) for `app_status` / `sd_card_status`.
- [x] `GET_SD_INFO` (5) for total/free.
- [x] `GET_OPTIONS` (9).
- [x] `LIST_DIRECTORIES` (4) → directories matching `[0-9]{3}MEDIA`.
- [x] `LIST_FILES` (1282) with paging in blocks of 500.
- [x] Parse `<size>|<date>`, `<size>bytes|<date>`, `<size>byte|<date>`.
- [x] CLI: `info`, `settings list|get`, `status`, `sd`, `files`.

Acceptance: on hardware, `info` and `files` match the Android app's values.

## Phase 5 — Control operations (M3)

- [x] Mode switch: `msg_id 2`, `type: system_mode`.
- [x] Record mode switch: `msg_id 2`, `type: rec_mode`.
- [x] Capture mode switch: `msg_id 16777228`, `param: "<mode>;<option>"`.
- [x] Photo: `msg_id 16777220`, `param: "<mode>;<option>"`.
- [x] Record start: `msg_id 513` (no parameters).
- [x] Record stop: `msg_id 514`.
- [x] Self-timer cancel: `16777238`; timelapse trigger: `770`.
- [x] Wait helper for completion notifications (`photo_taken`,
      `video_record_complete`) with a timeout.
- [x] CLI: `mode`, `photo`, `record start|stop`.

Acceptance: photo and 10-second recording appear on the SD card; no stuck state after
Ctrl-C (session is closed best-effort).

## Phase 6 — Media (M4)

- [x] Build HTTP original URL from camera path.
- [x] Download originals with streaming.
- [x] Photo thumb (`?type=thumb`) and screen (`?type=screen`).
- [x] Video thumb (`.THM`).
- [x] Add `time`/`sn` parameters when required.
- [x] Resolve bare filenames by listing media first.
- [x] CLI: `download`, `thumb`.
- [ ] Optional fallback: `1026` + `1025` + TCP 8787 raw read.
- [ ] Optional: video IDR → JPEG via an external decoder (document only for MVP).

Acceptance: downloaded file hashes match the camera's file; thumbnails open.

## Phase 7 — Preview and polish (M5)

- [x] Print `rtsp://<host>/live`.
- [x] Optional `--open` handoff to `mpv`/`ffplay` (no bundled player).
- [x] `watch` command for raw notifications.
- [ ] Keepalive for long sessions.
- [ ] Retry policy: only idempotent reads; never blindly retry delete/format/photo.
- [ ] Redact `serial_number`, `wifi_password`, and tokens in logs.
- [x] Add `--json` output for scripts.
- [x] Add `raw` escape hatch behind `--dangerous` + env gate.

Acceptance: `preview` prints a working URL; `watch` shows live notifications.

## Phase 8 — Android shell (M5)

- [x] Workspace layout: `core/`, `bindgen/`, `cli/`, `app/`.
- [x] UniFFI JNI facade: `CameraClient` with info/settings/capture/record/media.
- [x] Regenerate bindings without committing them.
- [x] Gradle build invokes `cargo ndk` and `bindgen` before `preBuild`.
- [x] Single-activity Kotlin UI with bottom navigation: Live, Gallery, Settings.
- [x] Manifest: `INTERNET`, cleartext camera traffic, no backup.
- [x] Debug APK builds with arm64-v8a + x86_64.
- [x] Battery probe (`msg_id 13`), ignoring the adapter frame and invalid values.
- [x] Photo/video mode switch and recording timer.
- [x] Gallery grid, detail preview, and MediaStore download.
- [x] Long-press multi-select, Select all, and share through `FileProvider`.
- [x] Confirmed delete of originals plus `.THM` / `_thm.mp4` sidecars.
- [x] Camera Wi-Fi SSID/password update (`wifi_update` or separate writes +
      `16777224` restart) behind a warning dialog.
- [x] Automatic camera-clock sync on connect, plus a manual action.
- [x] Wi-Fi state on the connect screen, system Wi-Fi shortcut, and optional
      auto-connect to the last camera when Wi-Fi appears.
- [x] README and device screenshots in `docs/screenshots/`.
- [ ] Add Android instrumentation/unit coverage for the shell.

Acceptance: `./gradlew :app:assembleDebug` succeeds; APK installs and connects to a
camera; gallery, Wi-Fi and clock behaviour is verified on hardware.

## Phase 9 — Optional dangerous features (M7, do not enable by default)

- [ ] `firmware upload --file ... --md5 ... --confirm` (1286 + 8787).
- [ ] `firmware activate` (16777219).
- [ ] `factory-reset` / `format-sd` behind explicit confirmation.
- [ ] Refuse if model is unknown or firmware checksum is absent.
- [ ] Document brick risk in the command help and README.

Acceptance: commands are impossible to invoke accidentally; no tests call them, and none
are reachable from the Android UI.

## Phase 10 — Hardware validation matrix

- [ ] Z13: info, settings, photo, record, files, download, thumb, preview.
- [ ] Z16: same.
- [ ] Z18: same, including `time`/`sn` HTTP parameters.
- [ ] J11: same; confirm HTTP-only thumbnails.
- [ ] J22: control only; media documented as unsupported.
- [ ] Battery probe and clock sync on each model/firmware.
- [ ] Gallery share/delete, including sidecar handling, on each model/firmware.
- [ ] Wi-Fi update: confirm which firmware uses `wifi_update` versus separate
      writes + `16777224`.
- [ ] Record the model/firmware and any deviations in `docs/protocol.md`.

Acceptance: matrix is filled in; deviations are documented.

---

## Immediate next actions

1. `podman build -t yi-cam-dev .devcontainer`
2. `cargo test --workspace --locked`
3. `./gradlew :app:assembleDebug` with `ANDROID_HOME`/`ANDROID_NDK_HOME` set.
4. On hardware: `yi-cam info`, then `yi-cam files`, then a photo and a 10 s recording.
5. On hardware: gallery share/delete, battery, and clock sync; run the Wi-Fi update
   last because it restarts the access point.
