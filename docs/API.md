# RTSPmic network interfaces

| Interface | Default | Where to change |
|---|---|---|
| RTSP | `rtsp://[your-phone-ip]:8554/audio` | Settings > Network (port, path) |
| HTTP | `http://[your-phone-ip]:8080/` | Settings > Network (port) |

Both servers listen on all network interfaces of the phone. Use only on a trusted private network.

---

## RTSP

* Methods: `OPTIONS`, `DESCRIBE`, `SETUP`, `PLAY`, `PAUSE`, `TEARDOWN`, `GET_PARAMETER`, `SET_PARAMETER`.
* One audio track, `trackID=0`, advertised in the SDP. The codec is the **Output format** setting.
* Transports: RTP/UDP (`RTP/AVP`) and RTP interleaved on the RTSP TCP connection (`RTP/AVP/TCP`). Multicast is refused (461).
* Multiple simultaneous clients (up to 24 connections). Each client has its own bounded queue; a slow client loses its own audio, never anyone else's.
* RTCP sender reports are sent every 5 s.
* Session timeout is 60 s; keep-alives (`OPTIONS`, `GET_PARAMETER`, or RTCP receiver reports over UDP) extend it.
* Authentication (optional): Digest (MD5, `qop=auth`). `OPTIONS` is answered without credentials, everything else requires them.

### RTP payloads

| Output format | SDP | RTP packetisation | Notes |
|---|---|---|---|
| PCM | `L16/<rate>/<channels>` | RFC 3551 (16-bit big-endian), payload type 96 | 20 ms frames are split into packets of at most 1024 bytes so UDP datagrams stay below the MTU. |
| Opus | `opus/48000/<channels>` + `sprop-stereo=0\|1` | RFC 7587, payload type 96 | RTP clock is always 48 kHz. The rtpmap carries the real channel count by default (`/2` with the *Strict RFC 7587 channel count for Opus* option); see below. |
| AAC | `mpeg4-generic/<rate>/<channels>`, `mode=AAC-hbr`, `config=<AudioSpecificConfig>` | RFC 3640 AAC-hbr, one access unit per packet | AAC-LC. |

**Mono Opus advertises `/1`.** RFC 7587 says the rtpmap should always read `opus/48000/2` and that mono is signalled only through the fmtp (`stereo=0`). ffmpeg and ffprobe ignore the fmtp and would report a mono stream as `opus,48000,2` (measured with ffmpeg 8.1.2), so the rtpmap carries the real channel count instead. A strict RFC 7587 client or server that insists on `/2` may reject or mishandle a mono stream.
For those, enable **Strict RFC 7587 channel count for Opus** (Settings > Audio > Output, with Opus selected; `audio.opusRfcChannelCount` in the API; off by default).
The rtpmap then always reads `opus/48000/2`, with `stereo=0;sprop-stereo=0` still signalling a mono stream. The cost is that ffmpeg/ffprobe and similar clients report a mono stream as 2-channel; the audio itself is identical. This option affects RTSP only: the Ogg Opus HTTP stream always carries the real channel count.

### Examples

```bash
ffplay -rtsp_transport tcp rtsp://[your-phone-ip]:8554/audio
ffmpeg -rtsp_transport udp -i rtsp://[your-phone-ip]:8554/audio -t 60 -c:a pcm_s16le capture.wav
ffmpeg -rtsp_transport tcp -i rtsp://user:password@[your-phone-ip]:8554/audio -f segment -segment_time 900 -c:a flac capture.flac
ffprobe -rtsp_transport tcp -show_streams rtsp://[your-phone-ip]:8554/audio
```

VLC: *Media > Open Network Stream* and enter the URL.

---

## HTTP

All endpoints are served with `Connection: close`. When HTTP authentication is on, **every** request, including the web pages and audio streams, needs Digest credentials (`curl --digest -u user:password ...`; browsers prompt automatically).

### Web pages

The dashboard (`/`) and settings (`/settings`) pages are HTML interfaces served from the phone. All UI state (theme, section collapse, analyser controls) is saved on the phone (`/api/ui`), so every browser and computer shows the same state. Browsers cache these for fast paint before the phone responds.

#### Dashboard (`/`)

**Status sections** (collapsible):
- **Service, Microphone, RTSP, HTTP**: service and microphone state, selected input, actual sample rate and channels, output format, uptimes, connected clients, Wi-Fi address, recent errors/recoveries
- **Hardware status**: battery level and charge state, temperature and health, thermal state, CPU, memory, storage, power-saver and battery-optimisation state, Wi-Fi signal (dBm with rating: excellent ≤−50, good −60, ok −70, poor weaker)

**Spectrum analyser** (collapsible):
- Scrolling spectrogram with frequency range, colour map, and gain controls
- Frequency scale and horizontal gridline toggles
- Gain starts at lowest setting
- Off by default; Start button activates it
- Reads `/stream.wav` like any HTTP client (counts as an audio client, needs capture running)

**Toolbar** (also on settings page):
- Start/Pause/Resume stream
- Listen live / Stop listening (plays `/stream.wav` in-page; stops on page exit)
- Settings

#### Settings (`/settings`)

Settings form with the same options as the app, in collapsible Audio, RTSP, HTTP and Operation sections.

## Audio streams

| Path | Content-Type | Description |
|---|---|---|
| `GET /stream` | depends on format | Whatever **Output format** is configured. |
| `GET /stream.wav` | `audio/wav` | 16-bit PCM WAV. Header sizes are `0xFFFFFFFF` (live stream; ffmpeg, VLC and browsers handle this). |
| `GET /stream.wav?seconds=N` | `audio/wav` | Finite file of exactly N seconds (1-3600) with a correct `Content-Length` (`44 + N * rate * channels * 2`). Adds `Content-Disposition: attachment`. |
| `GET /stream.opus` | `audio/ogg; codecs=opus` | Ogg Opus, pages of 100 ms. |
| `GET /stream.aac` | `audio/aac` | AAC-LC in ADTS framing. |

Add `?download=1` for a download filename, or `?seconds=N` to stop after N seconds.
These endpoints work for any format regardless of the configured RTSP format; the encoder for a format only runs while somebody is using it.
Errors: `409` format not possible at the configured sample rate, `503` capture not running/paused, `400` bad parameter.

```bash
ffplay http://[your-phone-ip]:8080/stream.wav
curl -o ten-seconds.wav "http://[your-phone-ip]:8080/stream.wav?seconds=10"
ffmpeg -i http://[your-phone-ip]:8080/stream.opus -t 30 out.flac
curl --digest -u admin:PASSWORD -o a.wav "http://[your-phone-ip]:8080/stream.wav?seconds=5"
```

### JSON API

Responses are JSON with `Cache-Control: no-store`. Errors look like `{"error": "...", "details": ["..."]}`.

#### `GET /api/status`

```json
{
  "service":   {"state": "streaming", "detail": "Audio is being captured and served", "paused": false,
                "uptimeSeconds": 33, "streamingUptimeSeconds": 32, "recoveries": 0, "encoderFailures": 0,
                "wakeLockHeld": true, "wifiLockHeld": true, "buildHash": "3f9a1c07be52", "android": 37},
  "microphone":{"state": "running", "permissionGranted": true, "silent": false, "captureUptimeSeconds": 32,
                "framesCaptured": 1648, "suspectedOverruns": 0, "lastPeak": 8,
                "selectedInput": "Built-in mic", "activeInput": "Built-in mic ...", "usingFallbackInput": false,
                "sampleRate": 48000, "captureChannels": 1, "channelSelection": "mono", "outputChannels": 1, "audioSource": "mic",
                "effectWarning": null, "processing": [],
                "effects": [{"effect": "Noise suppression", "available": true, "requested": "off", "active": false,
                             "confirmation": "confirmed", "source": "Android's recording status",
                             "result": "forced off, confirmed by Android's recording status"}],
                "activeMicrophones": [{"id": "builtin_mic", "description": "builtin_mic", "deviceType": "Built-in mic",
                                       "location": "main body", "directionality": "omnidirectional", "group": 0,
                                       "sensitivityDbfsPerPa": -38.0, "maxSplDb": 120.0, "minSplDb": 30.0}]},
  "output":    {"format": "pcm", "sampleRate": 48000, "channels": 1, "gainDb": 0},
  "rtsp":      {"enabled": true, "state": "running", "url": "rtsp://10.0.2.16:8554/audio", "authEnabled": false, "clients": [], "clientCount": 0},
  "http":      {"state": "running", "url": "http://10.0.2.16:8080/", "authEnabled": false, "streamClients": [], "streamClientCount": 0},
  "network":   {"up": true, "ip": "10.0.2.16"},
  "device":    {"battery": {"percent": 87, "state": "charging", "plugged": "usb", "temperatureC": 31.5, "voltageMv": 4123, "health": "good"},
                "cpu": {"cores": 8, "appPercent": 2.4, "systemPercent": null, "maxFreqMhz": 1804, "thermalStatus": "none"},
                "memory": {"totalBytes": 3865470566, "availableBytes": 1825361100, "lowMemory": false, "appPssKb": 86000},
                "storage": {"totalBytes": 28026076774, "freeBytes": 13314398617},
                "power": {"powerSave": false, "screenOn": false, "idle": false, "batteryOptimisationExempt": true},
                "wifiSignalDbm": -52, "uptimeSeconds": 400000},
  "errors":    {},
  "recentEvents": ["2026-12-01 23:07:39.802 INFO  Audio: Capture initialised: ..."]
}
```

`device` describes the phone itself and needs no extra permissions. Any part Android does not offer is `null`: `systemPercent` (whole-system CPU load) is only available where an app may read `/proc/stat`, which Android blocks from version 8, so `appPercent` (this app's share of the whole device's CPU, `null` until two samples at least a second apart exist) is the dependable CPU figure; `thermalStatus` needs Android 10+. `wifiSignalDbm` is read from the network capabilities on Android 10+ and from `WifiManager` (permission `ACCESS_WIFI_STATE`, declared for Android 7-9 only) before that.

`service.buildHash` is the first 12 hex characters of a SHA-256 over all project sources, resources, assets, tests and build scripts (see docs/BUILDING.md), so two phones reporting the same value run the same code.

`service.state` is one of `stopped`, `starting`, `streaming`, `recovering`, `error`. `streaming` is only reported while audio is really being captured (not silent, not stalled), every enabled server is running, and the network is up.
Passwords never appear anywhere in this API; only `passwordSet` booleans.

#### `GET /api/config` / `PUT /api/config`

`PUT` (or `POST`) takes a **partial** JSON object in the same shape as `GET` returns, sent as `Content-Type: application/json`.
The whole change is validated first; if anything is wrong nothing is saved (`422` for invalid values, `400` for unknown keys, wrong types or bad JSON).
Passwords are write-only: `rtsp.password` / `http.password`. Components that are not affected are not restarted.

```bash
curl http://[your-phone-ip]:8080/api/config

curl -X PUT -H 'Content-Type: application/json' \
     -d '{"audio": {"format": "opus", "gainDb": 6}}' http://[your-phone-ip]:8080/api/config

curl -X PUT -H 'Content-Type: application/json' \
     -d '{"rtsp": {"authEnabled": true, "user": "bird", "password": "correct horse"}}' http://[your-phone-ip]:8080/api/config
```

Reply: `{"result": "Settings saved", "applied": ["audio encoders restarted (connected clients reconnect)", ...], "config": {...}}`.

| Section | Keys |
|---|---|
| `input` | `deviceType` (Android `AudioDeviceInfo` type, 15 = built-in mic, -1 = system default; type 15 with an empty `deviceName` and `deviceAddress` means "automatic": Android picks the built-in mic), `deviceName`, `deviceAddress` (the mic position, e.g. `bottom` or `back`, which tells apart built-in mics that share a name), `audioSource` (`mic`, `unprocessed`, `voice_recognition`), `noiseSuppression`, `autoGainControl` and `echoCancellation` (each `default` = leave the phone's choice alone, `on` or `off` = ask Android to force it; the outcome per effect is reported in `microphone.effects` of `/api/status`, where `active` is the state Android reports for the recording (`null` = could not be read) and `source` says where that came from, and `confirmation` says whether a forced setting is backed by feedback: `confirmed` (Android's recording status, available on Android 10 and newer, agrees), `unconfirmed` (no usable status, so it is not known whether the setting took effect; this is always the outcome of a forced setting on older Android), `contradicted` (Android reports the opposite), `failed` (the effect could not be created, controlled or changed) or `not_requested` (device default, or the effect does not exist); this is evidence, not proof, because vendor processing can be invisible to apps; `microphone.effectWarning` is a plain sentence (or `null`) naming every forced setting that is unconfirmed, contradicted, failed or unavailable, which the app's main screen and the web status page show on a line under "Processing", after a bold "Warning:" (the app's own screen words an unconfirmed setting as "unconfirmed and cannot be guaranteed active", while this API text stops at "unconfirmed"); `microphone.processing` lists every available effect set to something other than the device default, alphabetically, as `"Noise suppression (forced off)"` or `"Automatic gain control (forced on)"` (empty when everything is at default, shown as "Device default"), which is the "Processing" row; and `microphone.activeMicrophones` lists the physical mics in use (Android 10 and newer), and `GET /api/devices` lists which effects the phone provides), `channels` (`mono`, `left`, `right`, `both`) |
| `audio` | `sampleRate`, `outputChannels` (1 or 2; 2 only with `channels: both`), `gainDb` (-20..30), `format` (`pcm`, `opus`, `aac`), `opusBitrateKbps` (8-256), `opusComplexity` (0-10), `opusRfcChannelCount` (boolean, default `false`: advertise `opus/48000/2` over RTSP even for mono, as RFC 7587 requires), `aacBitrateKbps` (16-320) |
| `rtsp` | `enabled`, `port` (1024-65535), `path`, `authEnabled`, `user`, `password` |
| `http` | `port`, `authEnabled`, `user`, `password` |
| `operation` | `autoStartOnLaunch`, `startAfterReboot`, `keepAwake`, `autoRecover`, `recoveryMaxFastAttempts` (1-50), `recoverySlowRetry` |

Changing the HTTP port or HTTP authentication restarts the HTTP server about 0.7 s after the reply is sent, so the next request must use the new port or credentials.
Changing the format, sample rate or channel layout disconnects connected clients (the stream they were decoding no longer exists); they can reconnect immediately.

#### `POST /api/config/reset`
Restores every setting to its default, deletes stored passwords and clears the saved web-interface preferences.

#### `GET /api/ui` / `PUT /api/ui`
Web-interface preferences shared by every browser, stored on the phone. `GET` returns what has been saved (`{}` until something is). `PUT` (or `POST`) takes a **partial** document that is merged key by key, for example `{"analyser": {"gain": -5}}`; unknown keys and out-of-range values are rejected with `400` and nothing is saved.
Same browser-safety rules as the other write requests. The reply is the whole stored document.

| Key | Values |
|---|---|
| `theme` | `"d"` dark, `"l"` light |
| `sections` | object of section name (`svc`, `mic`, `rtsp`, `http`, `dev`, `ev`, `sp`, `s-audio`, `s-rtsp`, `s-http`, `s-op`) to `true` (open) / `false` (collapsed) |
| `analyser` | `lo`, `hi` (Hz, 0-96000, `lo` below `hi`), `gain` (-20..40 dB), `cm` (`Inferno`, `Magma`, `Viridis`, `Grayscale`), `scale`, `grid` (booleans) |

#### `GET /api/devices`
Lists audio inputs with Android's reported capabilities and, where the app has tested the input (Settings > Audio > **Test inputs**), the verified sample rates, mono/stereo support and stereo quality. The web settings page adds an "Automatic" entry on top of this list, with a description underneath the menu of what Android has detected; it pins no device, so Android uses a connected external microphone (wired headset, USB) and otherwise the built-in one. Built-in mic labels end with the mic position, for example `Built-in mic: SM-S901E (bottom)`.

Test results are kept per capture source, so `verified`, `verifiedAt` and `rates` on each device describe the configured source (named in `capabilitiesSource`) and disappear when the source is changed until the input is tested again. Further fields:

- `description` (on each device): one plain sentence saying what kind of input it is, for example "A headset with a microphone, connected by USB." The settings screens show it under the input menu, followed by "Highest rate: 48 kHz." once the input has been tested. The input menu itself shows only the name followed by `(tested)` or `(untested)`, or `(not connected)` for a saved input that is unplugged.
- `effects`: which platform effects exist on this phone (`noise_suppression`, `auto_gain`, `echo_cancellation`, each true or false), plus `effectStatusCheck` (true when this Android version can report which effects are active, so forced settings can be confirmed) and `effectAdvice` (what this phone supports; the settings screens show only the effect menus the phone provides) and `effectWarning` (text the settings screens show after a bold "Warning:" when forced settings can never be confirmed on this Android version, otherwise `null`).
- `microphones`: the physical microphones the phone reports (Android 9 and newer, otherwise empty), with `id`, `description`, `deviceType`, `location`, `directionality`, `group` and, when known, `sensitivityDbfsPerPa`, `maxSplDb`, `minSplDb`.
- `unprocessed`: `property` (the raw `SUPPORT_AUDIO_SOURCE_UNPROCESSED` value, or null when the phone does not define it), `declared` (the phone states the source is raw) and `opens` (result of the last test-open, null if never tested). `audioSources` lists `unprocessed` when it is declared or opened in a test; an opening source that is not declared may still be processed by Android.

#### `POST /api/streaming/stop` and `POST /api/streaming/start`
Pause/resume audio capture, the RTSP server and encoders **without** stopping the service or the HTTP server, so streaming can be resumed remotely.
While paused `state` is `stopped`, audio endpoints return `503`. These calls return `202`.
Stopping the whole service (and microphone use) is deliberately only possible from the phone: a remote "stop" you cannot undo would defeat unattended operation.

#### `GET /api/log?lines=N`
Last N (1-600) diagnostic log lines as plain text.

### Browser-safety rules for write requests

To stop a web page on another site from reconfiguring your phone, write requests (`PUT`/`POST`) are refused with `403` if an `Origin` header is present and does not match the `Host` header, and with `415` if a request body is not `application/json`. Normal tools (`curl`, scripts) are unaffected.
