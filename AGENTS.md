# AGENTS.md — Auto Lyrics

This file tracks architecture, conventions, Android Auto invariants, build/CI details, and feature status for AI coding agents and contributors working on **Auto Lyrics**.

## Project Overview

Auto Lyrics is an Android companion app that displays real-time synced and karaoke (word-level ELRC) lyrics for whatever music is playing on the phone, both on-device and on Android Auto. It also includes an experimental Karaoke Studio for creating instrumental (vocal-reduced) versions of local audio files (plus an optional YouTube search & audio download tool).

## Architecture

- **`AutoLyricsApp`** (`Application`): Initializes `MediaTracker` and starts `CarConnectionObserver`. Does **not** eagerly start `LyricsBrowserService`.
- **`media/MediaListenerService`** (`NotificationListenerService`): Watches active `MediaController` sessions and forwards the best session to `MediaTracker`.
- **`media/MediaTracker`** (singleton): Manages playback tracking, position interpolation, offset, album art color extraction, lyrics fetching (SyncLRC → LRCLIB fallback), caching (`LyricsCache`), ML Kit translation (`LyricsTranslator`), and emits `StateFlow<LyricsState>`. Also supports **local karaoke mode** (`startLocalTrack` / `updateLocalPlayback` / `updateLocalTrackMetadata` / `stopLocalTrack`) without letting external media sessions clobber active karaoke playback.
- **`auto/CarConnectionObserver`** (singleton): Observes Android Auto projection / AAOS connection state via the Jetpack `CarConnection` content provider (`content://androidx.car.app.connection`) and `androidx.car.app.connection.action.CAR_CONNECTION_UPDATED` broadcast without pulling in `androidx.car.app` (avoiding manifest merger conflicts).
- **`auto/LyricsBrowserService`** (`MediaBrowserServiceCompat`): Android Auto integration. Exposes a stable two-tab browse tree (`Lyrics` and `Sync`), updates `MediaMetadataCompat` / `PlaybackStateCompat` while connected to Android Auto, builds monotonic karaoke brackets (`【word】`), and proxies transport controls to either `KaraokePlayer` (when local karaoke is active) or the active external `MediaController`.
- **`MainActivity`**: Phone lyrics view, settings drawer, sync offset tools, tap-to-sync, Android Auto connection status, Samsung/Android battery optimization shortcut, and buttons for Performance Mode and Karaoke Studio.
- **`PerformanceActivity`**: Full-screen immersive karaoke view that maximizes screen space on both folded phones and unfolded foldables (e.g., Galaxy Z Fold 8) using dynamic `StaticLayout` binary-search auto-fitting and layout-change listeners.
- **`karaoke/`** (experimental):
  - `KaraokeModels.kt`: Data models (`KaraokeTrack`, `YouTubeSearchResult`, `DownloadedAudio`).
  - `VocalRemover.kt`: Fast built-in STFT band-limited Mid-Side vocal suppressor (`MediaExtractor` + `MediaCodec`, 2048-pt FFT, 512 hop, Hann OLA, bass preservation + high-air preservation, mono fallback attenuation, writes 16-bit PCM WAV).
  - `AiVocalRemover.kt`: On-device neural vocal separator powered by `onnxruntime-android:1.20.0` with XNNPACK ARM64 acceleration and two selectable downloadable UVR-MDX-NET models: `FAST_KARAOKE` (`UVR_MDXNET_KARA.onnx`, ~30 MB, `dim_f=2048`, `outputsVocals=true`, `compensate=1.035`) and `HQ_INSTRUMENTAL` (`UVR-MDX-NET-Inst_HQ_3.onnx`, ~67 MB, `dim_f=3072`, `outputsVocals=false`, `compensate=1.022`). Both use `n_fft=6144` mixed-radix 3×2048 FFT, `hop=1024`, `dim_t=256`, and linear resampling to 44.1 kHz.
  - `KaraokeLibrary.kt`: Persistent local library under `filesDir/karaoke/` (`originals/`, `processed/`, `tracks.json`).
  - `KaraokePlayer.kt`: Singleton `MediaPlayer` with audio focus, seamless Karaoke ↔ Original mode toggle at the same position, and `MediaTracker` local mode integration.
  - `YouTubeHelper.kt`: Extra/optional search and audio download powered by `NewPipeExtractor v0.27.1` with an `OkHttpDownloader`.
  - `KaraokeActivity.kt` + `res/layout/activity_karaoke.xml`: UI for picking local files, tuning removal strength, optional YouTube search/download, playing/toggling tracks, editing metadata for lyrics matching, and launching Performance Mode.

## Build & CI

- **Gradle**: `8.4`
- **AGP**: `8.2.2`
- **Kotlin**: `1.9.22`
- **JDK**: `17`
- **SDK**: `compileSdk = 34`, `minSdk = 26`, `targetSdk = 34`
- **Core library desugaring**: `com.android.tools:desugar_jdk_libs_nio:2.0.4` (required by `NewPipeExtractor` on `minSdk 26`; do **not** bump to `2.1.x` while on AGP 8.2.2).
- **NewPipeExtractor**: `com.github.TeamNewPipe:NewPipeExtractor:v0.27.1` via JitPack. Do **not** bump to `v0.27.2+` without upgrading Kotlin first (`v0.27.2+` depends on `kotlin-stdlib:2.5.0`, incompatible with Kotlin `1.9.22`).
- **Signing**: Shared keystore at `app/signing.p12` (configured in `app/build.gradle.kts` under `debug` signing config and reused for `release` builds).
- **CI**: `.github/workflows/build.yml` builds `gradle assembleDebug` on pushes to `main`, PRs to `main`, and tags `v*`, renaming the APK to `auto-lyrics-<versionName>.apk`. Tags matching `v*` create a GitHub Release automatically.
- **Versioning**: Always bump `versionCode` and `versionName` in `app/build.gradle.kts` when cutting a release.

## Git Workflow

- Always make changes on a feature branch (never commit directly to `main`).
- Open/test changes on the branch and merge into `main` only after verification confirms everything is good.
- Tag releases as `vX.Y.Z` on `main` to trigger GitHub Release APK builds.

## Android Auto Invariants & Rules

1. **Never activate `MediaSessionCompat` when not connected to Android Auto**:
   - `AutoLyricsApp` must **never** call `startService(LyricsBrowserService)`.
   - There must be **no** `BootReceiver` starting `LyricsBrowserService` on boot/update.
   - `LyricsBrowserService` initializes `mediaSession.isActive = false` and only activates it when `isAndroidAutoActive()` (`carConnectionObserver.isCarConnected.value || aaClientConnected`) is true.
   - When Android Auto disconnects, immediately clear metadata, set `STATE_NONE`, and set `mediaSession.isActive = false`.
2. **Reject non-car and resumption clients in `onGetRoot()`**:
   - Always return `null` when `rootHints` has `BrowserRoot.EXTRA_RECENT == true` (prevents phone Quick Settings media resumption from resurrecting Auto Lyrics).
   - Always return `null` for non-car clients when `isCarConnected` is false.
   - Set `sessionToken` synchronously in `onCreate()`.
3. **Prevent "Not available while driving" & launcher disappearance**:
   - Keep `ROOT_ID` strictly composed of 2 stable `FLAG_BROWSABLE` tabs: `Lyrics` (`lyrics_tab`) and `Sync` (`sync_menu`).
   - Never mix `FLAG_PLAYABLE` and `FLAG_BROWSABLE` items at `ROOT_ID`.
   - Never spam `notifyChildrenChanged(ROOT_ID)` while driving — notify `LYRICS_TAB_ID` and `SYNC_MENU_ID` instead.
   - Return `CONTENT_STYLE_SUPPORTED = true` and list hints (`1`) in `BrowserRoot` extras.
   - Keep `<queries>` declarations for `androidx.car.app.connection` and `com.google.android.projection.gearhead` in `AndroidManifest.xml`.
   - Provide an easy shortcut in settings to disable battery optimization so Samsung One UI does not put Auto Lyrics into Deep Sleep (which hides it from the Android Auto launcher).
4. **Sideloaded APKs**:
   - Users must enable Android Auto Developer Mode → "Unknown sources" so sideloaded builds appear in the car launcher.

## Feature Tracker & Roadmap

### Completed
- Real-time synced lyrics (SyncLRC primary, LRCLIB fallback) with in-memory/disk cache & queue pre-fetching.
- Word-level karaoke highlighting on phone and monotonic `【word】` brackets on Android Auto.
- On-device ML Kit language detection & lyrics translation.
- Dynamic album art color theming.
- Tap-to-sync, phone offset, and separate Android Auto offset (`aa_offset_ms`).
- Android Auto connection-only `MediaSessionCompat` activation + distraction-optimized 2-tab browse tree.
- Fold 8 / foldable-aware full-screen Performance Mode with dynamic `StaticLayout` auto-fitting and 5-line context on large canvases.
- Battery optimization exemption shortcut + live AA status indicator in settings.

### Experimental
- **Karaoke Studio** (`karaoke/`): Three selectable on-device vocal removal engines — **AI Fast** (`UVR_MDXNET_KARA.onnx`, ~30 MB, XNNPACK), **AI HQ** (`UVR-MDX-NET-Inst_HQ_3.onnx`, ~67 MB, XNNPACK), and **Fast DSP** (`VocalRemover.kt` band-limited Mid-Side STFT suppressor) — with smoothed ETA progress estimates, persistent library, seamless Karaoke ↔ Original toggle, metadata editing for lyrics lookup, and Performance Mode launch (`PLAIN_ONLY` lyrics display "No karaoke available").
- **YouTube Search & Audio Download (Extra)**: Optional collapsible section inside Karaoke Studio using `NewPipeExtractor v0.27.1` to search and download audio directly into the vocal remover pipeline.

### Future Ideas
- Optional alternative/smaller quantized ONNX models or multi-stem (vocals/drums/bass) export.
- Automatic local-file album art extraction & display in Performance Mode / Karaoke Studio.
- Export/share processed karaoke WAV/M4A files to device Music folder.
- Configurable word pop-out scale and theme options in Performance Mode.
