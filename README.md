<p align="center">
  <img src="assets/stream_logo.svg" width="128" height="128" alt="Stream Logo" />
</p>

<h1 align="center">Stream — Android &amp; Android TV Media Platform</h1>

<p align="center">
  A Kotlin &amp; Jetpack Compose media application featuring a <strong>Liquid Glass UI</strong>, <strong>Media3 (ExoPlayer)</strong> up to <strong>4K</strong>, a <strong>12× Multi-Connection Offline Downloader</strong> with full-season queuing, and <strong>Chromecast / Google TV Relay</strong>.
</p>

<p align="center">
  <img src="https://github.com/user-attachments/assets/0b666769-9f37-43c6-9774-5b9d134ce9ac" width="900" alt="Stream Showcase Hero" />
</p>

---

## Key Features

### Liquid Glass UI & Dual Phone / Android TV Support
* **Frosted Glass Design System (`LiquidGlass`, `AppTheme`):** Deep OLED background (`#050508`), crimson accent gradients (`#FF2438` → `#E50914`), translucent layered glass surfaces with specular 1px borders, and spring-physics press animations.
* **Custom Brand Identity:** Extruded 3D keycap **Z** adaptive launcher & splash icon (`stream_logo.svg`), custom vector `ToriiIcon` for Anime navigation, and an Android TV Leanback launcher banner (`tv_banner.png`).
* **Android TV & Phone Adaptive UX:** Full D-pad navigation with persistent focus memory (`TvFocusMemory`), TV hero carousel, horizontal poster rows, and mobile bottom-bar / edge-to-edge touch layouts.

### 12× Multi-Connection IDM-Style Offline Downloader
* **12-Connection Parallel Pipeline (`DownloadEngine`):** Accelerates both ranged MP4 files and HLS (`.m3u8`) segment pipelines over **12 concurrent HTTP/1.1 sockets** (`OkHttp` `ConnectionPool`), IPv4-first DNS caching, AES-128 decryption, and fake-PNG header stripping.
* **Pre-Download Quality & Size Probing:** Scans working sources and estimates/reads file sizes per quality tier (`2160p 4K`, `1604p 4K`, `1080p`, `720p`, `480p`) before you download.
* **Full-Season Queue:** Download an entire TV or Anime season in one tap — after picking a server & quality for Episode 1, Episodes `2..N` automatically resolve and match the selected resolution.
* **Lock-Screen Background Service (`DownloadForegroundService`):** Android `dataSync` foreground service holding a `PARTIAL_WAKE_LOCK` and high-performance `WifiLock` with live progress notifications so downloads stay fast when the screen locks.
* **Seekable Offline VOD Storage & Two-Tab Hub (`DownloadUi`):** Stores HLS downloads as local VOD `playlist.m3u8` packages for instant exact duration & scrubbing, organized into **Movies & TV** and **Anime** poster grids with inside title/episode views.

### Custom Compose Media3 Player & Chromecast Relay
* **Native Compose Controls (`PlayerScreen`, `PlayerEngine`):** Responsive single-tap show/hide, double-tap left/right `±10s` seek, draggable seekbar (`Slider`), episode prev/next switching, and Fit/Crop/Stretch aspect-ratio cycling.
* **Dynamic Track Quality Inspector:** Reads live `ExoPlayer` video tracks (`C.TRACK_TYPE_VIDEO`) to surface real stream resolutions (`4K (2160p)`, `4K (1604p)`, `1080p`, `720p`, `Auto`) and active playback tier.
* **Smart Subtitles & Skip Segments:** English-first external subtitle aggregation (`Wyzie` + `SubDL`), content verification (`SubtitleVerifier`), offline `.srt`/`.vtt` playback, and automated intro/outro skip prompts.
* **Local Cast Relay (`CastController`, `CastRelay`):** Built-in Chromecast / Google TV device picker and local HTTP relay supporting `ACCESS_LOCAL_NETWORK`.

### Metadata, Sync & Discovery
* **Unified TMDB + AniList / MAL Bridging (`DataEngine`, `IdBridge`):** Synchronizes TMDB Watchlist, AniList Watching/Planning lists, Continue Watching resume positions, cast/company filmographies, trailers, recommendations, and genre filters.
* **Declarative Provider Architecture:** Clean separation between domain contracts (`DomainModels`), resolution state machine (`ResolveStreamUseCase` / `ServerFailoverUseCase`), and UI layers. *(Note: live third-party provider endpoints are omitted in this public showcase branch.)*

---

## Architecture & Tech Stack

* **Language & UI:** Kotlin, Jetpack Compose, Material 3, Coil
* **Architecture:** Unidirectional Data Flow (StateFlow / Coroutines), Service Locator DI (`ServiceLocator`)
* **Media Playback:** AndroidX Media3 (`media3-exoplayer`, `media3-exoplayer-hls`, `media3-exoplayer-dash`, `media3-ui`)
* **Networking & Background Work:** OkHttp 3 (`Protocol.HTTP_1_1`, multi-socket range/segment workers), Retrofit 2, Gson, Android Foreground Service (`dataSync`)
* **Casting:** Google Cast Framework & `MediaRouter`

```text
app/src/main/java/com/victor/stream/
├── cast/        # CastController, CastRelay local server, CastOptionsProvider
├── core/        # Logger, DebugCapture, error classification
├── data/        # CatalogRepository, PrefsStore, TMDB & AniList sync
├── di/          # ServiceLocator dependency wiring
├── domain/      # MediaItemModel, PlaybackSession, ResolvePlan, UseCases
├── download/    # 12x DownloadManager, HLS/MP4 workers, DownloadForegroundService
├── player/      # PlaybackController, dynamic track qualities, SubDL & SubtitleVerifier
├── providers/   # Declarative provider interfaces & stream cache
├── resolver/    # Headless WebView stream resolution contract
└── ui/          # Compose screens, LiquidGlass, DownloadUi, PlayerScreen, CastUi, TvFocus
```

---

## Android TV Banner & App Screenshots

<p align="center">
  <img src="app/src/main/res/drawable-xhdpi/tv_banner.png" width="320" alt="Stream Android TV Banner" />
</p>

<p align="center">
  <img src="https://github.com/user-attachments/assets/790223e4-be97-43c6-9774-5b9d16cb1f2a" width="720" alt="Stream Mobile Screenshots" />
</p>

---

## Getting Started & Setup

1. **Clone the showcase repository:**
   ```bash
   git clone https://github.com/cristianoashok/Stream-Right.git
   ```

2. **Configure API keys:**
   Copy [`local.properties.example`](local.properties.example) to `local.properties` in the project root and fill in your Android SDK path and API keys:
   ```properties
   sdk.dir=C:\\Users\\YourName\\AppData\\Local\\Android\\Sdk
   TMDB_API_KEY=your_tmdb_api_key
   WYZIE_API_KEY=your_wyzie_key_here
   SUBDL_API_KEY=your_subdl_key_here
   ```

3. **Build & Run:**
   Open the project in **Android Studio**, wait for Gradle sync, and click **Run (▶)** on a Phone or Android TV device/emulator.

---

## License
Built for portfolio and educational demonstration purposes.
