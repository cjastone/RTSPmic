# RTSPmic: Android phone as a network microphone 🎙️

Turns almost any Android phone (Android 7 and above e.g. Galaxy S6, HTC One M9, Xperia Z5, Nexus 6 and newer devices) into an unattended network microphone.  Captures microphone audio and serves it over:

* **RTSP**: `rtsp://[your-phone-ip]:8554/audio` (PCM/L16, Opus or AAC; UDP and TCP; can serve multiple clients)
* **HTTP**: `http://[your-phone-ip]:8080/` (status page, settings, spectrum analyser, JSON API, live in-browser audio streaming)

The web interface is plain HTTP only (no TLS).  **You must type the `http://` prefix explicitly**; most browsers attempt `https://` by default, which with fail with an SSL error.

Does not require Google Play Services, captures no analytics and serves no ads.  Requires 8 permissions in total (see `docs/PERMISSIONS.md`).

## Quick start 🚀

1.  Install `RTSPmic-release.apk`: copy it to the phone and open it, allowing "install unknown apps" for your file manager once.  Alternative, sideload via `adb` with a USB cable: `adb install -r RTSPmic-release.apk`.
2.  Open **RTSPmic**, press **Start monitoring**, read the explanation and grant any requested permissions.
3.  The main screen shows the stream addresses; copy/share them, or open the web interface in a browser.
4.  Stream: Connect via RTSP to `rtsp://[your-phone-ip]:8554/audio` in your streaming client (e.g.  VLC or `ffplay`), or listen via your browser.

For detailed operating instructions, see [docs/OPERATIONS.md](docs/OPERATIONS.md).

## Documentation 📄

| File | Content |
|---|---|
| `docs/API.md` | RTSP and HTTP endpoints, JSON API, examples |
| `docs/BUILDING.md` | Build requirements, commands, release signing |
| `docs/PERMISSIONS.md` | Permission matrix, plain-English explanations, Android 7-17 behaviour, limits Android imposes, audit |
| `docs/OPERATIONS.md` | Setup for unattended use, setting costs, states, diagnostics, known limitations |
| `docs/ARCHITECTURE.md` | Modules, data flow, recovery design, dependencies and why |
| `THIRD_PARTY_LICENSES.md` | Libraries and licences |

## Audio streaming formats 🔉

| Format | RTSP | HTTP | Notes |
|---|---|---|---|
| PCM | L16 (RFC 3551) | `/stream.wav` (live or exact-length download) | Default.  No CPU, ~770 kbit/s mono 48 kHz.  |
| Opus | RFC 7587 | `/stream.opus` (Ogg Opus) | Concentus (pure Java), rates 8/12/16/24/48 kHz.  Mono is advertised as 1 channel over RTSP (RFC 7587 says 2); the *Strict RFC 7587 channel count for Opus* setting restores the compliant `/2`. |
| AAC-LC | RFC 3640 AAC-hbr | `/stream.aac` (ADTS) | Platform `MediaCodec`.  |

48 kHz mono is the default.  Left, right, both-channel and mono-downmix selection exist; unsupported device/channel/rate combinations are not offered once an input has been tested
(Settings > Audio > Test inputs).

## Building it yourself 🏢

See `docs/BUILDING.md` for build requirements, commands, and release signing instructions.

## Project layout 📂

```
core/     pure-JVM protocol and audio code + unit/integration tests
app/      Android app (service, capture, UI, API routes, web assets)
docs/     documentation
tools/    icon generator
```

## Screenshots 📸

### App Interface

<a href="screenshots/screenshot-app-1.png"><img src="screenshots/screenshot-app-1.png" width="23%" style="display:inline-block; margin-right:1%; margin-bottom:1%" alt="App Screenshot 1" /></a>
<a href="screenshots/screenshot-app-2.png"><img src="screenshots/screenshot-app-2.png" width="23%" style="display:inline-block; margin-right:1%; margin-bottom:1%" alt="App Screenshot 2" /></a>
<a href="screenshots/screenshot-app-3.png"><img src="screenshots/screenshot-app-3.png" width="23%" style="display:inline-block; margin-right:1%; margin-bottom:1%" alt="App Screenshot 3" /></a>
<a href="screenshots/screenshot-app-4.png"><img src="screenshots/screenshot-app-4.png" width="23%" style="display:inline-block; margin-bottom:1%" alt="App Screenshot 4" /></a>

<a href="screenshots/screenshot-app-5.png"><img src="screenshots/screenshot-app-5.png" width="23%" style="display:inline-block; margin-right:1%; margin-bottom:1%" alt="App Screenshot 5" /></a>

### Web Interface

<a href="screenshots/screenshot-web-1.png"><img src="screenshots/screenshot-web-1.png" width="23%" style="display:inline-block; margin-right:1%; margin-bottom:1%" alt="Web Screenshot 1" /></a>
<a href="screenshots/screenshot-web-2.png"><img src="screenshots/screenshot-web-2.png" width="23%" style="display:inline-block; margin-bottom:1%" alt="Web Screenshot 2" /></a>

## Development

- Claude Sonnet 5.5: development and code generation
- JDK 17+: Kotlin and Android development
- Kotlin: primary language
- Android SDK 37: target platform

## Licence

This project is licensed under the **GNU General Public License v3 (GPL-3.0)**. See the [LICENSE](LICENSE) file for details.

Third-party licences: [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).
