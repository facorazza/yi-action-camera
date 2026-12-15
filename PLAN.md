# YI Action Camera — Reverse-Engineering & Simplified Android Client

Status: gallery management, sharing, camera Wi-Fi/clock settings implemented; full
hardware matrix still pending
Target APK: `YI-Action-Camera_3.9.4.apk` (app package `com.xiaomi.xy.sportscamera`)
Primary hardware family: Ambarella-based YI cameras (Z13 / Z16 / Z18 / J11)
Out of scope for the first release: cloud login, community/editing features, firmware
flashing, format/factory-reset, raw commands in the Android UI, and the J22-specific
`RPToolUtil` file protocol.

---

## 1. Goal

Build a small, auditable Android app that can talk to a YI action camera on the local
camera Wi-Fi network and perform the useful subset of what the abandoned Android app did:

1. open a control session over TCP/7878;
2. read device settings and status, including battery percentage;
3. take a photo, start/stop recording, switch between photo and video modes;
4. list media, download originals, fetch thumbnails;
5. select media in bulk, share it through Android's share sheet, and delete originals
   together with their thumbnails/sidecars after confirmation;
6. show the RTSP preview URL and hand it to an external player;
7. update the camera's Wi-Fi SSID/password and sync the camera clock from the phone.

The app is split into a host-testable Rust core (`core/`) and a thin Kotlin shell
(`app/`), mirroring the `oxide-launcher` layout. A small host CLI (`cli/`) uses the same
core for hardware smoke tests and debugging.

## 2. Safety & legal boundary

- The APK is treated as untrusted input. It is decompiled in a disposable container and
  never executed on the host.
- Do not run any extracted native code. Do not run firmware from the APK or from a camera
  on a machine you care about.
- Use a dedicated camera, a dedicated Wi-Fi adapter/network, and an isolated VM where
  possible. The camera network has no isolation from other clients by design.
- Firmware upload/flash commands are documented in `docs/protocol.md` but are **not**
  exposed by default. A future `firmware` feature must require an explicit flag, a
  checksum, and a manual confirmation. A bad flash can brick the device.
- Only operate on hardware you own. Capturing photos/video of people without consent may
  be illegal where you live.

## 3. What the APK actually does

### 3.1 Runtime architecture

```
+------------------------------ Android app ------------------------------+
|  CameraActivity / QZCameraActivity                                      |
|      |                                                                  |
|  CameraMainController  <--- settings cache, mode state, capture state   |
|      |                                                                  |
|  C4948g (camera API facade)                                             |
|      |                                                                  |
|  C4904b (TCP control transport)          C4710b / C4711c (media)       |
|      |            \                            |                        |
+------|-------------|----------------------------|------------------------+
       |             |                            |
   TCP 7878      TCP 8787                    HTTP 80                RTSP 554
   JSON control  thumbnails / firmware       /DCIM/...              /live
```

- Control is **plaintext JSON over TCP 7878**, one connection per session.
- Thumbnails for older models are raw bytes read from **TCP 8787** after a 1025 request.
- Newer models use **HTTP** thumbnails (`?type=thumb`) and HTTP originals.
- Live preview is **RTSP** at `rtsp://192.168.42.1/live`.
- Camera IP is fixed at `192.168.42.1` (camera acts as Wi-Fi AP/DHCP server).

### 3.2 Control framing

There is no length prefix and no delimiter. Requests are JSON objects written back to
back; responses are JSON objects concatenated in the stream. The app reads a 32 KiB chunk
and uses a brace-matching regex to extract each `{...}` object, then requires the object
to contain `msg_id`. A robust client should:

1. accumulate bytes;
2. scan for balanced `{}` while respecting JSON strings and escapes;
3. parse each complete object;
4. dispatch by `msg_id`.

Notifications are normal objects with `msg_id: 7`, `type`, and `param`. They can arrive
between any request and its response and must not be mistaken for the response.

### 3.3 Session lifecycle

Observed app flow:

1. connect TCP 7878;
2. send `{"msg_id":257,"token":0,"param":0,"heartbeat":1}`;
3. response `param` is the session token (integer); `rval < 0` or `param < 0` is failure;
4. every later request carries `token: <token>`;
5. send heartbeat `{"msg_id":16777244,"token":<token>}` every ~5 s;
6. on `rval == -4`, the app tears down/reconnects the session;
7. close with `{"msg_id":258,"token":<token>}`;
8. `{"msg_id":1793,"token":<token>,"rval":0}` is a re-auth/keepalive variant observed in
   the transport.

The app serialises requests: it sends one request and waits for the matching `msg_id`
before sending the next. Our client does the same, which makes correlation trivial and
matches camera behaviour.

### 3.4 Settings model

`msg_id 3` returns:

```json
{"msg_id":3,"rval":0,"param":[{"model":"Z18"},{"serial_number":"..."},{"capture_mode":"precise quality"}]}
```

`msg_id 9` with `param: "<setting>"` returns `options: [...]`.
`msg_id 2` with `type` + `param` writes a setting. Some writes return `related`, a list of
settings changed as a side effect; the app re-reads all settings when needed.

Useful settings seen in the app: `model`, `serial_number`, `sw_version`, `battery`,
`sd_card_status`, `preview_status`, `system_mode`, `capture_mode`, `rec_mode`,
`wifi_ssid`, `wifi_password`, `wifi_update`, `camera_clock`, `video_resolution`,
`video_standard`, `timelapse_video`,
`timelapse_video_duration`, `slow_motion_rate`, `record_photo_time`, `loop_rec_duration`,
`burst_capture_number`, `precise_cont_time`, `precise_selftime`, `warp_enable`.

Mode strings (they are sent verbatim, not as enum ordinals):

| Mode | String |
| --- | --- |
| system: record | `record` |
| system: capture | `capture` |
| capture: normal | `precise quality` |
| capture: timer | `precise self quality` |
| capture: burst | `burst quality` |
| capture: timelapse | `precise quality cont.` |
| record: normal | `record` |
| record: timelapse | `record_timelapse` |
| record: photo | `record_photo` |
| record: loop | `record_loop` |
| record: slow motion | `record_slow_motion` |

### 3.5 Capture / record semantics

The app's shutter button maps to two different paths:

- **Capture mode:** `msg_id 16777220`, `param: "<capture mode>;<option>"`.
  `16777238` cancels a running self-timer; `770` triggers one timelapse frame.
- **Record mode:** `msg_id 513` starts recording; `msg_id 514` stops recording.
  `259` (`param: "none_force"`) is preview start/keepalive, not record start.
  `16777227` is a separate stop path used for PIV.
- Mode changes use `msg_id 2` (`type: "system_mode"`), `msg_id 2` (`type: "rec_mode"`),
  and `msg_id 16777228` (`param: "<capture mode>;<option>"`).
- Completion is asynchronous. The camera emits notifications such as
  `start_photo_capture`, `photo_taken`, `start_video_record`, `video_record_complete`,
  `precise_cont_complete`, and `burst_complete`.

### 3.6 Media model

Directory listing:

- `msg_id 4`, `param: "D:"` returns `listing`, an array of single-key objects.
  Key = directory name (matches `[0-9]{3}MEDIA`), value = `<count>|<date>`.
- `msg_id 1282`, `param: "/tmp/fuse_d/DCIM/<dir>"`, `from`, `to` returns file entries.
  The app pages in blocks of 500. Key = filename, value is one of:
  - `<size>|<date>`
  - `<size>bytes|<date>`
  - `<size>byte|<date>`

Paths on the camera are under `/tmp/fuse_d/DCIM/`; the same path maps to
`http://192.168.42.1/DCIM/...`.

HTTP forms:

- original: `http://192.168.42.1/DCIM/<file>`
- photo thumbnail: `http://192.168.42.1/DCIM/<file>?type=thumb`
- photo screen preview: `http://192.168.42.1/DCIM/<file>?type=screen`
- video thumbnail: replace the video extension with `.THM`
- newer models append `&time=<url-encoded list date>&sn=<serial_number>`

Thumbnail-by-socket fallback (older models):

1. `msg_id 1026`, `param: <path>` returns media metadata including `size` (thumb size);
2. `msg_id 1025`, `type: "thumb"|"idr"`, `param: <path>`;
3. read exactly `size` bytes from the persistent TCP 8787 data socket.

The MVP uses HTTP for thumbnails and keeps the socket path as a documented fallback.

### 3.7 Preview and other ports

- RTSP: `rtsp://192.168.42.1/live` (`CameraMediaPlayer`).
- TCP 8787: thumbnails, raw media, firmware upload.
- TCP 6669 and HTTP 8097 are used by other/embedded components; not needed.
- The J22 model uses a separate file-data pool (`RPToolUtil`, default `192.168.100.1`)
  instead of the classic HTTP file server. This is explicitly out of scope.

### 3.8 Destructive and configuration writes

- **Delete:** `msg_id 1281`, `param: <path>`. The app deletes the original first, then
  same-stem sidecars (`.THM`, `.thm`, `_thm.mp4`, `_thm.MP4`, `_THM.MP4`) and ignores
  missing ones. The Android UI requires confirmation and only exposes this for user
  media; there is no format, factory reset or raw command.
- **Battery:** `msg_id 13`. The firmware replies `type: "battery"` on battery power and
  `type: "adapter"` on USB; both carry `param` 0-100, so both are accepted. `param -1`
  means the level is unknown; the client probes once more and ignores it. An `adapter`
  reply also sets `CameraInfo.charging`, which the Live header renders as a bolt and a
  green tint so a plugged-in camera is distinguishable from one on battery.
- **Wi-Fi:** newer firmware accepts `msg_id 2`, `type: "wifi_update"`,
  `param: "wifi_ssid:<ssid>,wifi_password:<password>,reboot:1"`. Older firmware needs
  separate `wifi_ssid`/`wifi_password` writes followed by `msg_id 16777224`. Both paths
  drop the AP; the UI warns and sends the user back to the connect screen.
- **Clock:** `msg_id 2`, `type: "camera_clock"`, `param: "yyyy-MM-dd HH:mm:ss"`. Synced
  automatically after connect (and manually from Settings) so filenames get correct
  timestamps.
- **Wi-Fi detection:** the shell listens for `TRANSPORT_WIFI` networks with
  `ConnectivityManager` and never reads the SSID, so it needs only the normal
  `ACCESS_NETWORK_STATE` permission — no location or nearby-devices permission. To tell
  the camera's AP from any other Wi-Fi it compares the saved camera IPv4 address with
  the link addresses and prefix lengths of the connected Wi-Fi networks; the connect
  screen says which case applies, and auto-connect only fires when the camera is on the
  current subnet (a hostname falls back to the normal connect attempt). It opens the
  system Wi-Fi picker rather than changing networks itself, then retries the last
  camera once Wi-Fi is up. Auto-connect is off the moment the user disconnects, and only
  a previously saved camera is retried, so a first launch on a home network never probes
  `192.168.42.1`.

## 4. Simplified Android design

### 4.1 Shape

Cargo workspace plus an Android shell, following the `oxide-launcher` split:

```
core/        Rust crate `yi_cam_core` (cdylib + rlib)
  lib.rs        public exports + generated JNI scaffolding include
  error.rs      error type
  protocol.rs   msg ids, constants, mode strings
  transport.rs  TCP connection, JSON framing, session, request/response
  camera.rs     high-level camera operations
  media.rs      listing parsing, URL building, HTTP download
  ffi.rs        blocking facade exported to Kotlin
bindgen/     Rust binary that generates the Kotlin bindings (UniFFI JNI)
cli/         Rust binary `yi-cam` for hardware smoke tests
app/         Android shell in Kotlin
  MainActivity.kt  UI, lifecycle, coroutines
  CoreHolder.kt    process-wide CameraClient
```

The Kotlin shell calls the generated `uniffi.yi_cam_core.CameraClient` over JNI.
All blocking calls run on `Dispatchers.IO`; the UI never waits on the socket.
The Rust side owns a small Tokio runtime, the 257 session, and the serialized
request/response loop.

### 4.2 Error model

- `Io` / `Http` / `Json` for transport failures.
- `Timeout(msg_id)` for no matching response.
- `Command { msg_id, rval, body }` for a camera-level failure.
- `NoToken` for a malformed 257 response.
- The UniFFI facade flattens these to `CameraException.Camera(reason)`; the
  field is `reason` because a generated `message` would collide with
  `Throwable.message`.
- Anything dangerous is refused unless explicitly enabled, and is never exposed
  in the Android UI.

### 4.3 Android surface

One activity with bottom navigation, no cloud, no analytics:

```
Connect (host:port)
  Wi-Fi state     not on Wi-Fi / camera on this subnet / camera not on this subnet,
                  with a shortcut to system Wi-Fi settings
  Auto-connect    optional; retries the last camera only on its subnet
  Connect         manual connect, remembered address and port

Live
  Header          connection state, SD free, battery %, manual refresh
  Preview         inline RTSP player fills the width above a pinned capture card,
                  auto-started; letterboxed at the stream's aspect ratio;
                  external player fallback
  Mode switch     Photo / Video; msg_id 2 system_mode
  Shutter         photo capture or record start/stop

Gallery
  Grid            newest first, first 60 entries, thumbnails + fallback icons
  Selection       long-press to select, tap toggles, Select all / Done
  Share           download selection to cache, FileProvider + Android chooser
  Delete          confirmation, originals plus .THM / _thm.mp4 sidecars
  Detail          screen preview, download to MediaStore, open, share, delete

Settings
  Connection      host, port, reconnect, disconnect
  Camera Wi-Fi    SSID and password; combined wifi_update or separate writes +
                  16777224 restart; warns that the AP will drop
  Camera clock    automatic sync on connect and a manual Sync now action
  Camera info     model, firmware, serial, battery, SD space
  About           version and local-only/privacy note
```

`androidx.core.content.FileProvider` exposes only `cache/share/` for the duration of a
user-initiated share; downloaded originals still go to MediaStore/public storage.

### 4.4 CLI surface (host smoke tests)

```
yi-cam [--host 192.168.42.1] [--port 7878] [--timeout 10] <command>

  info                         model, serial, firmware, battery, SD, mode
  settings list|get <name>|set <name> <value>
  status <type>                app_status / sd_card_status / ...
  sd                           SD total/free
  mode <record|capture>        switch system mode
  photo [--capture-mode ...] [--option ...]
  record start|stop
  files [--dir DIR] [--limit N] [--json]
  download <path|name> [--out DIR]
  thumb <path|name> [--kind thumb|screen] [--out FILE]
  delete <path> --yes
  preview [--open]
  raw <msg_id> [--params JSON] --dangerous
  watch [--seconds N]
```

### 4.5 Milestones

- **M0 — Analysis** (done): decompile, map transport, commands, media, preview.
- **M1 — Protocol core** (done): framing, 257 session, request correlation, errors,
  unit tests and a loopback mock camera.
- **M2 — Read-only** (done): settings, status, SD, file listing; CLI + app.
- **M3 — Control** (done): photo, record start/stop, mode switching; app buttons.
- **M4 — Media** (done): HTTP originals and thumbnails; CLI + app.
- **M5 — Android shell** (done): bottom-navigation shell with Live, Gallery and Settings
  screens; UniFFI bindings; APK build/install.
- **M5b — Media management** (done): battery probe, bulk selection, sharing through
  `FileProvider`, confirmed delete with sidecars, Wi-Fi credential editing and automatic
  clock sync. Screenshots and README added.
- **M6 — Hardware validation** (next): exercise the matrix on Z13/Z16/Z18/J11; confirm
  battery/clock/Wi-Fi behaviour on each firmware.
- **M7 — Optional/dangerous** (deferred): firmware upload behind an explicit gate;
  never in the Android UI.

## 5. Security findings

Recorded so the client can avoid inheriting them and so users understand the network they
join.

1. **No transport security.** Control is plaintext JSON over TCP; media is plaintext HTTP;
   preview is plaintext RTSP. Anyone on the camera AP can read or modify traffic.
2. **Token is not authentication.** The 257 token is a session handle, not a credential.
   There is no password challenge in the observed protocol. Any client that reaches
   7878/80 can control the camera and read the SD card.
3. **Unauthenticated HTTP file access.** `/DCIM/...` is served without credentials by
   default on classic models.
4. **Unauthenticated firmware path.** Firmware upload (`1286` + 8787) and activation
   (`16777219`) are reachable over the same unauthenticated channel. Treat a camera on an
   untrusted network as remotely flashable/brickable.
5. **No integrity or replay protection.** JSON commands can be replayed; `time`/`sn` query
   parameters used by newer models are cache-busting identifiers, not signatures.
6. **Resource exhaustion is easy.** Requests can interrupt recording, delete files, format
   the SD card, or trigger repeated session churn. The Android UI only exposes deletion of
   user media, behind confirmation; format/factory-reset/raw stay in the CLI gates.
7. **Stale third-party stack.** The APK bundles old FFmpeg/Live555/iJK/ExoPlayer/GMS
   components with known CVEs. Decompiling does not make them safe; do not run the app.
8. **Privacy.** Photos/videos and Wi-Fi credentials are readable on the camera network and
   may be exposed by the app's cloud/community features. The Rust client does not phone
   home and does not implement cloud login.
9. **Decompilation data.** JADX output may contain embedded URLs, keys, or identifiers.
   Keep analysis artifacts out of git.

## 6. Testing strategy

- **Unit tests** for brace-matching (nested objects/arrays, braces inside strings,
  concatenated objects, partial frames).
- **Unit tests** for listing parsing (`bytes|`, `byte|`, plain), directory filtering, URL
  construction, mode mapping.
- **Mock camera** (tokio listener) that speaks concatenated JSON, verifies the token, emits
  an unsolicited notification before a response, and can return `rval != 0`.
- **Android shell check**: `./gradlew :app:lintDebug :app:testDebugUnitTest
  :app:assembleDebug` compiles the Kotlin/JNI boundary; the debug APK carries arm64 and
  x86_64.
- **Replay fixtures** captured from a real camera, with tokens and serial numbers redacted.
- **Hardware smoke test** (documented in `ACTIONS.md`): info → settings → photo → record
  10 s → list → download → thumb → preview.
- No automated tests may write settings, delete files, format, or flash by default, and no
  test may contact real hardware.

## 7. Open questions

- Does every classic model use `513` for record start, or do some accept `259`
  with `none_force` as well? (Confirmed on the Z26L test unit: `513` starts,
  `259` only starts preview.)
- Which models require `time`/`sn` on HTTP URLs, and what happens without them?
- Does `1025` always deliver on 8787, or do some models multiplex it on 7878?
- Exact meaning of `260`, `769`, `16777242`, `16777243`; mapped by call site but not yet
  hardware-verified. `16777224` is confirmed as the Wi-Fi restart path on firmware
  without a combined `wifi_update` setting.
- J22 (`RPToolUtil`) protocol is a separate project.
- Behaviour when two clients hold sessions simultaneously is untested.
