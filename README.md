# LIVE STUDIO 3.1

Android mini vocal studio combining live voice processing, karaoke playback and multitrack-style recording workflows.

**Android app display name:** LIVE STUDIO 3.1

## Product direction

- **Live Voice:** low-latency microphone monitoring and supported audio routing. Android does not allow a normal app to inject processed microphone audio into every other app; compatibility depends on the device, audio route and target app.
- **Karaoke Studio:** in-app backing-track playback with vocal processing under the app's audio-session control.
- **Professional Recording:** projects, vocal presets, recording and export.

## Current implementation status

### Phase 1 — Android foundation (implemented)

- Android application scaffold using Kotlin and Jetpack Compose.
- Dark studio dashboard.
- Runtime microphone permission flow.
- Audio input/output device enumeration using Android AudioManager.
- Device hot-plug callbacks.
- In-app microphone monitor prototype using Android `AudioRecord` and `AudioTrack` at 48 kHz mono PCM.
- Optional platform Acoustic Echo Canceler and Noise Suppressor when available.
- Audio focus handling and restoration of the previous communication audio mode when monitoring stops.
- GitHub Actions debug build, unit-test and lint workflow.

### Phase 2 — Audio monitor prototype (in progress)

- Start/stop microphone monitoring from the dashboard.
- Live monitor state and microphone permission handling.
- Headphone safety guidance to reduce acoustic feedback.
- Lifecycle-safe shutdown and cleanup of audio resources.

### Phase 2A — System playback capture diagnostic (prototype)

- User-consented Android MediaProjection flow.
- Foreground service declared with the mediaProjection service type.
- Android 10+ AudioPlaybackCapture for eligible `USAGE_MEDIA` playback.
- 48 kHz stereo PCM16 capture and RMS/peak signal diagnostics in the dashboard.
- Explicit start/stop controls and cleanup when projection is revoked.

**Capture restrictions:** Android playback capture only receives audio when the source app allows capture and its audio usage matches the capture policy. Some apps, protected content and device configurations may return silence or deny capture. This prototype only measures PCM level; it does not yet route captured samples into Oboe, mix them with the microphone, or record them. It does not extract YouTube streams or bypass DRM/capture policy.

**Important:** This is an in-app monitoring prototype, not yet a production low-latency DSP engine. It does not replace the microphone input of YouTube, TikTok or arbitrary third-party apps. Auto-Tune, pitch detection, EQ, reverb, karaoke playback and recording are not marked complete yet.

## Technical baseline

- Application label: `LIVE STUDIO 3.1`
- Package: `com.huydayy.livestudio`
- Minimum Android: API 26 (Android 8.0)
- Compile / target SDK: 35
- Kotlin + Jetpack Compose
- Java 17
- Android Gradle Plugin 8.7.3
- Gradle 8.9

## Build in GitHub Actions

The workflow is located at `.github/workflows/android-ci.yml`. It builds a debug APK, runs unit tests and Android lint, then uploads the APK as an Actions artifact.

## Planned engineering phases

1. Complete audio device discovery and routing diagnostics.
2. Connect system playback PCM and microphone input to a lock-free Oboe mixer; measure end-to-end latency.
3. DSP plugin chain: gate, EQ, compressor, de-esser, reverb and delay.
4. Pitch detection and pitch correction with formant-aware processing.
5. In-app karaoke playback, key transpose and harmony.
6. Recording, non-destructive processing, project and preset persistence.
7. Mini controls, accessibility, device compatibility and release hardening.

## Audio compatibility notes

A connected headset only provides an input when it exposes a microphone endpoint. Bluetooth hands-free routes can have higher latency and lower capture/playback quality than wired or USB audio. The app must report the selected route and measured/estimated behavior rather than promise a universal latency value.
