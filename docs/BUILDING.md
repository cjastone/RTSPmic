# Building RTSPmic

Requirements: JDK 17+ (Android Studio's bundled JDK if fine for this purpose), Android SDK with platform 37 and build-tools 36.  Gradle is provided by the wrapper (9.9.3).  The Android Gradle Plugin is 9.5.3 with built-in Kotlin.

## Build commands

```bash
# Windows + Git Bash example: point at Android Studio's JDK and your SDK
export JAVA_HOME="/c/Program Files/Android/Android Studio/jbr"
# local.properties must contain:  sdk.dir=C:/Users/<you>/AppData/Local/Android/Sdk

./gradlew :core:test :app:testDebugUnitTest      # unit + integration tests (ffmpeg on PATH enables the interop tests)
./gradlew :app:assembleDebug                     # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease :app:lintRelease  # app/build/outputs/apk/release/app-release.apk
./gradlew dist                                   # builds both variants and copies them to dist/RTSPmic-debug.apk and dist/RTSPmic-release.apk (no tests)
```

The same commands work on every platform; on Windows outside Git Bash use `gradlew.bat` instead of `./gradlew`. The only machine-specific parts are the JDK (`JAVA_HOME`, or a `java` on `PATH`) and the Android SDK path in `local.properties`.

Gradle downloads its dependencies (Concentus, Kotlin, test libraries) from Google Maven and Maven Central on the first build; after that the build works offline.

## Build hash

Every build embeds a build hash: the first 12 hex characters of a SHA-256 over every file under `app/src` and `core/src` plus the Gradle build scripts, `gradle.properties` and the Gradle wrapper properties, taken in path order with carriage returns removed from text files so Windows and Linux checkouts give the same value (`keystore.properties` and `local.properties` are never included). It is logged at start-up (`Application started (build ...)`), returned as `service.buildHash` by `GET /api/status` and shown as "Build hash" on the web page. Two devices that report the same hash were built from identical sources; the debug and release APKs of one source tree share the hash. Read it from `adb logcat` or `curl http://<phone>:8080/api/status`.

## Signing the release APK

`app/build.gradle.kts` reads `keystore.properties` in the project root (git-ignored).  A local development key was generated for this project:

```bash
keytool -genkeypair -keystore signing/rtspmic-release.jks -alias rtspmic -keyalg RSA -keysize 4096 -validity 9125 -dname "CN=Your Name"
# keystore.properties
storeFile=signing/rtspmic-release.jks
storePassword=...
keyAlias=rtspmic
keyPassword=...
```

Without `keystore.properties` the release build is produced **unsigned** (`app-release-unsigned.apk`) and cannot be installed until you sign it.
Keep the key: updates must use the same signing key.  The generated development key lives in `signing/` and is not meant for public distribution.
