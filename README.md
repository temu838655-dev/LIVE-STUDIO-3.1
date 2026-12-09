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
- System-playback capture worker converts PCM16 into float and submits it to the native playback ring; the Oboe callback itself performs no JNI calls, allocations or mutex locking.
- Local audio files can be selected through Android's Storage Access Framework and decoded with MediaExtractor/MediaCodec on a dedicated worker thread.
- Decoder PCM16/PCM_FLOAT output is normalized to PCM16, converted to interleaved stereo 48 kHz by a stateful streaming resampler, then back-pressured into the bounded Oboe playback ring. The resampler flushes its final interpolation tail at end-of-stream.
- Local backing tracks and the Oboe microphone input share the same native mixer; microphone and music gain remain independent, and the granular pitch shifter affects the backing track only.
- Local-track transport supports play, stop, pause and resume. Pause mutes the backing-track bus while keeping the microphone path alive; the decoder worker waits instead of filling the playback ring while paused.
- Multi-file playlist selection feeds a service-owned queue. The next track starts automatically at decoder end-of-stream, and a manual Next command interrupts the current decoder and advances without restarting the shared Oboe mixer or microphone stream. This is sequential queue playback, not yet sample-accurate gapless playback or crossfade.
- Local-track transport reports decoded duration and timestamp-based progress, and supports drag-to-seek. A seek request flushes the MediaCodec decoder and stale Oboe playback-ring samples, resets the resampler, and suppresses pre-target decoded frames; the first seek position is bounded by the codec's closest-sync-frame granularity.
- Local playback runs in a foreground service with media-playback and microphone service types; it requires RECORD_AUDIO permission. Supported decoder layouts are mono/stereo; unsupported formats fail explicitly rather than being silently remapped.
- Dashboard controls for microphone and backing-track gain.
- Native master-output recording tap uses a separate SPSC ring; a dedicated Kotlin worker drains it and writes stereo PCM16 WAV at 48 kHz.
- WAV header sizes are finalized after recording stops; file I/O and float-to-PCM conversion stay off the Oboe callback.
- A lock-free overrun counter reports samples dropped if the bounded recording ring fills, so a recording with gaps is not silently presented as lossless.
- Recordings are stored in the app-specific Music/LiveStudio directory (no broad storage permission required).
- The dashboard includes a recent WAV library with refresh, in-app playback and Android share-sheet export through a scoped FileProvider URI; the app does not expose raw file:// paths to other apps.

**Capture restrictions:** Android playback capture only receives audio when the source app allows capture and its audio usage matches the capture policy. Some apps, protected content and device configurations may return silence or deny capture. This implementation does not extract YouTube streams or bypass DRM/capture policy.

**Important:** The Oboe mixer is an initial routing/mixing foundation, not a finished production audio engine. EQ, gate, compressor, de-esser, echo and reverb are applied to the microphone path in the Oboe callback. WAV master recording, recent-file listing, WAV preview/share, and basic local backing-track play/stop through the Oboe mixer are implemented, but still require device-level listening, long-session and file-integrity tests. Local playback now has timestamp-based duration/progress and decoder-backed seeking; seek accuracy is bounded by source codec sync-frame granularity. Basic sequential playlist queue and next-track transport are implemented; sample-accurate gapless transitions, crossfade, previous-track navigation and queue reordering remain incomplete. Independent backing-track pitch shifting is now wired into the Oboe playback path as an early granular prototype; it is not yet a studio-grade phase-vocoder. AAC export, project persistence and end-to-end latency measurement remain incomplete. It does not replace the microphone input of YouTube, TikTok or arbitrary third-party apps.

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
5. Extend local karaoke transport with sample-accurate gapless transitions, crossfade, previous-track navigation and queue reordering; sequential queue playback, pause/resume, seek and duration/progress are implemented as an initial transport layer.
6. Validate WAV recording and local-track mixing on physical devices; harden recording library/share, overrun reporting and long-session recovery.
7. Refine independent music pitch shifting with higher-quality time-stretching, then add AAC export and project/preset persistence.
8. Add harmony, mini controls, accessibility, device compatibility and release hardening.

## Audio compatibility notes

A connected headset only provides an input when it exposes a microphone endpoint. Bluetooth hands-free routes can have higher latency and lower capture/playback quality than wired or USB audio. The app must report the selected route and measured/estimated behavior rather than promise a universal latency value.


### Phase 2C — Native vocal time effects

- Added fixed-capacity echo and three-line room-reflection buffers to the Oboe microphone DSP path.
- Echo delay is adjustable from 80–600 ms; echo and reverb wet mix are independently adjustable from 0–65%.
- Delay buffers are preallocated with the native mixer; the real-time callback does not allocate memory, acquire locks, log, or call JNI.
- Echo/reverb are applied to the microphone signal only, before the final soft ceiling; backing-track PCM remains independent.
- These effects are starter algorithms and require listening tests across wired headsets, USB audio interfaces, and device-specific audio routes before production tuning.


### Phase 2D — Backing-track pitch-shift prototype

- Added a backing-track-only semitone control from −12 to +12; microphone pitch is not changed.
- The native Oboe callback uses a fixed-memory, dual-delay-head granular shifter with complementary cosine crossfades. The pitch ratio is derived from semitones (`2^(semitones/12)`), so the source playback rate is not simply sped up or slowed down.
- Pitch updates are smoothed in the audio callback; delay storage is preallocated and the callback performs no heap allocation, mutex locking, logging or JNI calls.
- This first implementation trades transient smearing and a short grain-window latency for low CPU cost. Extreme shifts may sound less transparent than a phase-vocoder or high-quality commercial time-stretch engine. It requires listening, latency-alignment and artifact tests on physical devices before production use.
