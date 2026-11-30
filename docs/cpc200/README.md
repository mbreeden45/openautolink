# CPC200 dongle backend (fork build)

A Carlinkit **CPC200-CCPA** (USB `1314:1520` / `1314:1521`) is the CarPlay client: the
iPhone's CarPlay session ends on the dongle, which holds Apple's authentication. OAL only
talks to the dongle over USB bulk. It needs no MFi credentials, no network, and no Android
Auto or native CarPlay code.

```
iPhone ──(dongle's own Bluetooth/Wi-Fi, or wired if the dongle supports it)──▶ CPC200
CPC200 ──USB bulk: 16-byte frames, magic 0x55aa55aa──▶ OAL (com.mbreeden.oalcarplay)
   VIDEO_DATA: 20-byte header + H.264 ─▶ Cpc200VideoAdapter ─▶ OAL MediaCodecDecoder ─▶ SurfaceView
   touch ◀── MULTI_TOUCH ◀── SurfaceView (aspect-locked, letterboxed)
   heartbeat every 2 s, started before any other byte
```

## Build

| | |
|---|---|
| Build type | `cpc200`. It is a build type, not a flavor, so every upstream Gradle task keeps its name. |
| applicationId | `com.mbreeden.oalcarplay` (permanent; set in `app/build.gradle.kts`) |
| AAB | `./gradlew :app:bundleCpc200` → `app/build/outputs/bundle/cpc200/app-cpc200.aab` |
| CI | `.github/workflows/cpc200.yml`: CPC200 unit tests, the AAB, and a merged-manifest check (no network permissions, right id) |
| Signing | Set `UPLOAD_KEYSTORE_BASE64` + `UPLOAD_KEY_PASSWORD` (and optionally `UPLOAD_KEY_ALIAS`) in repo secrets. Without them CI produces an **unsigned** AAB that Play will not accept. |
| versionCode | `1000 + GitHub run number`, so each CI build goes up |

The upstream AA / native-CarPlay / cluster / voice components are **removed** from this
build's manifest (`app/src/cpc200/AndroidManifest.xml`). `Cpc200Application` replaces
`OalApplication`, so none of the upstream runtimes (Bluetooth advertiser, VHAL, EV, media
session) start. Their sources still compile unchanged, which keeps merges from upstream easy.

## Code map

| Layer | Files | Origin |
|---|---|---|
| Protocol | `transport/cpc200/Cpc200Protocol.kt`, `Cpc200Serializer.kt`, `Cpc200Parser.kt` | ported from carlink_native `protocol/` (MIT); new stream framer |
| Driver | `transport/cpc200/Cpc200AdapterDriver.kt` | ported `AdapterDriver.kt` (heartbeat first) |
| USB | `transport/cpc200/usb/Cpc200UsbLink.kt`, `Cpc200UsbSelection.kt` | ported `UsbDeviceWrapper.kt` claim logic |
| Permission | `transport/cpc200/usb/UsbPermissionArbiter.kt` (pure), `Cpc200UsbPermission.kt` | new (GM stale-dialog rules) |
| Supervisor | `session/cpc200/Cpc200Supervisor.kt` | ported `ConnectionSupervisor.kt` |
| Session | `session/cpc200/Cpc200Session.kt`, `Cpc200ConnectionService.kt` | new |
| Video | `video/cpc200/Cpc200VideoAdapter.kt` → reused `video/MediaCodecDecoder.kt` | new adapter, OAL decoder |
| Touch | `input/cpc200/Cpc200TouchMapper.kt` | ported multi-touch bookkeeping |
| Diagnostics | `diagnostics/cpc200/Cpc200Log.kt` (also forwarded to OAL `DiagnosticLog` + logcat tag `OAL-CPC200`) | new |
| UI | `ui/cpc200/Cpc200Activity.kt`, `Cpc200Screen.kt` | new |

## What a normal app cannot do (stated plainly)

- **U-Disk mode.** `android_work_mode=0` turns off Android Auto negotiation. It is a
  different firmware setting from `UdiskMode`. If the dongle boots presenting **only** its
  mass-storage interface, no host USB message can reach it, and claiming the storage interface
  is not something this app does. The app detects that state, logs `[USB_BUS]` and
  `[USB] … exposes only mass storage`, and says so on screen. The fix is the dongle's own
  stored setting, changed once from its web page on a phone (not from the car).
- **GM's USB prompts.** These are system UI. The app cannot close, pre-answer or suppress
  them. It can only avoid stacking prompts and recover from a stale one.
- **Wired vs wireless** is decided by the dongle hardware and firmware, not by the app. The
  `[PLUGGED]` line reports what the dongle says.

## Milestone 1 in-car checklist

Open the app and tap **Log** (top right), or read logcat tag `OAL-CPC200`. Each line has a
wall-clock timestamp. Every USB line names its `/dev/bus/usb/…` path.

**A. Cold car start (dongle plugged in, iPhone in the car)**
1. `[APP] CPC200 backend init: request 2400x960@60 dpi=200; network: none`
2. `[USB_EVENT] ATTACHED /dev/bus/usb/00X/00Y 1314:1520` (or `1521`), and/or
   `[USB_EVENT] ATTACHED (activity intent) …`
3. `[USB_BUS] /dev/bus/usb/… 1314:152x [if0 class=0xff … bulkIn=true bulkOut=true; …]`
   - Only `class=0x08` → U-Disk mode. Expect `[USB] … exposes only mass storage` and
     the on-screen U-Disk message. **Report this.**
4. Permission, one of:
   - `[USB_PERM] <path> already granted` / `granted by attach prompt after …ms` (no second prompt), or
   - `[USB_PERM] <path> requestPermission (wait <= 12s…)` then `answer granted=true live=true … -> GRANTED`
5. `[USB_ID] <path> 1314:152x manufacturer=… serial=…` and `[USB] <path> claimed if0 class=0xff IN=0x8? OUT=0x0? …`
6. `[PROTO] <path> start: heartbeat first …`, then `init 1/9 DPI=200 -> ok` … `init 9/9 WIFI_ENABLE(dongle radio) -> ok`,
   then `WIFI_CONNECT(dongle->phone) -> ok`. Any `FAILED` here is a bug.
7. `[PROTO] OPEN ack 2400x960@…` (the dongle's answer to OPEN)
8. **`[PLUGGED] phoneType=CARPLAY(3) wifi=… transport=… rawLen=… raw=…`**. Copy this line
   exactly. It settles wired vs wireless and which reading of the payload is right.
9. `[VIDEO] first frame 2400x960 …`, `[VIDEO] cached SPS/PPS for 2400x960 (… B)`,
   `[VIDEO] first frame into decoder …`, `[VIDEO] decoder state -> DECODING`,
   `[VIDEO] decoded (crop-corrected) 2400x960 via OMX.Intel.hw_vd.h264`
10. No `[SUPERVISOR] retry` or `[WATCHDOG]` lines after streaming starts, and no dongle failure at ~11.7 s.

**B. Touch:** tap icons, scroll a list, pinch the map. There's no log line per touch, but
nothing on screen should be offset or stretched, and the black bars ignore touches.

**C. Reverse camera / leave and return:** shift to R, then back to D. Expect
`[SURFACE] destroyed …`, then `[SURFACE] created WxH`, `[VIDEO] keyframe request (surface created) -> sent`,
and picture back in about a second. Note any `restarting session` line.

**D. USB permission edge cases (parked)**
- Unplug the dongle while the GM USB dialog is showing, plug it back in, then tap the old dialog:
  expect `[USB_EVENT] DETACHED <old>`, `-> RETRY_DEVICE_GONE (GM keeps that dialog open)`,
  `[USB_EVENT] ATTACHED <new>`, `answer granted=true live=false waitingFor=<new> -> RETRY_STALE_ANSWER`,
  then a fresh `requestPermission` for `<new>`. The screen says **"Close the old USB dialog first."**
- Ignore the dialog for 12 s: expect `no answer in 12s -> RETRY_TIMEOUT (re-prompting)`.

**E. USB power cut:** turn the car off long enough for USB power to drop, then back on.
Expect `[USB_EVENT] DETACHED …`, `[SUPERVISOR] connection lost …`, a few
`[SUPERVISOR] retry #n in …ms (after NO_DEVICE)`, then section A again on the new path. It
must never need an app restart.

**F. Flicker baseline (M3 fixes it; M1 only records it):** right after the first picture,
note any flicker and copy the `[VIDEO]` / `[SURFACE]` lines from that moment.

Report back: the `[PLUGGED]` line, the `[USB_BUS]` line, the first ~40 lines after
`[APP] …init`, and anything marked `FAILED`, `retry` or `WATCHDOG`.

## Milestone 2: audio, mic, focus, media keys

| Piece | File | Notes |
|---|---|---|
| Stream routing / focus / mic decisions (pure, tested) | `audio/cpc200/Cpc200AudioController.kt` | audioType 1 media, 2 nav, 3 call, 4 Siri; commands 1-13 |
| Playback | reused `audio/AudioPlayerImpl.kt` (`holdSessionFocus = false`) | 5 per-purpose AudioTracks, ducking, idle stop |
| Focus | `audio/cpc200/Cpc200AudioEngine.kt` | per stream, with the usage of its AAOS context; permanent media loss pauses the phone |
| Mic | `audio/cpc200/Cpc200MicCapture.kt` | VOICE_RECOGNITION → MIC → VOICE_COMMUNICATION → CAMCORDER, 240 ms silence probe, 8/16 kHz only, AEC/NS/AGC best effort |
| Media keys + now playing | `audio/cpc200/Cpc200MediaSession.kt`, `Cpc200MediaBrowserService.kt` | steering-wheel play/pause/next/prev → dongle |

The only upstream change is a new constructor option `holdSessionFocus` (default `true`,
unchanged behaviour) on `AudioPlayerImpl`.

### Milestone 2 in-car checklist

**G. First run (parked):** Android asks for the microphone once. Tap **Allow**. Expect
`[MIC] RECORD_AUDIO granted` and `[SERVICE] foreground connectedDevice|mediaPlayback|microphone`.

**H. Music:** play something on the iPhone.
- `[AUDIO] MEDIA stream 48000Hz 2ch (audioType=1 decodeType=…)`
- `[FOCUS] MEDIA request -> GRANTED`, and the car's radio/BT source stops
- `[MEDIA] playback PLAYING`, `[MEDIA] now playing: <song>`
- Pause on the phone: `[AUDIO] cmd MEDIA_STOP …`, `[FOCUS] MEDIA abandoned`

**I. Steering wheel:** press next / previous / play-pause. Expect `[KEY] media NEXT -> dongle NEXT`
and the track changes. If nothing is logged, GM is not routing keys to this app: choose
"OAL CarPlay" once as the media source in the car's media screen and try again.

**J. Navigation prompt over music:** `[AUDIO] NAVIGATION stream 16000Hz 1ch …`,
`[FOCUS] NAVIGATION request -> GRANTED`, music ducks, then `[AUDIO] cmd NAVI_STOP` and the music comes back up.

**K. Siri (hold the steering-wheel voice button if GM forwards it, or "Hey Siri"):**
- `[AUDIO] cmd SIRI_START …`
- `[MIC] VOICE_RECOGNITION delivers audio - using it` (or the next source that has signal)
- `[MIC] capture started 16000Hz mono decodeType=5 chunk=640B src=…`
- `[MIC] AEC enabled` / `NS enabled` / `AGC enabled` (or "not available")
- Red **● MIC** badge top-left while listening; Siri understands you
- `[AUDIO] cmd SIRI_STOP`, `[MIC] stop (siri ended)`
- Any `[MIC] WARNING … silent chunks` or `Android is SILENCING` line: **report it**.

**L. Phone call through CarPlay:** `[AUDIO] cmd PHONECALL_START … decodeType=3|5`,
`[MIC] capture started 8000Hz` or `16000Hz`, `[FOCUS] CALL request -> GRANTED`. The far end hears you.
If the call audio comes from the car's own Bluetooth phone UI instead (no `PHONECALL_START`),
the iPhone is also paired to the car's Bluetooth and the car took the call.

**M. Switch the car to FM radio while CarPlay music plays:** `[FOCUS] MEDIA change=LOSS`,
`[FOCUS] MEDIA lost permanently - pausing the phone`, `[CMD] to dongle PAUSE -> sent`.

## Not yet done (Milestone 3)

Wired-first handling, flicker fixes and the full diagnostics screen.
