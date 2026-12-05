# Operating RTSPmic for unattended use

## Recommended setup for a permanent monitoring station

1. Plug the phone into mains power and connect it to Wi-Fi. Give it a **fixed address** (DHCP reservation in your router): the stream URL then never changes.
2. Install the APK, open the app, press **Start monitoring**, then allow the microphone (and notifications on Android 13+).
3. Settings > Audio: choose the **capture source**. "Unprocessed" (when available) avoids the phone's automatic gain control and noise suppression, which are tuned for voices. If unavailable, "Voice recognition" may also bypass processing, though it may still apply voice-specific filters. Run **Test inputs** (monitoring stopped) to discover what the microphone supports.
4. Settings > Network: set passwords unless the network is fully trusted.
5. Settings > Operation: leave *Keep device awake* on; turn on *Start after reboot*; consider excluding the app from battery optimisation (button provided).
6. On Samsung/Xiaomi/Huawei/OnePlus phones also add the app to the manufacturer's "never sleeping / unrestricted" list (see `PERMISSIONS.md`).
7. Open the app after a reboot or update to confirm it says **Streaming**. On Android 14+ you may have to tap the "Tap to resume monitoring" notification after a reboot.

## Choosing the right capture source

| Source | Best for | Trade-offs |
|---|---|---|
| **Unprocessed** | Bird/wildlife monitoring, general environmental sound, music | Highest fidelity; raw signal includes all noise. Best when you want the microphone exactly as-is. |
| **Voice recognition** | Baby monitors, speech recording | Optimized for speech frequencies; may suppress wind noise and low frequencies. Can help in very noisy environments where background noise overwhelms speech. |
| **Standard mic** | General use when fidelity is less critical | Applies automatic gain control and noise suppression tuned for voices; will compress dynamic range and alter natural sound characteristics. |

## What each setting costs and gives

| Setting | Default | Effect on reliability | Effect on power |
|---|---|---|---|
| Keep device awake | on | Prevents CPU/Wi-Fi sleep from pausing the stream | Slightly higher; irrelevant when plugged in |
| Start after reboot | off | Resumes after power cuts (limited on Android 14+) | none |
| Start monitoring when the app is opened | off | Convenience only | none |
| Recover automatically | on | Restarts failed parts by themselves | none |
| Fast recovery attempts / keep trying every 5 min | 10 / on | How hard it tries before showing an error | negligible |
| Output format | PCM | PCM = no CPU, most compatible, ~770 kbit/s mono 48 kHz; Opus/AAC = low bandwidth, some CPU | Opus > AAC > PCM |
| Sample rate | 48 kHz | Only rates the device really opened (after *Test inputs*) are offered | - |

## States shown in the app, notification and `/api/status`

| State | What it means for you |
|---|---|
| Stopped | Nothing is being captured. |
| Starting | Components are starting (normally 1-2 s). |
| Streaming | Microphone is delivering audio, the servers are up, the network is up. |
| Recovering | Something failed and is being retried automatically (details are shown). Includes "Wi-Fi is down" and "microphone is silent". |
| Error | Needs you: the microphone permission is missing, the port is in use, or retries are exhausted (slow retries continue every 5 minutes if enabled). |

The state is never "Streaming" while the microphone is unresponsive (blocked, muted, or disconnected).

## Diagnostics

* In the app: **Diagnostics** (view, share, or save to a file you choose). Over HTTP: `/api/log`.
* Logged: startup/shutdown, service lifecycle, permission results, device add/remove, capture initialisation with the *actual* configuration, encoder start/stop, RTSP/HTTP connections and disconnections, network changes, every recovery attempt and its outcome, errors. Passwords are never logged.
* Stored in the app's private storage (about 512 KB rotating); nothing is uploaded.

## Known limitations

* **Android version**: requires Android 7.0 (API 24) or later.
* **One microphone input at a time**: while monitoring runs, other apps may be unable to use the microphone (and Android may silence this app if they win). "Test inputs" needs monitoring stopped.
* **Stereo**: most phones have one usable microphone. The app only offers left/right/both for inputs it has *tested* delivering two channels, and labels inputs whose "stereo" is duplicated or has a silent channel.
* **Mono Opus over RTSP appears as 1 channel** to ffmpeg/ffprobe (this deviates from RFC 7587, which mandates stereo in the rtpmap and relies on fmtp parameters to signal mono; ffmpeg/ffprobe ignore those parameters and use the rtpmap channel count instead). If a strict player, recorder or server rejects the stream, turn on *Strict RFC 7587 channel count for Opus* in Settings (off by default): the stream is then advertised as 2-channel, which complies with the RFC but makes ffmpeg/ffprobe report mono as stereo.
* **No TLS**: audio and the web interface are unencrypted; Digest authentication protects only the password. Use on a trusted LAN. Never forward these ports to the internet.
* **Gain is software only**; there is no hardware microphone gain control available to apps.
* **No resampling**: a sample rate the device does not open natively is not offered.
* **Remote stop**: the HTTP API can pause/resume streaming but cannot stop the service itself (by design).
* **Release signing**: the shipped release APK is signed with a locally generated key (see README); updates must be signed with the same key. Replace it with your own key for anything you distribute.
