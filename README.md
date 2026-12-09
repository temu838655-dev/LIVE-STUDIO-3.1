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

### Phase 2A — System playback capture (prototype)

- User-consented Android MediaProjection flow in a foreground service.
- Android 10+ AudioPlaybackCapture for eligible `USAGE_MEDIA` playback.
- 48 kHz stereo PCM16 capture with RMS, peak and ring-buffer drop diagnostics.
- Explicit start/stop controls and cleanup when projection is revoked or capture fails.

### Phase 2B — Oboe live mixer foundation (in progress)

- Google Oboe 1.11.2 integrated through Android Prefab and CMake.
- Native C++17 engine with 48 kHz float input/output streams.
- Separate SPSC lock-free ring buffers for microphone frames and interleaved stereo backing-track samples.
- Real-time output callback mixes microphone and backing track with independent atomic gain controls.
- Playback-capture worker converts PCM16 into float and submits it to the native playback ring; the Oboe callback itself performs no JNI calls, allocations or mutex locking.
- Dashboard controls for microphone and backing-track gain.

**Capture restrictions:** Android playback capture only receives audio when the source app allows capture and its audio usage matches the capture policy. Some apps, protected content and device configurations may return silence or deny capture. This implementation does not extract YouTube streams or bypass DRM/capture policy.

**Important:** The Oboe mixer is an initial routing/mixing foundation, not a finished production audio engine. The existing Vocal DSP controls currently apply to the separate Android AudioRecord/AudioTrack monitor prototype; they are not yet inserted into the Oboe callback path. Pitch detection/correction, reverb, delay, recording, WAV/AAC export and end-to-end latency measurement remain incomplete. It does not replace the microphone input of YouTube, TikTok or arbitrary third-party apps.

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
2. Harden Oboe stream lifecycle, device changes and buffer underrun/overrun telemetry.
3. Integrate the existing gate/EQ/compressor/de-esser into the Oboe processing path.
4. Add reverb/delay buses and measure end-to-end latency on real devices.
5. In-app karaoke playback, key transpose and harmony.
6. WAV recording, non-destructive processing, project and preset persistence; AAC export after stable PCM recording.
7. Mini controls, accessibility, device compatibility and release hardening.

## Audio compatibility notes

A connected headset only provides an input when it exposes a microphone endpoint. Bluetooth hands-free routes can have higher latency and lower capture/playback quality than wired or USB audio. The app must report the selected route and measured/estimated behavior rather than promise a universal latency value.
