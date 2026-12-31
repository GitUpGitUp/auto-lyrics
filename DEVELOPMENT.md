# Auto Lyrics — Development Reference

## Terminology

| Term | Meaning |
|---|---|
| **Full lyrics view** (AA) | The scrollable browse-tree list of lyric lines on Android Auto, powered by `onLoadChildren()`. Shows a windowed subset of lines. |
| **Fast-updating screen** / **Now-playing card** (AA) | The Android Auto now-playing card. Displays title, artist, album art, and a subtitle (current lyric) via `MediaMetadataCompat`. Updated every 300ms. |
| **Small fast-updating screen** | The now-playing card when AA is in the *minimized* container (e.g. maps in the larger panel). |
| **Large fast-updating screen** | The now-playing card when it fills the larger AA container. |
| **Performance Mode** (Phone) | A separate full-screen immersive activity with large karaoke text and word pop-out. |
| **Karaoke** | Word-level timestamps (ELRC format). On the phone, the current word is highlighted; on AA, shown via bracket notation `【word】`. |
| **Synced lyrics** | Line-level timestamps (standard LRC). `LyricsStatus.FOUND`. |
| **Plain lyrics** / **Unsynced** | No timestamps. `LyricsStatus.PLAIN_ONLY`. Scrolled proportionally based on song duration. |
| **SyncLRC** | Primary lyrics API: `synclrc.tharuk.pro`. Provides karaoke, synced, and plain lyrics. |
| **LRCLIB** | Fallback lyrics API: `lrclib.net`. Provides synced and plain lyrics. |
| **AA offset** | A separate lyrics delay setting specific to Android Auto, stored as `aa_offset_ms` in SharedPreferences. |
| **Phone sync** | The global lyrics offset applied on the phone, managed by `MediaTracker.offsetMs`. |

## Architecture

```
AutoLyricsApp (Application)
  └─ MediaTracker (singleton) — playback tracking, lyrics fetching, state emission
       ├─ MediaListenerService (NotificationListenerService) — intercepts media notifications
       ├─ SyncLrcClient / LrcLibClient — lyrics API clients
       ├─ LrcParser — LRC/ELRC parsing
       ├─ MetadataCleaner — cleans track metadata for API queries
       ├─ LyricsCache — in-memory + background refresh + queue pre-fetch
       └─ AlbumColorExtractor — Palette API color extraction

  Phone UI
  ├─ MainActivity — main lyrics view, settings, sync tools, AA status & battery opt shortcut
  ├─ PerformanceActivity — foldable-responsive full-screen karaoke view (dynamic auto-fit)
  └─ karaoke/KaraokeActivity — experimental local vocal remover + optional YouTube search/download

  Android Auto
  ├─ CarConnectionObserver — watches Jetpack CarConnection provider & broadcast
  └─ LyricsBrowserService (MediaBrowserServiceCompat)
      ├─ Connection-gated MediaSession — inactive when Android Auto is disconnected
      ├─ Browse tree (onLoadChildren) — stable 2-tab root (Lyrics / Sync) with CONTENT_STYLE hints
      ├─ Karaoke bracket builder — buildKaraokeText()
      └─ Transport controls proxy — forwards to KaraokePlayer or source player
```

## File Map

### Kotlin Sources (`app/src/main/java/com/autolyrics/`)

| File | Purpose |
|---|---|
| `AutoLyricsApp.kt` | Application class. Initializes `MediaTracker` and starts `CarConnectionObserver`. |
| `MainActivity.kt` | Phone UI: lyrics display, font/delay settings, tap-to-sync, AA status, battery opt shortcut, theme colors. |
| `PerformanceActivity.kt` | Foldable-responsive full-screen karaoke mode with dynamic `StaticLayout` auto-fitting and word pop-out. |
| `karaoke/KaraokeModels.kt` | Data classes for local karaoke tracks and YouTube search/download results. |
| `karaoke/VocalRemover.kt` | On-device STFT spectral center-channel vocal suppressor (`MediaExtractor` + `MediaCodec`, WAV output). |
| `karaoke/KaraokeLibrary.kt` | Persistent local karaoke track library under `filesDir/karaoke/`. |
| `karaoke/KaraokePlayer.kt` | Singleton local player with seamless Karaoke ↔ Original audio toggle and `MediaTracker` integration. |
| `karaoke/YouTubeHelper.kt` | Optional YouTube search and audio download helper via `NewPipeExtractor v0.27.1`. |
| `karaoke/KaraokeActivity.kt` | Experimental Karaoke Studio UI. |
| `model/Models.kt` | Data classes: `TrackInfo`, `LyricWord`, `LyricLine`, `AlbumColors`, `LyricsStatus`, `LyricsState`. |
| `media/MediaTracker.kt` | Singleton. Tracks active media session (or local karaoke track), fetches lyrics, manages offset, emits `StateFlow<LyricsState>`. |
| `media/MediaListenerService.kt` | `NotificationListenerService` — detects media sessions. |
| `lyrics/SyncLrcClient.kt` | HTTP client for SyncLRC API (primary source). |
| `lyrics/LrcLibClient.kt` | HTTP client for LRCLIB API (fallback source). |
| `lyrics/LrcParser.kt` | Parses LRC and ELRC format strings into `LyricLine` lists. |
| `lyrics/MetadataCleaner.kt` | Normalizes track/artist strings for API queries. |
| `lyrics/LyricsCache.kt` | In-memory lyrics cache with background refresh and queue pre-fetching. |
| `lyrics/LyricsTranslator.kt` | On-device language detection and translation via ML Kit. |
| `util/AlbumColorExtractor.kt` | Extracts `AlbumColors` from album art bitmaps using AndroidX Palette. |
| `util/AudioSyncHelper.kt` | Audio-based auto-sync using `SpeechRecognizer`. Calculates offset from recognized speech. |
| `auto/CarConnectionObserver.kt` | Observes Android Auto projection / AAOS connection state via `content://androidx.car.app.connection`. |
| `auto/LyricsBrowserService.kt` | Android Auto integration. Connection-gated MediaSession, 2-tab browse tree, karaoke brackets, transport proxy. |

### Resources (`app/src/main/res/`)

| File | Purpose |
|---|---|
| `layout/activity_main.xml` | Phone main UI layout. |
| `layout/activity_performance.xml` | Full-screen foldable-responsive performance mode layout. |
| `layout/activity_karaoke.xml` | Experimental Karaoke Studio UI layout. |
| `xml/automotive_app_desc.xml` | Android Auto app descriptor. |
| `values/themes.xml` | App theme (Material dark, no action bar). |
| `values/colors.xml` | Color resources. |
| `values/strings.xml` | String resources. |
| `drawable/` | Icons, backgrounds, shapes. |

### Key Configuration

| File | Purpose |
|---|---|
| `app/build.gradle.kts` | Dependencies, SDK versions, signing config, version management. |
| `AndroidManifest.xml` | Components, permissions, AA metadata. |
| `.github/workflows/build.yml` | CI: build APK, create GitHub release with versioned filename. |
| `app/signing.p12` | Shared signing keystore (avoids version conflicts across CI runs). |

## Key Constants (`LyricsBrowserService`)

| Constant | Value | Purpose |
|---|---|---|
| `WINDOW_SIZE` | 3 | Number of synced lyric lines in the AA browse tree window. |
| `PLAIN_WINDOW_SIZE` | 4 | Number of unsynced lyric lines in the AA browse tree window. |
| `PAD_WIDTH` | 60 | Character padding for browse tree items (reduces choppiness). |
| `NOTIFY_THROTTLE_MS` | 500ms | Minimum interval between browse tree refreshes. |
| `BROWSE_KARAOKE_WINDOW_MS` | 600ms | Karaoke bracket time window for browse tree items. |
| `SUBTITLE_KARAOKE_WINDOW_MS` | 300ms | Karaoke bracket time window for now-playing subtitle. |
| `SESSION_REFRESH_MS` | 1500ms | Periodic MediaSession playback state refresh interval. |
| `PLAIN_LOOP_DELAY_MS` | 2000ms | Plain lyrics browse tree periodic advance interval. |

## SharedPreferences Keys (`auto_lyrics_prefs`)

| Key | Type | Default | Purpose |
|---|---|---|---|
| `lyrics_font_size` | Int | 16 | Phone lyrics text size (sp). |
| `lyrics_font_family` | String | `sans-serif` | Phone lyrics font family. |
| `aa_karaoke_enabled` | Boolean | true | Toggle karaoke bracket display on AA. |
| `aa_offset_ms` | Long | 0 | Android Auto-specific lyrics delay (ms). |

## Karaoke Bracket Logic (AA)

The bracket display uses **monotonic advancement** to avoid visual jitter:
- Opening bracket `【` is placed at the current word index.
- Closing bracket `】` is placed at the last word within the karaoke window.
- Both `lastKaraokeWordIdx` and `endIdx` only advance forward within the same line.
- `resetKaraokeState()` is called on track change and line change to allow the brackets to start fresh.

## Lyrics Fetch Priority

1. **SyncLRC** (`synclrc.tharuk.pro`) — returns karaoke (ELRC), synced (LRC), or plain text.
2. **LRCLIB** (`lrclib.net`) — fallback, returns synced (LRC) or plain text.
3. Within a response, preference: karaoke > synced > plain.
