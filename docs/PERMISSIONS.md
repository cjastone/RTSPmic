# Permissions, special settings and Android-version behaviour

## 1. What the app requests

The permission list below is taken from the **built release APK** (`aapt2 dump permissions app-release.apk`), not just from the source manifest.
No library adds permissions: the app has no AndroidX or other Android libraries (the only runtime dependency, Concentus, is plain Java).

| Permission | Type | Mandatory? | Why it is in the manifest |
|---|---|---|---|
| `RECORD_AUDIO` | Runtime (dangerous) | **Yes** | Microphone capture. Requested when you first press **Start**, never at launch. |
| `INTERNET` | Normal (install time) | **Yes** | The RTSP and HTTP servers open listening sockets. The app never makes outgoing connections. |
| `ACCESS_NETWORK_STATE` | Normal | Yes (recovery) | `ConnectivityManager` callbacks tell the app when Wi-Fi drops, returns or changes address. |
| `ACCESS_WIFI_STATE` | Normal, **Android 7-9 only** (`maxSdkVersion=28`) | No | Reads the Wi-Fi signal strength for the web UI's phone status. Android 10+ gives it without a permission, so it is not declared there. |
| `WAKE_LOCK` | Normal | Used only if *Keep device awake* is on | CPU wake lock + Wi-Fi lock so audio is not suspended with the screen off. |
| `FOREGROUND_SERVICE` | Normal (Android 9+) | Yes | Required to run the monitoring foreground service. |
| `FOREGROUND_SERVICE_MICROPHONE` | Normal (Android 14+) | Yes | Required for a foreground service of type `microphone`. |
| `POST_NOTIFICATIONS` | Runtime (Android 13+ only) | **No** | Lets the status notification be shown. Asked once, at first Start. Monitoring works if refused. |
| `RECEIVE_BOOT_COMPLETED` | Normal | Used only if *Start after reboot* is on | Resume after a restart. |

Deliberately **not** requested: location (fine/coarse), Bluetooth, camera, contacts, calendar, phone state, any storage permission,
`MANAGE_EXTERNAL_STORAGE`, `WRITE_SETTINGS`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, notification-listener access, overlay/`SYSTEM_ALERT_WINDOW`.

How the app avoids permissions it might seem to need:

* **Wi-Fi address**: read from `java.net.NetworkInterface`, so neither `ACCESS_WIFI_STATE` nor location (which Android ties to the Wi-Fi name) is needed for it. The Wi-Fi name is never read.
* **Battery-optimisation shortcut**: opens Android's own settings list (`ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`); the one-tap request dialog would need `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, which Google Play forbids for most apps and which would be an intrusive default here.
* **Log export**: uses the system file-picker (`ACTION_CREATE_DOCUMENT`) or the share sheet, so no storage permission.
* **Credentials**: Android Keystore, no permission.

### Exported components (release build)

| Component | Exported | Reason |
|---|---|---|
| `MainActivity` | yes | Launcher entry. |
| `BootReceiver` | yes | The system must be able to deliver `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` (only those two actions are filtered). |
| `MonitoringService`, other activities | **no** | No other app may start or bind the microphone service. |

---

## 2. Plain-English explanations

The same text is shown in the app under **Permissions** (it adapts to the Android version it is running on).

**Microphone access** – *Allows the app to capture audio from your phone's microphone. Without this permission, audio streaming cannot operate.*
Runtime permission, mandatory. You can take it away in system settings at any time: Android then closes the app, and the service restarts into an "error: microphone permission is missing" state (it does not keep retrying); granting it again resumes monitoring. If you press *Don't allow* twice Android stops asking; the app then explains how to enable it in Settings.

**Notifications (Android 13+)** – *Allows the status notification to be shown.* Optional. Android requires a foreground service to have a notification,
but on Android 13+ the user may hide it; monitoring continues either way.

**Keep device awake** – *Helps prevent Android from suspending audio streaming while the screen is off. This may increase power consumption.*
A setting in this app (on by default, explained on first Start; turn off in Settings > Operation). It uses a CPU wake lock and a Wi-Fi lock.

**Start after reboot** – *Allows the app to attempt to resume monitoring after your phone restarts. Android may still require the app to be opened or the service to be started manually.*
Off by default. See the table below.

**Battery optimisation** – *Android may restrict background activity to save battery. Excluding this app from battery optimisation can improve reliability during continuous operation.*
A system setting, optional, never requested automatically. The app shows whether it is excluded and opens the right Android screen.

Nothing optional guarantees uninterrupted operation: see section 4.

---

## 3. Android version matrix

Legend: **✔ verified** = tested on Android 17 (API 37). **documented** = based on Android's published rules, not tested on that version.

| Topic | Android 7 (API 24) | Android 8 (API 26) | Android 10 (API 29) | Android 12 (API 31) | Android 13 (API 33) | Android 14 (API 34) | Android 15+ (API 35+) |
|---|---|---|---|---|---|---|---|
| Microphone permission | Runtime pop-up (Android 6+) | same | same; mic only while app visible or foreground service runs | same; "only this time" option arrives with Android 11 | same | same; microphone foreground service may only be *started* while the app is visible (or via specific exemptions) | same ✔ |
| Foreground service | Plain `startService` works; notification makes it much less likely to be killed | `startForegroundService` + `startForeground` within 5 s required; background services are stopped | same; type not yet required | Cannot start a foreground service from the background except via exemptions (boot is one) | same | Needs `foregroundServiceType="microphone"` and `FOREGROUND_SERVICE_MICROPHONE` | same ✔ (service starts, runs and is stopped correctly) |
| `startForeground` service type argument | not available | not available | exists, but the *microphone* constant only exists from API 30, so **no type is passed on API 24-29** | passed | passed | passed | passed ✔ |
| Notification permission | not needed (can be switched off in settings) | not needed; **channels** required (created by the app) | same | same | **runtime permission** (requested once) | same | same ✔ |
| Start after reboot (`BOOT_COMPLETED`) | works once the phone has been unlocked once (credential-encrypted storage) | `startForegroundService` allowed from the broadcast | same | allowed | allowed | **Android blocks starting a microphone service from `BOOT_COMPLETED`** (documented) | same restriction, **✔ observed on API 37** |
| What the app does after reboot | starts the service | starts the service | starts the service | starts the service | starts the service | Try to start; on refusal post a **"Tap to resume monitoring"** notification (needs notification permission) and show a banner in the app | same. **✔ Observed on API 37**: Android threw `ForegroundServiceStartNotAllowedException: FGS type microphone not allowed to start from BOOT_COMPLETED`; the app handled it without crashing (whether the notice itself displayed was not inspected) |
| Battery / Doze | Doze exists; foreground services are largely exempt | same | same | App standby buckets also apply | same | same | same |
| Permission auto-reset for unused apps | not present | not present | not present | Android 11+: permissions of apps unused for months are removed unless disabled for the app | same | same | same |

"documented" cells for API 24-33 are based on Android's published behaviour and on the code paths the app takes (guarded by `Build.VERSION.SDK_INT`); not tested on those versions. Treat API 24 compatibility as **designed for and compiled against, not physically verified**.

Microphone foreground-service-type constant is passed from API 30 only.

---

## 4. Limits no app can overcome

Do not rely on any of these being "fixed" by a setting:

* **Force-stop** (Settings > Apps > Force stop, or a task killer): the app and its service stop and nothing restarts them until the app is opened.
* **Permission revoked**: Android kills the process. The app comes back into an error state and waits; it cannot grant itself the permission again.
* **Manufacturer battery managers** (Samsung "sleeping apps"/"Device care", Xiaomi MIUI, Huawei, OnePlus, Oppo, Vivo...) can stop apps that Android itself would leave alone.
  On a Samsung phone add RTSPmic to *Settings > Battery > Background usage limits > Never sleeping apps*. See <https://dontkillmyapp.com>.
* **Android 14+ and boot**: the microphone cannot be started by the app after a reboot. A tap on a notification is needed.
* **Another app using the microphone** (call, voice assistant, recorder): capture may be silenced or interrupted. The app detects 10 s of digital silence, restarts capture with backoff and reports `recovering`.
* **Unlock requirement** on Android 7-11 devices with file-based encryption: the app's storage is unavailable until the first unlock after boot, so resume-after-reboot waits for that.
* **Screen off Wi-Fi power saving**: the Wi-Fi lock is requested, but newer Android versions may ignore it with the screen off; some routers/phones still drop idle Wi-Fi.

---

## 5. Pre-release permission audit checklist

| Check | Result |
|---|---|
| Inspect merged manifest / built APK for all permissions (including from libraries) | Done: exactly the ones above in both debug and release APKs (`aapt2 dump permissions`). |
| Remove unnecessary permissions | Done: the idea of `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` were designed out. |
| Verify actual runtime requests | Microphone: tested on API 37 via `pm grant/revoke` (grant, revoke while running, re-grant). Dialog-driven flow in the UI: not tested. |
| Optional permission denied | Notifications: code path implemented (service runs; notice cannot display); not tested with notifications denied. |
| Operation without location, Bluetooth, storage | Yes: none are declared; the whole app ran on the emulator without them. |
| Release manifest exported components | Verified (section 1). |
