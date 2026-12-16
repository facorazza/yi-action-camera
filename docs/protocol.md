# YI Action Camera Protocol Reference

Derived from `YI-Action-Camera_3.9.4.apk` with JADX 1.5.7 (`--deobf`).
This is a working reference, not a vendor specification. Field names and IDs are observed
from the app; semantics marked *(inferred)* are mapped from call sites but not yet
confirmed on hardware.

## 1. Network

| Service | Endpoint | Notes |
| --- | --- | --- |
| Control | `tcp://192.168.42.1:7878` | UTF-8 JSON objects, concatenated |
| Data | `tcp://192.168.42.1:8787` | thumbnails, raw media, firmware upload |
| Files | `http://192.168.42.1/DCIM/...` | originals and thumbnails |
| Preview | `rtsp://192.168.42.1/live` | RTSP |
| Other | `tcp/6669`, `http/8097` | unrelated/embedded components |

The camera is the Wi-Fi AP. Prefixes seen: `Z13_`, `SportsCamera_`, `YDXJ_`; BSSID
prefixes `04:E6:76`, `58:70:C6`.

## 2. Framing

No length prefix, no newline delimiter. JSON objects are concatenated:

```
{"msg_id":7,"type":"setting_changed","param":"x","value":"y"}{"msg_id":2,"rval":0}
```

A frame is a balanced `{ ... }` region. Braces inside JSON strings do not count. Partial
frames must be buffered until the matching close brace arrives.

Request shape:

```json
{"msg_id":<u32>,"token":<i64>, ...fields}
```

`msg_id 257` uses `token: 0`. Everything else uses the token returned by 257.

## 3. Session

```json
-> {"msg_id":257,"token":0,"param":0,"heartbeat":1}
<- {"msg_id":257,"rval":0,"param":<token>}
```

- `rval < 0` or `param < 0` = failure.
- The response can carry a top-level `model` (e.g. `Z18`). Classic firmware may
  omit `model` from both the session response and `GET_ALL_SETTINGS`; the
  official app defaults the model to `Z13` (the original camera family, which
  also covers hardware variants such as `26L`).
- The app re-auths on reconnect with 257; it also sends 1793 as a keepalive.
- Heartbeat: `{"msg_id":16777244,"token":<token>}` every ~5000 ms.
- Close: `{"msg_id":258,"token":<token>}`.
- `rval == -4` is treated as "session invalid" and forces teardown.

The app stores one outstanding request (`mCurrentMessage`) and only matches a response
when `msg_id` equals it. Notifications (`msg_id 7`) are dispatched separately.

## 4. Command map

Classic Ambarella family (Z13/Z16/Z18/J11).

| ID | Name | Request fields | Response / notes |
| --- | --- | --- | --- |
| 1 | `GET_STATUS` | `type` | response `type`, `param`; used with `app_status`, `sd_card_status` |
| 2 | `SET_SETTING` | `type`, `param` | response `type`, `param`, `related`; `rval -21` on some reads → re-read all |
| 3 | `GET_ALL_SETTINGS` | — | `param: [{key:value}, ...]` |
| 4 | `LIST_DIRECTORIES` | `param: "D:"` | `listing: [{ "<NNN>MEDIA": "<count> | <date>" }]` |
| 5 | `GET_SD_INFO` | `type: "total" | "free"` | `param` |
| 9 | `GET_OPTIONS` | `param: <setting>` | `options: [...]` |
| 13 | `GET_DEVICE_INFO` | — | `type: "battery"` on battery power, `type: "adapter"` on USB; both carry `param` = 0-100. `param -1` means the level is unknown and is ignored |
| 15 | `GET_UPGRADE_PROGRESS` *(inferred)* | — | `param` progress |
| 257 | `START_SESSION` | `token:0`, `param:0`, `heartbeat:1` | `param` = token |
| 258 | `END_SESSION` | — | `rval:0` |
| 259 | `START_PREVIEW` | `param: "none_force"` | preview/stream start, not record start |
| 260 | `UNKNOWN_260` | — | used by VideoPhotoSettingActivity |
| 261 | `REPORT_CLIENT_IP` | `type: "TCP"`, `param: <local ip>` | no-op/ack |
| 513 | `START_RECORD` | — | starts normal video recording |
| 514 | `STOP_RECORD` | — | stops normal video recording |
| 515 | `GET_RECORD_TIME` | — | `param` = elapsed seconds; polled while recording |
| 769 | `PREVIEW_EVENT` *(inferred)* | — | response handled as preview state |
| 770 | `TIMELAPSE_TRIGGER` | — | capture one timelapse frame |
| 1025 | `GET_THUMBNAIL` | `type: "thumb" | "idr"`,`param: <path>` | raw bytes on the 8787 data socket |
| 1026 | `GET_MEDIA_INFO` | `param: <path>` | `duration`, `resolution`, `size` |
| 1281 | `DELETE_FILE` | `param: <path>` | `rval:0`; delete the original, then derive and delete its `.THM` / `_thm.mp4` sidecars |
| 1282 | `LIST_FILES` | `param: <dir>`, `from`, `to` | `listing` |
| 1283 | `SET_UPGRADE_PATH` | `param: <path>` | triggers re-list |
| 1286 | `UPLOAD_FILE` | `md5sum`, `param`, `size`, `offset` | bytes then go over 8787 |
| 1793 | `REAUTH` | `token`, `rval:0` | keepalive variant |
| 16777219 | `START_FIRMWARE_UPGRADE` | `param: <path>` | **dangerous** |
| 16777220 | `CAPTURE` | `param: "<capture mode>;<option>"` | photo/record trigger |
| 16777224 | `RESTART_WIFI` | — | restarts the access point after separate `wifi_ssid` / `wifi_password` writes; the control connection drops |
| 16777227 | `STOP_RECORD_PIV` *(inferred)* | — | alternate stop path |
| 16777228 | `SET_CAPTURE_MODE` | `param: "<capture mode>;<option>"` | `rval -23` = mode switch rejected |
| 16777229 | `ENTER_UPGRADE_MODE` | — | **dangerous** |
| 16777230 | `EXIT_UPGRADE_MODE` | — | **dangerous** |
| 16777238 | `STOP_SELF_TIMER` | — | cancel timer countdown |
| 16777241 | `GET_TIMELAPSE_REC_TIME` | — | `param` = elapsed seconds |
| 16777242 | `FACTORY_RESET` | — | **dangerous** |
| 16777243 | `FORMAT_SD` | — | **dangerous** |
| 16777244 | `HEARTBEAT` | — | every ~5 s |

### 4.1 Delete, Wi-Fi and clock writes

**Delete.** `msg_id 1281` with the full camera path:

```json
{"msg_id":1281,"token":<t>,"param":"/tmp/fuse_d/DCIM/100MEDIA/YDXJ0353.MP4"}
```

The library keeps derived metadata beside the original. After deleting the original,
also delete the same-stem candidates (case variants matter on the camera filesystem):

```
<stem>.THM
<stem>.thm
<stem>_thm.mp4
<stem>_thm.MP4
<stem>_THM.MP4
```

Missing sidecars are expected; their errors are ignored.

**Wi-Fi update.** Firmware that reports a `wifi_update` setting takes both credentials in
one `msg_id 2` request. The camera reboots the access point, so the control session and
this phone's Wi-Fi connection drop:

```json
{"msg_id":2,"token":<t>,"type":"wifi_update",
 "param":"wifi_ssid:NEW_SSID,wifi_password:NEW_PASSWORD,reboot:1"}
```

Older firmware has no `wifi_update` setting. Write `wifi_ssid` and `wifi_password` as
separate `msg_id 2` settings, then send `msg_id 16777224` with no parameters. The client
chooses the path from the settings snapshot and never persists the password locally.

**Clock.** The camera clock is the setting `camera_clock`, written with `msg_id 2`:

```json
{"msg_id":2,"token":<t>,"type":"camera_clock","param":"2026-12-05 14:30:00"}
```

The app formats the phone's local time as `yyyy-MM-dd HH:mm:ss` and syncs automatically
after connecting and whenever the user taps **Sync now**.

## 5. Notifications

`msg_id: 7` with `type` and `param`. Types observed:

| Type | `param` | Meaning |
| --- | --- | --- |
| `start_photo_capture` | `<capture mode>;<option>` | capture started |
| `photo_taken` | — | photo written |
| `self_capture_stop` | — | timer cancelled/finished |
| `precise_cont_complete` | — | timelapse/burst sequence complete |
| `burst_complete` | — | burst complete |
| `start_video_record` | — | recording started |
| `video_record_complete` | JSON on Z16/Z18/J11/J22 | recording finished |
| `sd_card_status` | `insert` / `remove` | card state |
| `switch_to_cap_mode` | — | camera switched to capture |
| `switch_to_rec_mode` | — | camera switched to record |
| `setting_changed` | `<setting>` + `value` + `related` | setting changed externally/on device |
| `enter_album` / `exit_album` | — | album state |
| `battery` | percentage | battery changed |
| `rec_time` | seconds | recording time update |
| `start_usb_storage` | — | USB mass-storage mode |
| `start_fwupdate` | — | firmware update started |
| `wifi_will_shutdown` | — | AP about to go down |
| `put_file_complete` / `put_file_fail` / `timed_out` / `no_space` | — | upload status |
| `firmware_unzip_success` | — | firmware unpacked |

## 6. Settings and modes

`GET_ALL_SETTINGS` payload example (some classic firmware omits `model`; see the
session fallback above):

```json
{"msg_id":3,"rval":0,"param":[
  {"model":"Z18"},
  {"serial_number":"..."},
  {"sw_version":"..."},
  {"battery":"87"},
  {"sd_card_status":"insert"},
  {"system_mode":"capture"},
  {"capture_mode":"precise quality"},
  {"wifi_ssid":"YDXJ_..."}
]}
```

Strings sent to the camera:

| Concept | Value |
| --- | --- |
| system mode `record` | `record` |
| system mode `capture` | `capture` |
| photo normal | `precise quality` |
| photo timer | `precise self quality` |
| photo burst | `burst quality` |
| photo timelapse | `precise quality cont.` |
| video normal | `record` |
| video timelapse | `record_timelapse` |
| video photo | `record_photo` |
| video loop | `record_loop` |
| video slow motion | `record_slow_motion` |
| preview status on | `on` |

Set a setting:

```json
{"msg_id":2,"token":<t>,"type":"system_mode","param":"record"}
{"msg_id":2,"token":<t>,"type":"rec_mode","param":"record_timelapse"}
{"msg_id":16777228,"token":<t>,"param":"precise quality;off"}
```

## 7. Media listing

Directory pass. The media browser (and this client) uses `1282` with the
`-D -S` suffix for the DCIM root; `4` with `D:` is the SD-card UI's variant:

```json
-> {"msg_id":1282,"token":<t>,"param":"/tmp/fuse_d/DCIM/ -D -S","from":0,"to":1000}
<- {"msg_id":1282,"rval":0,"listing":[{"100MEDIA/":"0 bytes|2020-08-01 12:00:00"}]}
```

The value is **not** a reliable file count: firmware commonly reports
`0 bytes` here even when the directory has files, so the client pages the
directory until it returns a short/empty page.

File pass, 500 entries per page:

```json
-> {"msg_id":1282,"token":<t>,"param":"/tmp/fuse_d/DCIM/100MEDIA/ -D -S","from":0,"to":499}
<- {"msg_id":1282,"rval":0,"listing":[
     {"YDXJ0001.jpg":"3456789|2020-08-01 12:00:00"},
     {"YDXJ0002.MP4":"123456789bytes|2020-08-01 12:01:00"}
   ]}
```

Value grammar:

```
<size>|<date>
<size>bytes|<date>
<size>byte|<date>
```

Date format: `yyyy-MM-dd HH:mm:ss`.

Known file conventions:

- photos: `.jpg` / `.JPG`
- videos: `.mp4` / `.MP4`, sometimes `.sec` / `.SEC`
- video thumbnails: `.THM`, `_thm.mp4`, `QUICK_*`
- multi-photo sequences share a 4-character prefix (`<NNN>MEDIA` naming)

## 8. HTTP media

```
original:  http://192.168.42.1/DCIM/100MEDIA/YDXJ0001.jpg
photo thumb:  ...?type=thumb
photo screen: ...?type=screen
video thumb:  http://192.168.42.1/DCIM/100MEDIA/YDXJ0001.THM
newer:        ...?time=<url-encoded date>&sn=<serial_number>
```

The app chooses `time`/`sn` on Z18/J11/J22 (`m18745f`) and uses
`URLEncoder.encode(listDate)`, i.e. spaces become `+`.

No authentication headers are used.

## 9. Socket thumbnail fallback

```json
-> {"msg_id":1026,"token":<t>,"param":"/tmp/fuse_d/DCIM/100MEDIA/YDXJ0001.jpg"}
<- {"msg_id":1026,"rval":0,"duration":0,"resolution":"...","size":<thumb bytes>}

-> {"msg_id":1025,"token":<t>,"type":"thumb","param":"<same path>"}
<- {"msg_id":1025,"rval":0}
   then read exactly <thumb bytes> from the TCP 8787 data socket
```

For videos the app sends `type: "idr"` and decodes the first H.264 IDR frame to a JPEG.
The Rust MVP only uses HTTP thumbnails.

## 10. Firmware upgrade (documented, not implemented)

1. `16777229` enter upgrade mode;
2. `1283` set destination path;
3. `1286` announce file (`md5sum`, `param`, `size`, `offset: 0`);
4. write the firmware bytes over TCP 8787;
5. `16777219` with the uploaded path to activate;
6. `16777230` exit upgrade mode.

This path is unauthenticated and can brick the camera. Do not implement it without an
explicit opt-in and integrity checks.

## 11. J22 note

J22 does not use the classic HTTP file server. It uses `RPToolUtil` /
`rp file data pool` against a different address (`192.168.100.1` by default) and has a
Kotlin file-control implementation (`QZCameraFileControlUtil`). Treat J22 media as a
separate protocol. Control commands on 7878 still appear to be shared.
