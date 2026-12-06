# Architecture, dependencies and design decisions

## Module layout

```
:core  (pure JVM Kotlin, Java-8 API surface, no Android classes)
  audio/      Model (formats, params, frames), ChannelMixer, FrameBroadcaster, StreamHub (encoder stages)
  codec/      AudioEncoder, PcmEncoder, OpusFrameEncoder (Concentus), DefaultEncoderFactory
  container/  WAV header, AAC (AudioSpecificConfig, ADTS), Ogg Opus muxer
  rtp/        RTP packetizers (L16, Opus, AAC-hbr), RTCP sender report, SDP
  rtsp/       RtspServer
  http/       HttpServer, AudioStreamHandler
  auth/       Digest authentication
  util/       Logger, Backoff, ServiceStateMachine/Health, StallWatchdog

:app   (Android, Kotlin, framework APIs only)
  AppRuntime/App            process singletons, single entry point for changing settings
  Config.kt                 AppConfig, validation, JSON mapping, ConfigurationManager, CredentialStore (Keystore)
  AudioDevices.kt           AudioDeviceManager: enumeration, capability probing, RecorderFactory
  AudioCaptureManager.kt    AudioRecord lifecycle, effective-config verification, capture thread
  AacEncoder.kt             MediaCodec AAC-LC
  Engine.kt                 orchestration, per-component recovery, health checks, locks, status snapshot
  NetworkMonitor.kt         connectivity callbacks + LAN address
  MonitoringService.kt      foreground service, notification, Notices
  BootReceiver.kt           resume after reboot / app update
  ApiRouter.kt + assets/    HTTP routes, status and settings web pages
  PermissionManager.kt      status + plain-English, version-aware explanations
  MainActivity, SettingsActivity, PermissionsActivity, LogActivity, Ui.kt
  LoggingManager.kt         ring buffer + rotating private file
```

`AudioDeviceManager`, `AudioCaptureManager`, `RtspServer`, `HttpServer`, `MonitoringService`, `NetworkMonitor`, `ConfigurationManager`, `PermissionManager`, and `LoggingManager` are standalone components. Pipeline/encoder/streaming/recovery roles are split between `ChannelMixer` + `StreamHub` (processing, encoders, client distribution) and `Engine` (orchestration and per-component recovery).

### Why `:core` is a separate JVM module
RTSP, HTTP, RTP packetisation, Opus and the stream fan-out have no need for Android, so they run in ordinary JUnit tests with **real ffmpeg as the client**. That is how interoperability was verified before any phone was involved.

## Data flow

```
 AudioRecord (one per process)           capture thread: read 20 ms -> ChannelMixer (select/downmix/gain) -> PcmFrame
        |                                                                      |
        |                                                                      v  publish(): never blocks
        |                                                                StreamHub.pcmBus  (bounded queue per stage, drop-oldest)
        |                                                                      |
        |                                   +----------------------------------+------------------+
        |                                   v                                  v                  v
        |                             PCM stage (LE bytes)              Opus stage (Concentus)   AAC stage (MediaCodec)
        |                                   |   (a stage exists only while at least one client uses it)
        |                                   v   FrameBroadcaster<EncodedFrame>, bounded queue per client (100 frames = 2 s, drop-oldest)
        |                   +---------------+----------------+-----------------------+
        |                   v                                v                       v
        |         RTSP session sender thread        HTTP streaming handler     (more clients ...)
        |         RTP packetizer per client         WAV / Ogg / ADTS writer per client
```

* The microphone is opened **once**. Frames are shared by reference; each client packetizes/muxes its own copy (sequence numbers, timestamps and Ogg pages are per client).
* **Capture never waits for a client.** `publish` only offers into bounded queues. A slow client's queue drops its *oldest* frames and counts them; a socket write that blocks for more than 10 s is closed by a watchdog. Measured in tests: capture publish time stayed under 100 ms with a deliberately stalled RTSP-TCP client and a stalled HTTP client attached.
* Timestamps come from the capture sample position, not the wall clock, so RTP timing is regular, and dropped frames show as timestamp gaps.

## Pipeline vocabulary

| Concept | Where it lives |
|---|---|
| Physical input device | `AudioDeviceInfo`, chosen by type/name/address, `setPreferredDevice` + verification with `getRoutedDevice()` |
| Actual capture channels | `EffectiveCapture.captureChannels`, taken from `AudioRecord.getChannelCount()` after init |
| Selected channel configuration | `AppConfig.inputChannels` (mono / left / right / both) |
| Output channels | `AppConfig.outputChannels`; fixed by configuration, so the stream format never changes just because the input did |
| Encoding | `OutputFormat` (PCM / Opus / AAC) |

After `AudioRecord` initialisation the app compares what Android opened with what was requested (sample rate, channel count). A mismatch is a failure, not a silent substitution.

## Service state machine

`ServiceStateMachine.overall(Health)` is a pure function (unit tested):

| State | Meaning |
|---|---|
| STOPPED | not wanted (or streaming paused remotely) |
| STARTING | a component is starting |
| STREAMING | capture running **and producing audio** (not silent), every enabled server up, encoder healthy, network up |
| RECOVERING | any component is being retried, the network is down, or capture is running but silent/stalled |
| ERROR | microphone permission missing, or a component exhausted its fast retries (slow retries continue if enabled) |

## Recovery

* Each of capture, RTSP, HTTP and the encoder has its own `Recoverable` with its own `Backoff`: 1 s, 2 s, 4 s ... capped at 60 s, up to *N* fast attempts (default 10), then (optional) one attempt every 5 minutes.
  The backoff history is forgotten after 30 s of stable running.
* A restart of one component does not touch the others. An encoder-only change swaps the `StreamHub` but leaves the microphone running.
* Detected failures: `AudioRecord` read errors (including `ERROR_DEAD_OBJECT`), no data for 5 s, capture thread death, 10 s of digital silence, input device removal (`AudioDeviceCallback`), server accept-loop death, server not answering a loopback probe (every 30 s and after a network change), encoder exceptions (up to 3 in-place restarts, then the stage is retired and re-created on demand).
* Network: when Wi-Fi returns or the address changes the servers are probed after 1.5 s and only restarted if they are not answering (listening sockets bound to all interfaces survive address changes).
* If the selected input is unplugged, capture falls back to the built-in microphone (logged and shown) and moves back automatically when the input returns.
* The default "Automatic" choice pins no device: Android routes to a connected external microphone (wired headset, USB) and otherwise to the built-in one. If an external microphone is plugged in while capture runs on the built-in one, capture restarts so it can take over; if it is unplugged, capture fails over through the normal recovery path.
* Every attempt and outcome is logged under the tag `Recovery`.
* The permission is re-checked every 5 s; if it was revoked the service shows an error and does not retry; if it is granted again capture resumes.

`Engine` is one class because its pieces share one single-threaded control loop; splitting it would mean passing the same locks and state between classes without making anything simpler.

## Dependencies

| Component | Dependency | Licence | Why |
|---|---|---|---|
| Opus encoder | `io.github.jaredmdobson:concentus:1.0.2` (pure-Java port of libopus) | BSD-3-Clause-style (Xiph.Org, Skype, CSIRO, Microsoft, J.-M. Valin, Logan Stromberg...) | No platform Opus *encoder* exists before Android 10. Pure Java = no NDK, no ABI, no 16 KB page-size issues; Java 8 bytecode runs on API 24. |
| AAC encoder | Android `MediaCodec` | platform | Every Android device ships a software AAC-LC encoder. |
| RTSP | own implementation | - | See below. |
| HTTP | own implementation | - | See below. |
| JSON | `org.json` from the Android platform | platform | Compile-only in `:core` / test-only on the JVM. |
| Tests | JUnit 5 / `kotlin-test`, JUnit 4 (app), `org.json:json` | EPL 2.0 / Apache 2.0 / JSON licence | Test classpath only, not shipped. |

No AndroidX, no Google Play Services, no network SDKs, no analytics. The release APK contains only the app, the Kotlin standard library and Concentus.

### Why the RTSP and HTTP servers are written in-house

* Widely used Android RTSP libraries (e.g. `pedroSG94/RTSP-Server`) are camera-first streaming stacks not documented for audio-only streams with RTP L16, Opus (RFC 7587), or AAC-hbr (RFC 3640).
* NanoHTTPD has had no recent releases and lacks the per-client back-pressure control this app needs.
* The protocol surface is small and was verified against **real third-party clients** (ffmpeg over RTSP/UDP, RTSP/TCP, HTTP, with authentication).

### Opus: performance and licensing notes
Concentus is a managed-code port, so it uses more CPU than native libopus. At 48 kHz mono, complexity 5, 64 kbit/s the encoder is only active while an Opus client is connected; its cost on a Galaxy S6 has **not been measured** (no device). If it proves too heavy, lower the complexity in settings, or choose PCM/AAC. Concentus' licence requires its copyright notice and disclaimer to accompany binary distributions: see `THIRD_PARTY_LICENSES.md`.

## Security design

* Optional Digest authentication (separate credentials for RTSP and HTTP). The password is never sent, never returned by the API, never logged (also redacted defensively), and is stored AES-256-GCM encrypted under a non-exportable Android Keystore key. If the key is lost the password reads as absent and the server **refuses to start** rather than falling back to open access.
* Write requests refuse cross-origin browsers (Origin/Host check) and non-JSON bodies. Web pages are served with a strict Content-Security-Policy and are built with `textContent` only.
* Limits: request line 8 KB, 64 headers, body 64 KB, 32 HTTP connections, 24 RTSP connections, 10 s read timeout, 10 s write-stall watchdog.
* Digest with MD5 protects the password on the LAN but not the audio, and a captured response can be replayed within the 10-minute nonce lifetime. This is acceptable only for a private trusted network. There is no TLS.
* No data leaves the phone; there is no telemetry, analytics or cloud component.
* `allowBackup=false` and an explicit empty data-extraction policy keep settings out of cloud backups and device transfers.
