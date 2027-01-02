# K2001N protocol reference

[Overview](../README.md) · [Architecture](architecture.md) · [Build and test](build.md)

This reference describes the stock Bluetooth, CarPlay and MCU interfaces on K2001N head units with the Allwinner T3. It is based on analysis of the stock `bt-service`, `zlink`, `launcher`, `kernel-service` and `radio-service` APKs. Firmware variants may differ.

---

## 1. GOC Bluetooth

### 1.1 Transport map

The three Unix sockets in `/dev/socket` are **audio/control pipes for the GOC audio bridge**, not the Bluetooth command channel. `bt-service` opens them as a client:

| Socket / device | Namespace | Format | Direction / purpose |
|---|---|---|---|
| `/dev/socket/goc_control` | `LocalSocket` RESERVED | ASCII lines, `\n`-terminated | GOC audio daemon -> `PlayerService`: audio sink commands |
| `/dev/socket/goc_data` | `LocalSocket` RESERVED | Raw PCM | GOC -> `PlayerService`: A2DP audio samples |
| `/dev/socket/goc_sco` | `LocalSocket` RESERVED | Raw PCM | Bidirectional HFP/SCO voice (8 kHz mono 16-bit) |
| `goc_serial` (`/dev/goc_serial` default) | UART | `AT#...\r\n` | GOC Bluetooth module control channel (AT# protocol) |
| `/dev/ttyS0` | UART, 115200 | `AT+...\r\n` | Legacy/alternate adapter in the APK (not selected by factory) |

`bt-service` (`com.bt.bc03`) is the process that owns the Bluetooth module and exposes an AIDL interface. `BtFeatureFactory` selects:
- `bt_module = 0` (default) -> `AtPoundBC03Feature`: **AT# over UART**, default `/dev/goc_serial`, 57600 baud, overridable by `UartConfig.ini` keys `key_bt_uart` and `key_bt_uart_bitrate`.
- `bt_module = 1` -> `QualcommBC03Feature`: standard Android Bluetooth APIs/profiles.
- The `AtPlusBC03Feature` (AT+ over `/dev/ttyS0`) exists in the APK but is **not instantiated** by `BtFeatureFactory`.

Implication for Vuelta: **do not expect to send BT AT commands to `goc_control`**. `PlayerService` only reads from `goc_control` and never writes to it in the decompiled code. Control Bluetooth by binding `com.bt.bc03.BTService`, by broadcasting the `com.nwd.*` / `com.bt.*` intents below, or by opening `/dev/goc_serial` directly **only if you stop/replace `bt-service`** (two readers on the UART will conflict).

### 1.2 `goc_control` audio-bridge commands

Read as a byte stream; bytes accumulate until `LF` (10), then the trimmed line is dispatched on the main thread.

| Command line | Action |
|---|---|
| `open<rate8hex><ch8hex><bits8hex>` | Configure and open `AudioTrack`. Next 8 hex chars each: sample rate, channels, bits. Example: `open0000AC440000000200000010` = 44100 Hz / 2 ch / 16 bit. Defaults: 44100 / 2 / 16. |
| `stop` | Stop A2DP track, close streaming state |
| `mute`, `unmute` | Set stereo volume 0.0 / 1.0 |
| `vol half`, `vol normal` | Set stereo volume 0.5 / 1.0 |
| `vol <n>` | `n` = 0..10, maps to volume `n / 10.0` |
| `ring start`, `ring stop` | Play/stop ringtone loop (paths tried: `/data/ringtones/ring.ogg`, `/system/ring.mp3`, `/mtc/ring.mp3`, or custom internal `ring.mp3`) |
| `SCO ON` | After 800 ms, open SCO AudioTrack + `AudioRecord` (8000 Hz, mono, 16-bit) and pump voice both ways on `goc_sco` |
| `SCO OFF` | Stop SCO AudioRecord |

- `goc_data`: raw PCM stream matching the `open` parameters, written to `AudioTrack` stream type 3 (music) after a ~500 ms start grace.
- `goc_sco`: 8 kHz mono 16-bit PCM, `AudioTrack` stream type 0 (voice call). Microphone PCM is written back to the same socket.
- If `/system/app/GocSdk.apk` (or `GocSdk`) exists, `bt-service` does not start its own `PlayerService` audio bridge; the GOC SDK owns these sockets.

### 1.3 AT# (GOC) framing

- Request: `AT#<cmd>[<param>]\r\n`
- Response/indication: `<2-byte opcode>[<param>]\r\n` (no `AT#` echo)
- Parser: opcode = first 2 bytes (3 for SPP prefix `SP`); parameter = bytes from offset 2 to length-4 (CRLF stripped). On sub-platform 4, a leading `CRLF` may precede the frame and is stripped before parsing.
- Multi-field text indications use raw byte `0xFF` as separator (the Java parser decodes UTF-8, where `0xFF` becomes U+FFFD, and splits on that). Examples: music info, A2DP progress, phonebook entries.

#### Connection state, identity, and paired list

| Request | Response / indication | Meaning |
|---|---|---|
| `AT#CY` | `MG<n>` | Query HFP status. `n` firmware -> app state: 1=READY(0), 2=CONNECTING(1), 3=CONNECTED(2), 4=CALL_OUT(4), 5=CALL_IN(3), 6=CALL_ACTIVE(5). |
| `AT#MV` | `MU<n>` | Query A2DP status. `n` 1..4 -> app state 0=READY, 1=CONNECTING, 2=CONNECTED, 3=STREAMING. |
| `AT#MO` | `ML<n>` | Query AVRCP status. `n` 1..3 -> app state 0=READY, 1=CONNECTING, 2=CONNECTED. |
| `AT#MX0` | `MX0<12-hex-addr><name>` | Query currently connected device. Parser treats first param char `0` as "connected device", strips 12-char address, remainder is name. |
| `AT#MX` | `MX<idx><12-hex-addr><name>` (repeated) | Query paired-device list. Parser reads 1-digit index, then 12-char address, then name. Index `0` is used for the connected device entry; paired records use index >= 1. |
| `AT#MF` | `MF<a><b>` (also accepted as `MH<a><b>`) | Query auto-feature status. First digit `a` = auto-connect, second digit `b` = auto-answer; `1` = on. |
| `AT#MY` | `MW<version>` | Software version string. |
| `AT#DF` | `IZ<addr>` | Local module Bluetooth address. |
| `AT#MM` | `MM<name>` | Local module Bluetooth name. |
| `AT#MN` | `MN<pin>` | Local pairing PIN. |
| `AT#MW` | (stubbed in app) | Power-state query is effectively no-op in `AtPoundBC03Feature`; it immediately reports power on and the parser's power-status path is unreachable due to empty opcode constant. Do not rely on it; query `AT#CY`/`AT#MV`/`AT#MX0` instead. |

Profile/lifecycle indications (unsolicited or response):
- `MA` = A2DP established (state CONNECTED); `MB` = A2DP streaming (state STREAMING); `MY` = A2DP released (state READY).
- `IB` = HFP established; `IA` = HFP released (state READY); `IV` = connecting (HFP state CONNECTING).
- `AD<addr>` = connected-device address indication (logged only by the stock app).
- `IS` = module init success; `MP` = pop-mute request; `US` = module update success; `EC<level>` = call-effect level; `PA<0|1>` = phonebook ready/not ready; `PC` = phonebook download finished; `PB` / `PD` = contact/call-log record; `SPC`/`SPS`/`SPD` = SPP connected/disconnected/data; `HB`/`HA`/`HS` = HID connected/disconnected/status; `YT`/`YL` = SMS handle/content; `SG<addr><rssi>` = device signal; `DL<ddd><m>` = echo parameters.

#### Connect / disconnect / reconnect / pairing

| Request | Meaning |
|---|---|
| `AT#MI` | Connect HFP to last-used device (empty address) |
| `AT#MI<12-hex-addr>` | Connect HFP/devices to a specific address |
| `AT#SC<index>` | Connect HFP device from paired list by 1-digit index |
| `AT#CD` | Disconnect HFP |
| `AT#DC` | Connect A2DP (last/auto; optional `AT#DC<12-hex-addr>` exists in util but the stock feature uses the bare form) |
| `AT#DA` | Disconnect A2DP |
| `AT#MG` / `AT#MH` | Enable / disable firmware auto-connect-to-device |
| `AT#MP<delay>` / `AT#MQ` | Enable (with delay seconds) / disable auto-accept calls |
| `AT#P1` / `AT#P0` | Bluetooth power on / off |
| `AT#CZ` | Reset module (also clears pair records when used via stock reset path) |
| `AT#CV[index]` | Delete all pair records (no index) or one record by index |
| `AT#SD` / `AT#ST` | Start / stop inquiry (device search) |
| `AT#DB<12-hex-addr><pin>` | Pair device with address + PIN (used for OBD-style pairing) |
| `AT#MN<pin>` / `AT#MM<name>` | Set PIN / local Bluetooth name |
| `AT#DS<0|1>` | Disable / enable "search car system" mode |
| `AT#RC<width4><height4>` | Report car-kit display resolution (each value 4 digits, zero-padded if <1000) |

Discover/pair indications:
- `II` = discovery/pairing started.
- `IJ<result>` = discovery/pairing finished: result `1` -> pair success; anything else -> cancelled.
- `IX<12-hex-addr><name>` = device found; `IY` = inquiry finished.
- `SG<12-hex-addr><rssi>` = signal for a found device.

Discoverability caveat: in the AT# adapter, `setDiscoverable()` is a no-op that returns true; there is **no explicit "enter pairing mode" command** in the AT# command table. Stock code uses inquiry (`AT#SD`), PIN/name configuration, and `AT#DB...` for direct pairing. Phones discover the head unit when it is in pairable mode configured by the module/`AT#DS`/`AT#SD`. Auto-reconnect: enable `AT#MG` (firmware reconnect) or send `AT#MI` + `AT#DC` on startup/wake.

#### A2DP / AVRCP media controls and metadata

| Request | Meaning |
|---|---|
| `AT#MA` | Play |
| `AT#MJ` | Pause |
| `AT#MD` | Next track |
| `AT#ME` | Previous track |
| `AT#MC` | Stop |
| `AT#MS` | Force play (used when unmuting / resuming BT music) |
| `AT#VA` / `AT#VB` | Mute / unmute BT music output path in module (stock A2DP mute/unmute control) |
| `AT#MK` | Request current ID3 metadata |

Metadata and progress indications:
- `MI<title>\xFF<artist>` — **title first, artist second**; no album field is provided by this firmware/adapter. Stock callback `onGetA2dpMusicInfo(title, artist)` stores these and broadcasts them as `extra_avrcp_id3_title` / `extra_avrcp_id3_artist`.
- `MQ<total>\xFF<current>\xFF<status>` — playback progress; `total` and `current` are milliseconds (stock divides by 1000 before notifying). `status` is parsed but discarded by the stock util.
- Status indications: `MU<1..4>`, `MA`, `MB`, `MY`, `ML<1..3>` as above.

Controls accepted by the stock `playControl(int)` interfaces (AIDL / `com.nwd.ACTION_A2DP_CONTROL_COMMAND`):
- `BTConstant.MusicCommand`: 0 PLAY, 1 PAUSE, 2 NEXT, 3 PREVIOUS, 4 FORCE_PLAY.
- The underlying `AtPoundProtocalUtil.requestPlayControl` uses `PlayCommand`: 0 STOP(`MC`), 1 PLAY(`MA`), 2 PAUSE(`MJ`), 3 NEXT(`MD`), 4 PREVIOUS(`ME`), 5 FORCE_PLAY(`MS`).

#### Call state and telephony commands

Indications:
- `ID<number>` — incoming call; sets HFP state CALL_INCOMING (3) and reports caller number.
- `IQ<name>` — incoming caller name.
- `IC` — outgoing call (state CALL_OUTGOING=4).
- `IR<number>` — outgoing/online caller number.
- `IG<number>` — call online/active (state CALL_ACTIVE=5); number may be reported after a short delay.
- `IF` — end call.
- `IA` — HFP release; `IB` — HFP established.
- `IK<number>` — waiting/new incoming call; `IL` hold active + accept waiting; `IN` cancel hold/waiting; `IM` third-party/3-way call; `IT` release active + accept waiting.
- `MC` — voice audio routed at car (AG); `MD` — voice audio routed at phone.
- `DT<digits>` — remote DTMF; `DL<ddd><m>` — echo delay/mic parameters.

Commands:
| Request | Meaning |
|---|---|
| `AT#CE` | Answer / accept call |
| `AT#CG` | Hang up / cancel / reject call (stock routes reject and hangup here; `CF` exists as a constant but is unused) |
| `AT#CW<number>` | Dial number |
| `AT#CH` | Redial last number |
| `AT#CX<digits>` | Send DTMF digits |
| `AT#CI` | Start voice dial / Siri |
| `AT#CO` | Change sound channel |
| `AT#CM<0|1>` | Speaker mute/unmute (stock `setMute(true)` sends `CM0`, `setMute(false)` sends `CM1`) |
| `AT#CR` | Release active call and accept waiting call |
| `AT#CS` | Hold active call and accept waiting call |
| `AT#CQ` | Reject waiting call |
| `AT#CT` | Add held call / enter third communication |
| `AT#CK` / `AT#CL` | Module volume up / down |
| `AT#EC` | Query call effect; `AtPound` setter emits `AT#CY<level>` (0..2) — likely an APK bug; verify before using |
| `AT#UP<path>` | Module firmware update request |

### 1.4 AT+ (legacy/alternate adapter; not factory-selected)

Framing:
- Request: `AT+<CMD>[=<param>]\r\n` (name/PIN values are quoted: `AT+NAME="<name>"`, `AT+PIN="<pin>"`).
- Response/indication: `\r\n<CMD>[=<param>]\r\n` (leading and trailing CRLF stripped by parser). List end marker is param `E`. Quotation marks are stripped from params.

| Task | Request | Response / indication |
|---|---|---|
| Combined status | `AT+ST` | `ST=<power>,<pair>,<a2dp>,<avrcp>[,<hfp>,<profile>,<sco>,<mute>]` |
| Individual states | `AT+PWR`, `AT+A2DP`, `AT+AVRCP`, `AT+HFP`, `AT+SCO`, `AT+MUTE` | `PWR=<n>`, `A2DP=<n>`, `AVRCP=<n>`, `HFP=<status>[,<profile>]`, `SCO=<n>`, `MUTE=<n>` |
| Identity/version | `AT+APP`, `AT+NAME`, `AT+PIN`, `AT+MODULE` | `APP=<ver>`, `NAME=<name>`, `PIN=<pin>`, `MODULE=<ver>` |
| Paired list | `AT+LSP` | `LSP=<index>,<addrA>,<addrB>,<addrC>,<name>` lines; end `LSP=E` (address chunks zero-padded to 2/2/6 hex chars = 12-char address) |
| Connected list | `AT+LSC` | `LSC=<profile>,<name>` lines; end `LSC=E` |
| Search | `AT+INQ=1` / `AT+INQ=0` | `INQ=...` results, end `INQ=E` |
| Pairable/discoverable | `AT+PAIR=<timeout_seconds>` | `PAIR=<status>` (stock passes 65535 = `TYPE_FACTORY_INFO`) |
| Connections | `AT+LH+` (last HFP), `AT+LH+P<idx>`, `AT+LH+I<idx>`, `AT+LH-`; `AT+LA+` (last A2DP), `AT+LA+P<idx>`, `AT+LA+I<idx>`, `AT+LA-` | status indications as above |
| Power/reset | `AT+ON`, `AT+OFF`, `AT+DFLT` | — |
| Media | `AT+STP` stop, `AT+P/P` play/pause (both PLAY and PAUSE map to this), `AT+FWD` next, `AT+BWD` previous | — |
| Calls | `AT+CA` answer, `AT+CH` hangup, `AT+CR` reject, `AT+D<number>` dial, `AT+DL` redial, `AT+DV` voice dial, `AT+DTMF<digits>`, `AT+MUTE=<0|1>`, `AT+2AG`/`AT+2HF`/`AT+TRN` sound transfer | `RING`, `CLID<number>`, `CLNM<name>`, `CLWT<number>`, `CALL=<1|0>` (1 online, else end), `HLOST` (HFP release), `ALOST` (A2DP lost), `SWAP`, `ADDH`, `RHRW`, `RAWH`, `CWIL`, `CWIM`, `CLOH`, `CLWD`, `CLOD` |
| Volume | `AT+VS=<0..15>`, `AT+VS` (query), `AT+VSA`, `AT+VSH` | `VS=<a2dpVol>,<hfpVol>`, `VSA=<n>`, `VSH=<n>` |
| Call effect | `AT+EC=<0..2>` / `AT+EC` | `EC=<level>` |

### 1.5 Higher-level Bluetooth Android interfaces (recommended for Vuelta)

Service:
- Component `com.bt.bc03/com.bt.bc03.BTService`, action `com.bt.ACTION_START_SERVICE`.
- Binder interface descriptor `com.bt.BTFeature` (`com.bt.bc03.BTManager` implements it).
- Useful AIDL calls: `isConnectDevice()`, `connectDevice_BC(BTDevice)` (null = last device; pair index; or address), `disConnectDevice_BC()`, `getConnectDevice()`, `getPairDeviceRecord_BC()` (async result via broadcast), `setAutoFeature_BC(2, true/false)` auto-connect, `playControl(int)`, `dial_BC(String)`, `answerCall()`, `cancelCall()`, `setDiscoverable(boolean)`, `setLocalDeviceName(String)`, `setPinCode(String)`, `getCallState()` (0 end, 1 incoming, 2 outgoing, 3 online), `startBlueTooth_BC()` / `stopBlueTooth_BC()`, `queryA2dpId3Info()`.

Control broadcasts understood by `BTManager`:
- `com.nwd.ACTION_A2DP_CONTROL_COMMAND` — int extra `extra_command` (0 PLAY, 1 PAUSE, 2 NEXT, 3 PREVIOUS, 4 FORCE_PLAY; switches source to 0 first).
- `com.nwd.ACTION_BT_VOICE_DIAL`.
- `com.nwd.ACTION_QUERY_A2DP_ID3` — re-broadcast current ID3.
- `com.nwd.ACTION_DICONNECT_BT_COMMAND` — disconnect HFP.
- `com.nwd.bluetooth.hfp.operation` — int extra `extra_hfp_operation`: 1 dial (`extra_hfp_callnum`), 2 accept, 3 cancel.
- `com.bt.ACTION_SET_BT_DEVICE` — extras `extra_bt_name`, `extra_bt_pincode`.
- `com.nwd.ACTION_BT_POWER_RESET`.
- `com.nwd.ACTION_BT_ECHO_SOUND`.
- `com.bt.ACTION_A2DP_MUTE`, `com.bt.ACTION_A2DP_UNMUTE`, `com.bt.ACTION_A2DP_ONLYMUTE`.

Broadcasts emitted by `bt-service` to observe state:
| Action | Extras |
|---|---|
| `com.bt.ACTION_BT_STATE_CHANGE` | `extra_bt_state` (0 closed,1 closing,2 opening,3 open) |
| `com.bt.ACTION_BT_CONNECTION_CHANGE` | `extra_bt_connection_event` (1 connect,0 disconnect), `extra_bt_device_address`, `extra_bt_device_name` |
| `com.bt.ACTION_BT_HFP_ESTABLISHED` / `com.bt.ACTION_BT_HFP_RELEASE` | — |
| `com.bt.ACTION_A2DP_ESTABLISHED` / `com.bt.ACTION_A2DP_RELEASE` | — |
| `com.bt.ACTION_AVRCP_ESTABLISHED` / `com.bt.ACTION_AVRCP_RELEASE` | — |
| `com.bt.ACTION_AVRCP_MUSIC_ID3` | `extra_avrcp_id3_title`, `extra_avrcp_id3_artist` |
| `com.bt.ACTION_BT_MUSIC_PLAY` / `com.bt.ACTION_BT_MUSIC_PAUSE` | — |
| `com.bt.ACTION_BT_CONNECTING` / `com.bt.ACTION_BT_MUSIC_CONNECTING` | — |
| `com.bt.ACTION_BT_INCOMING_CALL` | — |
| `com.bt.ACTION_BT_INCOMING_NUMBER` | `extra_phone_number`, `extra_phone_name` |
| `com.bt.ACTION_BT_INCOMING_NAME` | `extra_phone_name` |
| `com.bt.ACTION_BT_OUTGOING_CALL` | — |
| `com.bt.ACTION_BT_OUTGOING_NUMBER` | `extra_phone_number`, optional `extra_phone_name` |
| `com.bt.ACTION_BT_OUTGOING_NAME` | `extra_phone_name` |
| `com.bt.ACTION_BT_BEGIN_CALL_ONLINE` | — |
| `com.bt.ACTION_BT_END_CALL` | — |
| `com.bt.ACTION_BT_DEVICE_FOUND` | `extra_bt_device_address`, `extra_bt_device_name`, `extra_bt_device_class`, `extra_bt_device_paired` |
| `com.bt.ACTION_BT_DISCOVER_FINISH` / `com.bt.ACTION_BT_DISCOVER_START` | — |
| `com.bt.ACTION_GET_PAIR_DEVICE_RECORD` | `extra_pair_device` (`BTDevice` Parcelable) |
| `com.bt.ACTION_A2DP_VOLUME_STATE_CHANGE` | `extra_a2dp_volume_state` (0 mute,1 unmute) |
| `com.bt.ACTION_SOUND_CHANNEL_CHANGE` | `extra_sound_channel` |
| `com.nwd.ACTION_BT_VOICE_AT_CAR` / `com.nwd.ACTION_BT_VOICE_AT_PHONE` | — |
| `com.nwd.ACTION_BT_DTMF` | `bt_dtmf_str` |
| `com.nwd.ACTION_BT_ECHO_SOUND` | `bt_echo_sound`, `bt_mic` |

Settings written by `bt-service` (`Settings.System` via `SettingTableKey`): `key_bt_state` (HFP state), `key_bt_a2dp_state`, `key_call_num`, `bt_phone_name`, `nwd_bt_version`, `localaddr`, `carplay_call_status`, `key_bt_service_done`. Phone book content provider: authority `com.nwd.bt.provider` (permissions `com.nwd.bt.PHONEBOOK_READ` / `WRITE`). PIM/A2DP progress callback via AIDL `BTPIMCallback`: `onGetContact`, `onGetCallLog`, `onGetA2dpProgress(totalSec, curSec)`.

---

## 2. ZLink 5 CarPlay

### 2.1 Package, components, and launch

Package `com.zjinnova.zlink`, version 5.2.72 (manifest), Tinker-wrapped app class `MyWrapperProxyApplication`. The real Java classes are loaded from the Tinker payload/assets and are not present as readable Java in the decompiled tree; integration facts below come from `AndroidManifest.xml`, native libs (`libzjL10001.so`, `libZlinkCore.so`), and consumers in `bt-service`, `kernel-service`, and `launcher`.

| Component | Class / action | Notes |
|---|---|---|
| Main activity | `com.zjinnova.android.zlink.features.main.MainActivity` | Exported, `singleTask`, `fullSensor`; MAIN/LAUNCHER; also intent filter action `zjinnova.android.intent.action.ZLINK_MAIN` |
| CarPlay activity | `com.zjinnova.android.zlink.features.launcher.CarPlayActivity` | Exported, `singleTask`, initially `enabled="false"` (enabled dynamically by app); MAIN/LAUNCHER |
| Other launcher activities | `AutoActivity`, `MirrorActivity`, `DlnaActivity`, `SettingsActivity`, `UnavailableActivity` (plus aliases) | Exported/disabled states in manifest |
| Daemon service | `com.zjinnova.android.zlink.features.service.DaemonService` | Exported, action `zjinnova.android.intent.action.ZLINK_SERVICE`, permission `zjinnova.android.permission.ZLINK_SERVICE`, `stopWithTask="true"`, foreground service types mediaProjection/location/phoneCall/mediaPlayback |
| Daemon starter receiver | `com.zjinnova.android.zlink.features.service.StartupBroadcastReceiver` | Action `zjinnova.android.intent.action.START_DAEMON_SERVICE`, permission `zjinnova.android.permission.SERVICE_ADMIN`, exported |
| Media button receiver | `com.zjinnova.android.zlink.features.broadcast.MediaButtonReceiver` | `android.intent.action.MEDIA_BUTTON` |
| Phone state receiver | `com.zjinnova.android.zlink.features.broadcast.PhoneStateReceiver` | `android.intent.action.PHONE_STATE` |
| Other services | `SecondaryScreenService`, `wireless.BluetoothService`, `wireless.BluetoothHCTService` | Internal |
| Providers | `com.zjinnova.zlink.init.provider`, `com.zjinnova.zlink.fileProvider`, `com.zjinnova.zlink.TENCENT.MID.V3`, `androidx.startup` | Internal |

Stock launcher integration:
- App grid and launcher icons reference `com.zjinnova.zlink` / `com.zjinnova.android.zlink.features.main.MainActivity` (some legacy lists also mention `com.zjinnova.zlink.main.view.SplashActivity`).
- Launcher `LogicManager` launches `com.zjinnova.zlink / com.zjinnova.android.zlink.features.main.MainActivity` for the "PhoneLink" action when `phone_connect_style == 3`.
- Home widget button 44 and app open events use `com.zjinnova.zlink#com.zjinnova.android.zlink.features.main.MainActivity`.

For Vuelta: launch/foreground with an explicit intent to `com.zjinnova.zlink` / `com.zjinnova.android.zlink.features.main.MainActivity` (or action `zjinnova.android.intent.action.ZLINK_MAIN`). Because it is `singleTask`, relaunching brings the existing task to front without recreating the CarPlay session. `CarPlayActivity` is `singleTask` and exported, but `enabled=false` by default, so prefer `MainActivity` unless you have verified `CarPlayActivity` is enabled on the device.

### 2.2 Keeping ZLink warm / background behavior

Native `libzjL10001.so` contains a watchdog/launcher path that:
- Checks whether the APK process is alive: `ps -e | com.zjinnova.zlink`.
- Wakes it using shell commands (as root/system):
  - `am start-service -a "zjinnova.android.intent.action.ZLINK_SERVICE"`
  - `am broadcast -a "zjinnova.android.intent.action.START_DAEMON_SERVICE" --include-stopped-packages`
- Logs `wake_up_apk service`, `wait_apk_living`, `out=%s, not found zlink apk`.

Practical approach for Vuelta:
1. Never call `am force-stop com.zjinnova.zlink` or kill its process; that destroys the CarPlay session and requires a full restart.
2. Switch away by launching Vuelta's own activity/home; do not finish ZLink's task. Relaunch `MainActivity` (singleTask) to foreground it again instantly.
3. If Vuelta runs as a privileged/system app, optionally start `DaemonService` via action `zjinnova.android.intent.action.ZLINK_SERVICE` or send `zjinnova.android.intent.action.START_DAEMON_SERVICE`; note the manifest permissions (`zjinnova.android.permission.ZLINK_SERVICE` / `SERVICE_ADMIN`) — normal third-party apps cannot start these unless holding the permission (stock system apps can).
4. ZLink's own native watchdog will re-wake its APK service when the process disappears, but it cannot restore a live session once killed; "warm" means keep the process alive in background, not restart it on demand.
5. Optional low-memory hint: ZLink manifest uses `largeHeap="true"`, `resizeableActivity="false"`, foreground `DaemonService` (`stopWithTask="true"`), so avoid stopping its service.

### 2.3 Connection / mode / call signals

#### Broadcast consumed by `bt-service` (emitted by ZLink)

Action: **`com.zjinnova.zlink`**
Extras:
- `status`: `CONNECTED`, `DISCONNECT`, `PHONE_CALL_ON`, `PHONE_CALL_OFF`
- `phoneMode`: string prefix identifying link mode — observed values processed by stock code: starts with `carplay`, `android_mirror`, `airplay_wired`

Stock reactions (useful as behavior reference):
- `status=CONNECTED` + `phoneMode` starts with `carplay` -> `bt-service` disconnects HFP so CarPlay owns the phone call audio; marks `isDisconnectByCarplay`.
- `status=DISCONNECT` + `carplay*` -> clears `carplay_call_status=0`, broadcasts `com.nwd.ACTION_CARPLAY_CALL_OFF`, sets BT volume state 0. On later ACC-on / MCU state 1, `bt-service` reconnects last HFP after 2 s.
- `status=PHONE_CALL_ON` -> sets BT volume state 1, writes `carplay_call_status=1`, broadcasts `com.nwd.ACTION_CARPLAY_CALL_ON`.
- `status=PHONE_CALL_OFF` -> volume state 0, `carplay_call_status=0`, broadcasts `com.nwd.ACTION_CARPLAY_CALL_OFF`.
- `phoneMode` starts with `android_mirror` or `airplay_wired`: `CONNECTED` -> `com.bt.ACTION_A2DP_UNMUTE`; `DISCONNECT` -> `com.bt.ACTION_A2DP_MUTE` (unless `nwd_arm_volume_type` bit 4 is set).

#### System properties

| Property | Observed role | Values / notes |
|---|---|---|
| `zj.phonelink.type` | Read by `bt-service`, `HFPManager`, `kernel-service SourceMgr`; also read/written by `libZlinkCore.so` | Prefix match `carplay`; `none` when reset by `bt-service` on MCU ACC-on state 1. Best "active phone-link mode" signal. |
| `rw.cp.link.state` | Written by native `libzjL10001.so` via `setprop rw.cp.link.state 1` when CarPlay USB/wireless link loop starts | Only `1` write found in decompiled artifacts; no clear-to-0 write is present in these APKs. Treat as "CarPlay link up" hint and pair with the `com.zjinnova.zlink` DISCONNECT broadcast / `zj.phonelink.type` for teardown. |
| `sys.nwd.mcu.state` | Read by `libzjL10001.so` | Host-unit MCU power state; ZLink uses it during wake/init checks. |
| `sys.nwd.mfi.status` | **Not found** in any decompiled APK, resource, or native lib string table examined | Do not rely on it without live-device verification (`getprop sys.nwd.mfi.status`). Closest MFI artifacts: `rw.zlink.mfi.id`, `zj.control.MfiInfo`, `Java_com_zjinnova_android_zlink_core_utils_ZlinkCore_setMfiId`, activation/UI strings for missing MFI chip. |
| `rw.zlink.conn.bg` | Present in `libZlinkCore.so` property table | Name suggests connection/background state; no decompiled consumer defines value semantics. Verify live before using for foreground/background detection. |
| `rw.zlink.mode.default`, `rw.zlink.hu.acc`, `rw.zlink.disable.features`, `rw.zlink.bt.name`, `rw.zlink.bt.type`, `rw.zlink.channel`, `rw.zlink.hw.modelId`, `rw.zlink.act.key`, `rw.zlink.act.ret`, `ro.zj.bt.version`, `rw.out.dark`, `zj.driver.pos`, `zj.hicar.usb.connect`, `sys.zlink.chip/regcode/barcode`, `ro.board.platform`, `ro.zj.sender.platform`, `car.carplay.i2c_num` | ZLink core / vendor config properties | Read by ZLink native libs for configuration, dark mode, ACC, speaker position, activation, hardware model/platform. Not connection state indicators. |

#### Intent actions and CarPlay control

- Launch: `android.intent.action.MAIN` + LAUNCHER on `...features.main.MainActivity`, or explicit action `zjinnova.android.intent.action.ZLINK_MAIN`.
- Daemon: `zjinnova.android.intent.action.ZLINK_SERVICE` (service action), `zjinnova.android.intent.action.START_DAEMON_SERVICE` (receiver action).
- Control broadcast to ZLink (used by `kernel-service SourceMgr.sendCarplayFuncCode`):
  - action `com.zjinnova.zlink`, package `com.zjinnova.zlink`
  - extras `command = "REQ_SPEC_FUNC_CMD"`, `specFuncCode = <int>`
  - During active CarPlay call (`zj.phonelink.type` starts `carplay` and `carplay_call_status == 1`), steering/panel keys map: key `10` or `21` -> `specFuncCode 5`; key `22` -> `specFuncCode 6`.
- Reverse-camera notifications sent by `bt-service` to ZLink: `com.zjinnova.zlink.action.BACKCAR_START` / `com.zjinnova.zlink.action.BACKCAR_STOP` when MCU backcar state changes (1 = start, 0 = stop). Note: `bt-service` also broadcasts `com.zjinnova.zlink` with status/phoneMode consumed from ZLink; this action name is shared for control/state messages.

#### `zjinnova.android.intent.action.*` summary

- `zjinnova.android.intent.action.ZLINK_MAIN` — intent filter on `MainActivity`.
- `zjinnova.android.intent.action.ZLINK_SERVICE` — intent filter on `DaemonService`.
- `zjinnova.android.intent.action.START_DAEMON_SERVICE` — intent filter on `StartupBroadcastReceiver`.

---

## 3. NWD Volume, Brightness, and Hardware Keys

### 3.1 Hardware/steering key pipeline

```
MCU/CAN/panel key
  -> kernel-service UART protocol (com.nwd.kernel)
  -> SourceMgr.notifyKeyPress(keyType, keyValue, isSystem)
  -> broadcast com.nwd.action.ACTION_KEY_VALUE
       extra_key_value : byte
       extra_key_type  : byte (0=panel, 1=remote, 2=steering wheel)
```

`KernelConstant.McuKeyValue` relevant codes:
| Code | Name | Stock handling |
|---|---|---|
| 5 | NEXT | A2DP next; if source 0 and no NWD source, `MCUKeyReceiver` re-emits Android MEDIA_BUTTON KEYCODE_MEDIA_NEXT (87) |
| 6 | PREVIOUS | A2DP previous; Android MEDIA_BUTTON KEYCODE_MEDIA_PREVIOUS (88) when non-NWD/launcher source |
| 7 | PLAY | A2DP play; Android MEDIA_BUTTON KEYCODE_MEDIA_PLAY_PAUSE (85) |
| -108 (`0x94`) | MCU_KEY_PLAY | A2DP force-play; Android KEYCODE_MEDIA_PLAY (126) |
| -107 (`0x95`) | MCU_KEY_PAUSE | A2DP pause; Android KEYCODE_MEDIA_PAUSE (127) |
| -105 (`0x97`) | START_SIRI | Starts Siri/voice dial via BT module when not in backcar and HFP not in call (handled in `A2DPManager`) |
| 10 | PHONE | Source switch to BT app; during CarPlay call maps to ZLink `specFuncCode 5` |
| 21 | ACCEPT_CALL | Call accept; during CarPlay call maps to `specFuncCode 5` |
| 22 | CANCEL_CALL | Call end; during CarPlay call maps to `specFuncCode 6` |
| 14 / 15 | VOL_UP / VOL_DOWN | Volume key events; passed to launcher/volume consumers; also trigger key beep |
| 16 / 17 | SEEK_INCREASE / SEEK_DECREASE | Treated as next/previous by `A2DPManager` |
| 18 / 19 / 20 | ANDROID_BACK / MENU / HOME | `MCUKeyReceiver` injects Android keycodes 4 / 82 / 3 |
| 24-28 | ANDROID_UP/DOWN/LEFT/RIGHT/OK | `MCUKeyReceiver` injects 19 / 20 / 21 / 22 / 23 |
| 81 | BACK_LIGHT_ADJUST | Backlight adjust key |
| 92 / 93 | TURN_LEFT / TURN_RIGHT | Injects 102 / 103 |
| 110 | ALL_APP | Launcher handles home/all-apps |
| 23 | MODE | Source loop (KeyRuleConfig.xml) |
| 4/11/3/8/9/etc. | RADIO/NAVI/DVD/SETUP/MENU... | Source switching via `KeyRuleConfig.xml` |

`KeyRuleConfig.xml` (kernel-service asset) maps panel keys to app IDs: 4->Radio, 11->GPS, 3->DVD, 10->BT, 8->Settings, 9->Launcher, 23->MODE loop, 1->Tone/voice, 30->EQ, 67/68->DVD SD/USB, 69->TV, 70->AUX, 71->CAN settings, 74->Time. `ARM_VOLUME_TYPE` (`Settings.System` key `nwd_arm_volume_type`) bitmask tells whether ARM/BT/video sources are "NWD media" eligible for ARM volume mixing: bit 1 = music, bit 2 = video, bit 4 = BT A2DP.

For Vuelta: register a receiver for `com.nwd.action.ACTION_KEY_VALUE` and read `extra_key_value` (byte) / `extra_key_type` (byte). Note that stock `launcher`, `radio-service`, `bt-service`, and `MCUKeyReceiver` also listen; if Vuelta replaces the launcher/source UI, avoid double-handling by checking current source or key type, and be aware of the stock media-key bridge behavior described above. During Bluetooth calls `A2DPManager` suppresses media commands; during CarPlay calls the kernel intercepts call keys and sends them to ZLink instead.

### 3.2 Volume

Stock NWD path is **not** plain `AudioManager` UI control:

1. **On-screen / key volume control** — launcher `BaseInterface` / `FloatBarCallbackManager`:
   - Binds `com.nwd.setting.service` via action **`com.nwd.setting.service.ACTION_SETTING_SERVICE`**, interface `com.nwd.setting.service.SettingFeature` (AIDL, descriptor `com.nwd.setting.service.SettingFeature`).
   - Calls `SettingFeature.setAudioParam(type, value)`:
     - `14` = system volume (`SettingConstant.AudioType.AUDIO_PARA_SYSTEM_VOLUME`)
     - `15` = navigation/GPS volume
     - `16` = BT volume
   - Subscribes to changes via `registAudioCallback(AudioSettingCallback)`; callback `notifyAudioParam(type, value)` with 14/15/16 updates the overlay. Volume max comes from `MCUSoundSetting.getMaxVolume()` or CAN config.
   - On-screen volume up/down buttons simply broadcast `com.nwd.action.ACTION_KEY_VALUE` with key 14 / 15 and type 0, so the same key path drives volume.
   - Mute button broadcasts `com.nwd.action.ACTION_SET_MUTE` with boolean extra `extra_mute`. Mute state changes arrive as `com.nwd.action.ACTION_MUTE_STATE_CHANGE` with byte extra `extra_mute_state`.
   - If CAN-bus volume is active (`CanConfigUtil.getUseCanVolume`), volume is delegated to the CAN SDK (`CanAppRemoteManager` / `requestCanVolumeSetting`), not SettingFeature/AudioManager.

2. **ARM/MCU volume state** — `kernel-service SourceMgr`:
   - Broadcast `com.nwd.ACTION_SET_ARM_VOLUME_STATE` with int extras `extra_volume_type` and `extra_volume_state` (0/1).
   - Volume type bits (`KernelConstant`): 0 NAVI, 1 BT, 2 TTS, 3 TPMS, 4 ASR, 5 3G, 6 CAN_BT, 7 CAN_ONSTAR, 8 RDS, 9 4G, 10 RADAR, 11 ADAS.
   - Kernel updates `Settings.System` key `arm_volume` bitmask, broadcasts `com.nwd.action.ACTION_VOLUME_STATE_CHANGE`, and `MCUDeviceManager` sends the state to the MCU over UART. MCU can also report OS volume state via `ACTION_OS_VOLUME_STATE_CHANGE` (extra `extra_volume_state`) stored in `Settings.System` key `arm_sound`.
   - BT/A2DP volume state is set by `bt-service` with `KernelUtils.setBtVolumeState` = volume type 1; `A2DPManager` also toggles `nwd_arm_volume_type` bit 4 and broadcasts `com.bt.ACTION_A2DP_VOLUME_STATE_CHANGE` (0/1).

3. **Standard `AudioManager` / custom framework hooks** observed:
   - `kernel-service SourceMgr.reset()` uses standard `AudioManager` on stream 3 (music): `setStreamMute(3, false)` and, when MCU sets volume, `setStreamVolume(3, getStreamMaxVolume(3), 0)`.
   - `bt-service PlayerService` uses custom framework method `AudioManager.setNwdStreamVolume(stream, volume, flags)` (stream 2 ring and stream 0 voice, level 15) at incoming-call start.
   - `bt-service BTManager` sets BT audio level via reflection `android.os.Hardware.setaudiolevel(int)`.

Recommendation for Vuelta: use the SettingFeature Binder (`setAudioParam(14, value)` and `registAudioCallback`) for system volume to stay consistent with the NWD overlay and MCU/CAN behavior. Standard `AudioManager.adjustStreamVolume(STREAM_MUSIC, ...)` may change media loudness but bypasses NWD volume UI/MCU state — verify on the target T3 ROM whether both are linked.

### 3.3 Brightness / backlight

No use of standard `Settings.System.SCREEN_BRIGHTNESS` was found in any decompiled APK. Stock paths:

1. **Factory/display API** (`kernel-service`, `launcher`, etc. `FactoryUtils`):
   - `setBrightness(context, value)`:
     - If `PlatformUtils.getPlatform() == 2`: sends broadcast `com.nwd.ACTION_SET_DISYPLAY` with extras `extra_param = "brightness"` and `brightness = <int>`; fallback storage key in `Settings.System` is `display_brightness` (default 47). Contrast/saturation/hue use the same broadcast with `extra_param` = `contrast`/`satuation`/`hue`, and `extra_param=default` / `save`.
     - Otherwise: reflection call `android.os.Hardware.setLcdBrightness(int)` (getter `getLcdBrightness()`); related `setLcdContrast`, `setPwm1Save`.
   - Setting `com.nwd.ACTION_SET_BRIGHTNESS` (`com.nwd.action.ACTION_SET_BRIGHTNESS`, extra `extra_brightness`) exists as a constant in `KernelConstant` but no handler was found in the decompiled kernel/launcher code; treat as unused/uncertain.

2. **Settings service Binder** (`SettingFeature`):
   - `setDayBackLight(int)` and `setBackLightSwitch(boolean)` exist on `com.nwd.setting.service.SettingFeature`; related `Settings.System` keys: `mcu_back_light_day`, `mcu_back_light_night`, `mcu_back_light_max`, `mcu_back_light_state`.
   - `KernelUtils.requestSetBackLightSwitch` broadcasts `com.nwd.action.ACTION_SET_BACKLIGHT_SWITCH` with `extra_backlight_switch`.

3. **Backlight key**: MCU key value 81 (`BACK_LIGHT_ADJUST`) reaches the key broadcast path; actual brightness UI/consumer was not in the decompiled launcher sources.

Recommendation for Vuelta: target the same path the ROM uses by platform. On Platform 2 use the `com.nwd.ACTION_SET_DISYPLAY` broadcast; otherwise call `android.os.Hardware.setLcdBrightness(int)` via JNI/reflection (or `SettingFeature.setDayBackLight` if you bind the settings service). Verify on the T3 device which platform branch is active (the stock factory logs `getBrightness` after calling `Hardware.getLcdBrightness`; if it returns a real value, the Hardware path is live).

### 3.4 Other related kernel broadcasts for Vuelta

- `com.nwd.action.ACTION_MCU_STATE_CHANGE` — extra `extra_mcu_state` (byte: 0 off/sleep, 1 ACC on, 2 power off?, 3 ACC off/delay; stock treats 0 off, 1 on, 3 delay shutdown). BT toggles module power on 0/1, disconnects HFP on state 3 delay, reconnects on state 1 after CarPlay disconnect.
- `com.nwd.kernel.service.KernelService` action for binding kernel AIDL `com.nwd.kernel.aidl.IKernelFeature` (descriptor `com.nwd.kernel.aidl.IKernelFeature`).
- `com.nwd.action.ACTION_CHANGE_SOURCE` (`extra_source_id` byte), `com.nwd.action.ACTION_REQUEST_CHANGE_SOURCE`, `com.nwd.action.ACTION_KEY_VALUE`, `com.nwd.action.ACTION_MEDIA_PLAY` (`extra_appid`), `com.nwd.action.ACTION_BACKCAR_STATE_CHANGE` (`extra_backcar_state`).
- Media source IDs seen: current source 0 is launcher/NWD? BT source appid 10, BT music appid 15, radio 8, GPS 1, DVD 5, etc. (from `KeyRuleConfig`/`SourceConstant`).

---

## 4. Integration notes

1. **Bluetooth UI/state**: bind `com.bt.bc03.BTService` (`com.bt.ACTION_START_SERVICE`) and register a dynamic receiver for the `com.bt.ACTION_*` state broadcasts; use `com.bt.BTFeature` AIDL for actions (connect/disconnect/pair list/play/pause/next/prev/call control). Listen for `com.bt.ACTION_AVRCP_MUSIC_ID3` to show title/artist (no album on this stack). Do not open `/dev/goc_serial` while `bt-service` is running.
2. **BT audio PCM**: to replace the stock `PlayerService` audio bridge, connect to `/dev/socket/goc_control` + `/dev/socket/goc_data` (and `goc_sco` for HFP) and implement the `goc_control` command parser + PCM sink. This is a replacement for the stock audio bridge, not a way to send AT commands.
3. **CarPlay**: explicit launch `com.zjinnova.zlink / com.zjinnova.android.zlink.features.main.MainActivity` (singleTask) to foreground/keep warm; monitor `com.zjinnova.zlink` broadcast (`status`, `phoneMode`) plus `getprop zj.phonelink.type` and `rw.cp.link.state`; never force-stop ZLink. Handle CarPlay/Bluetooth HFP handoff the same way stock does: disconnect HFP when CarPlay connects, watch `carplay_call_status`/`PHONE_CALL_ON/OFF`, reconnect HFP after CarPlay disconnect/ACC cycle.
4. **Volume/brightness/keys**: listen for `com.nwd.action.ACTION_KEY_VALUE` (`extra_key_value` byte, `extra_key_type` byte); use SettingFeature Binder `setAudioParam(14/15/16, ...)` for volume; use platform-appropriate brightness path (`Hardware.setLcdBrightness` reflection or `com.nwd.ACTION_SET_DISYPLAY` broadcast); keep the reverse-camera overlay untouched during source changes.

### Gaps / unverified

- `sys.nwd.mfi.status` is **not present** in the decompiled APKs/native libs examined; only verified MFI artifacts are listed above. Check live device properties before depending on it.
- `rw.cp.link.state` clear value/timing and `rw.zlink.conn.bg` semantics were not resolved from these artifacts; verify with `getprop`/logcat on the device.
- ZLink's real Java business logic is Tinker-loaded and not readable as decompiled Java; broadcast/property behavior is reconstructed from `AndroidManifest.xml`, native libs, and stock consumers in `bt-service`/`kernel-service`/`launcher`.
- Album metadata is not exposed by the GOC AT# ID3 indication (`MI` carries title + artist only).
- Brightness path depends on `PlatformUtils.getPlatform()`; confirm which branch is active on the T3 unit.
