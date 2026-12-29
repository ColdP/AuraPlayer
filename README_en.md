<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="Aura Player Icon" width="128">
</p>

<h1 align="center"><strong>Aura Player</strong></h1>

<p align="center">An open-source Android player for offline music, NetEase Cloud Music, and QQ Music.</p>

<p align="center">
  <a href="README.md">简体中文</a> |
  <strong>English</strong> |
  <a href="README_ja.md">日本語</a>
</p>

<p align="center">
  <a href="https://coldp.github.io/Aura.Player/">Official website</a> |
  <a href="https://github.com/ColdP/AuraPlayer/releases">Releases</a> |
  <a href="https://t.me/AuraPlayer39">Telegram group</a> |
  <a href="https://qm.qq.com/q/swThZQLJi8">QQ group: 2157080278</a>
</p>

<p align="center">
  <img src="https://img.shields.io/github/v/release/ColdP/AuraPlayer?style=flat-square" alt="Release">
  <img src="https://img.shields.io/badge/Platform-Android-green?style=flat-square&logo=android" alt="Platform">
  <img src="https://img.shields.io/badge/minSdk-33-blue?style=flat-square" alt="Minimum SDK">
  <img src="https://img.shields.io/badge/targetSdk-37-blue?style=flat-square" alt="Target SDK">
  <img src="https://img.shields.io/badge/License-AGPL--3.0--or--later-yellow?style=flat-square" alt="License">
</p>

## Overview

Aura Player (`btm.m.auraplayer`) is a music player for Android 13 (API 33) and above. It uses MIUIX components, glass materials from Backdrop, Mochi Compose, and SoftGlass 1.0.0, and the Media3 audio engine.

See `versionName` in [app/build.gradle.kts](app/build.gradle.kts) for the source version. APK downloads and release notes are available on [GitHub Releases](https://github.com/ColdP/AuraPlayer/releases).

Earlier changes are documented in the [1.0.3 release notes](RELEASE_NOTES_1.0.3.md), [1.0.2 release notes](RELEASE_NOTES_1.0.2.md), [1.0.1 release notes](RELEASE_NOTES_1.0.1.md), and [1.0.0 release notes](RELEASE_NOTES_1.0.0.md) (Simplified Chinese).

## Features

### Local Library and Home

- MediaStore local music scanning and permission handling with Songs, **Folder tree browsing**, Local Playlists, smart playlists (Never played, This week, High play count), Albums, Artists, Favorites, and Playback History. **Cold-start snapshots** persist local libraries, cloud home feeds, and cover visual caches for faster startup rendering.
- The local home shows artwork from your library, your song count, and a shuffle button. Open listening history, recent additions, most played songs, and favorites from the shortcuts, refresh the local song selection in **Rediscover your music**, or swipe through albums and artists.
- Customizable Home banner supporting image, video, and Motion Photo playback and export, with banner theme color extraction and overview overlay.
- Folder blacklist/whitelist, filename block rules & blocked songs management, minimum-duration filter, manual audio file import via Android SAF (up to 20 files at once), full or folder-scoped scanning, persistent sorting, pull-to-refresh, and categorized search. **Settings → Scan → Complete song tags** finds local tracks missing artwork or main tags, matches them online, and fills only the blank fields. **Library health & cleanup** scans for duplicate tracks (recommending the highest-quality copy to keep), low-bitrate files, missing tags, and abnormal audio, with batch blocking.
- Adaptive responsive layout: compact track rows with `44dp` covers, freeform/multi-window and landscape split-pane Now Playing scaling, multi-column grids on large screens, and preserved system font scaling.
- **Song management and search** support selecting multiple tracks to add them to the queue or a playlist, plus a fast-scroll index. The song menu can share a local file or a cloud song link. Set the default search source, category, local matching rules, and search history preferences. Lyric search is enabled by default for your local library, NetEase, and QQ Music. The **Search lyrics** toggle is under **Settings → Search → Content & sources**.
- **Search** expands from the bottom search button and supports predictive back. The title collapses as the list scrolls. The source switcher, Mochi search field that follows the global material, and category chips stay below it in that order. **Settings → Search** lets you restore the search screen and results after viewing a result’s details.
- The **Listening Archive** sidebar on Home shows listening time, an activity heatmap, and top songs and albums across local music, NetEase, and QQ Music. Filter by source and time period, then preview a poster with selectable sections and five resolutions. Save it as a PNG or share it through Android. **Settings → Other** can enable ListenBrainz to submit listens without affecting official NetEase scrobbling, and provides **Backup & restore** to export or restore local playlists, custom DSP presets, lyric bookmarks, listening history, and appearance settings by module (excluding account credentials and API keys).

### Cloud Music (NetEase / QQ Music) and Downloads

- **Official Direct Sign-In and Multi-Account Switching**: Both NetEase Cloud Music (`music.163.com`) and QQ Music (`y.qq.com`) support signing in directly via their official HTTPS login pages by default with no self-hosted backend or manual cookie copying required; session cookies are encrypted via Android Keystore, with multi-account saving, switching, deletion, and per-line cookie inspection/copying for both providers, and active credentials cleared on logout or service URL change.
- **Optional Custom APIs**: Advanced connection settings support connecting to a self-hosted [NeteaseCloudMusicApiEnhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced) server (including SMS verification login, with ready-to-run Node.js and Docker Compose files in `server/`) or [jsososo/QQMusicApi](https://github.com/jsososo/QQMusicApi).
- **Cloud Home and Heartbeat**: Choose Local, NetEase, or QQ Music for Home. Both cloud home pages offer refreshable song recommendations. The QQ Music home starts with Daily 30, a most-saved playlist, and new song picks. Both services share the same chart tabs and card layout. NetEase also offers a Following page and a Heartbeat repeat mode that restores the previous queue and position when turned off. The Heartbeat option can be disabled in NetEase settings.
- **Cloud display and local-only mode** let you choose which services to show and which service to search under Settings → Cloud → General. QQ Music personal playlists appear above recommendations. Turn on **Disable all cloud features** under Settings → Features to hide cloud entries, stop cloud tasks, and remove cloud tracks from the queue.
- **KuGou Music & Aura Workshop**: Includes a built-in **KuGou Music** direct source (QR login, account info, catalog browsing, playback, and downloads). **Aura Workshop** adds plugin support via official/custom repositories or local import for third-party audio sources (Qishui, WebDAV, NAS, Aliyun Drive, Subsonic, HTTP bridge), DSP presets, player themes/scenes, cutout-ring styles, lyric translation presets, language packs, and independently configurable desktop widget plugins.
- **Cloud Browsing and Details**: Both NetEase and QQ Music offer album discovery, categorized charts, song, album, artist and lyrics search, album and artist details, and audio quality selection. QQ Music chart tracks load in pages, and its home sections for charts and album discovery can be reordered or hidden. The NetEase Listen Report supports period swipes and pull-to-refresh. VIP track badges can be toggled in settings.
- After signing in, browse purchased albums and tracks and view account VIP status on either service. Set the default streaming quality separately for each provider. NetEase **Music Cloud Drive** lets you browse uploaded tracks and upload local audio.
- **NetEase and QQ Music downloads** save tracks in an audio quality available to your account under `Music/Aura Player`. WorkManager decodes NCM files as needed and embeds tags and artwork in FLAC, MP3, OGG, and M4A files in the background.
- **Cache and data usage settings** are under Settings → Cloud → General → Traffic & cache. Inspect and clear caches by category, set cellular streaming quality, and limit animated artwork to Wi-Fi. The cloud playback audio cache defaults to 2 GiB and can be set from 512 MiB to 8 GiB. The image disk cache, local cover thumbnail cache, and cloud metadata cache are capped at 256 MiB, 128 MiB, and 32 MiB respectively.

### Now Playing, Lyrics, and Lyric Sharing

- **Media3 Playback and Gestures**: Background playback with media notifications, 0.5–3x playback speed, volume controls, blurred drag-to-reorder queue, horizontal swipe track switching, mini-player to full-screen continuous morphing, swipe-down collapse, and predictive back. The sleep timer can stop playback after a delay or at the end of the current song, album, or queue.
- **Home screen widgets** include `2×1`, `2×2`, `4×1`, `4×2`, `4×3`, and `4×4` player widgets and a `4×4` cover widget. Customize colors, backgrounds, progress bars, and playback controls with a live preview. Xiaomi widget updates are supported. Enable a widget plugin in Aura Workshop and add it from the plugin details. Each instance can use a different plugin.
- The **cutout ring indicator** can show song progress, volume, audio level, or the sleep timer around the front camera cutout, with an optional overlay outside the app and automatic hiding in landscape.
- **Player Appearance and Cover Themes**: Aurora, Blurred Aurora, Blur, Solid Color, Full-Screen, Material, and One themes; snow and rain effects; glow progress bars (`Hyper` / `One`); **Square / 3D Coverflow / Tiled cover wall** themes (landscape auto-Coverflow option, adjustable center-hold duration in Tiled mode, and model-free gyroscope 3D tilt parallax with sensitivity sliders); Immersive Cover (bottom feather mask and screen-corner collapse morphing); **Apple Music animated artwork & artist visuals** (motion covers on Now Playing/albums/artists, high-res artist portraits, and artist wordmark logos); 8 cover transitions; keep-screen-on in lyrics mode; and auto-hiding immersive controls.
- **12 Stylized Lyric Themes, Live Weather & 3D Tokyo Cityscape**: Reworked AGSL shader backgrounds plus a Cel-Shaded **3D Tokyo** theme with seamless **City Walk** auto-transitions across Shibuya Crossing, Tokyo Tower, Shinjuku Neon Street, Asakusa Nakamise, and Odaiba Rainbow Bay with 6 time-of-day presets or system-time sync. Now Playing supports manual, scheduled, and **live weather effects** (Open-Meteo city search, location/coordinates, and custom HTTPS endpoints) with refined sky lighting, rain films, and droplet contact effects on controls and cover art.
- **HDR Covers, Ambient Soundscape & Aura Beat Lab**: Includes an **HDR cover database** and **HDR highlights**, plus expanded poster customization and Android 14+ **Ultra HDR JPEG** export. Adds a pure-Kotlin real-time **Ambient Soundscape** mixer (vinyl, rain, hearth, and ocean layers with presets), per-track **A-B Loop**, and **Aura Beat Lab** (4-lane spectrum Rhythm Catcher mini-game, 360° BPM Radar, and Daily Music Oracle).
- **Experimental Features**:
  - **Spatial Lyrics**: gyroscope-driven multi-layer 3D depth parallax in lyric view with tilt sensitivity slider.
  - **Spatial Cover**: on-device depth estimation + foreground matting rendered into gyroscope-driven 3D parallax covers with tilt sensitivity slider, **hardware acceleration switch** (Snapdragon 8 Elite+ QNN NPU / GPU support), and **album-scoped cache sharing** (keyed by album title and album artist), cache inspection/full-screen preview, and optional on-demand downloads for the `arm64-v8a` ONNX Runtime / QNN packs and models (kept out of the base APK).
  - **Aura Sing (On-Device Vocal / Instrumental Separation)**: streaming zero-OOM vocal and instrumental stem separation powered by shared `ONNX Runtime 1.31.0`, offering fast lightweight MDX-Net models (`KUIELab B Vocals`, `UVR Inst HQ 4`, `Kim Vocal 2`) alongside `HTDemucs INT8 / FP16` for on-demand download, live Now Playing vocal mix slider and dual-track spectrum visualizer, **hardware acceleration switch** with Snapdragon 8 Elite+ QNN NPU/GPU auto-benchmarking, and multi-select batch WAV / ZIP stem cache export.
  - **Rear Display Mode**: optional secondary rear-screen Now Playing & lyrics display powered by Root or Shizuku (with AMOLED pure black mode, lyric spacing, and screen-awake toggle).
- **Multi-Source & LLM AI Lyrics**: Fetches from NetEase, QQ Music, Kuwo, Kugou, LrcLib, AMLL, and TTML Hub; supports word-by-word timing, translations, pronunciation, duet alignment, edge fade/blur shader, tap-to-seek, 3-second browse focus auto-return, independent main/secondary lyric scaling, a **custom lyric font library**, and built-in **OpenAI-compatible LLM lyric translation** (auto-language skip rules, reasoning/thinking intensity controls, cache size limits, and raw response history inspector). Now Playing’s more sheet can nudge lyric timing for the current song and keep floating lyrics, Lyrics Island, and Bluetooth lyrics in sync. The translation button menu on the lyrics view can enable **AI word-by-word lyrics**: when the current lyrics have no native word timing, Aura first searches for word-timed copies online and then aligns Chinese, Japanese, and English audio on device. The option hides itself when native word-timed lyrics are already available. Before the first sung line, Apple Music-style waiting dots appear.
- **Bluetooth & ColorOS Lyrics**: Publishes synced lyrics as Bluetooth track titles on compatible car stereos and speakers, and routes ColorOS lyric metadata through the media session.
- The **local lyric library** in **Settings → Lyrics** manages LRC and TTML files and supports ZIP import and batch export. You can give matching library entries or lyrics embedded in audio files priority during playback. AI lyric translation supports custom prompts, cache search, and importing translations from files or pasted text.
- **Floating lyrics and Lyrics Island** show synced lyrics outside Aura Player. Toggle the floating overlay from the media notification and customize its position, single- or dual-line layout, and word-by-word highlighting. On HyperOS, Super Island lyrics offers Xiaomi Super Island and Focus Notifications, HyperLyrics Enhanced (via Lyricon Provider), and Android Live Updates. Lyrics Island on other systems uses Android Live Updates. Lyrics can appear in the status bar on Android 16 or later when the system allows it, and in the notification shade otherwise.
- With **Lyric Bookmarks**, long-press lyrics in Now Playing and save the selected lines. In the library, organize bookmarks into folders, add notes, play the corresponding audio snippets, or share customized cards. Import and export backups as JSON. The song menu and lyric reader can copy an entire song’s lyrics in one step.
- **Lyric Share Studio**: 12 classic card templates (Aura Mesh, Cinema, Paper, Polaroid, Vinyl, Swiss, etc.) plus all **12 Now Playing lyric themes** (24 templates total; frameless/pill-free lyric theme layouts) with light/dark mode, fonts, custom backgrounds, film filters, line spacing, corner radius, export quality, and blur-animated time-of-day, landmark, and snow/rain weather dropdowns for the **3D Tokyo** template.

### Audio Effects, Tag Editor, and Updates

- **Built-In DSP & Native C++ Audio Engine**: Includes a native C++ AAudio audio engine (`aura_audio_engine`) with native DSP, high-quality resampling, and time-stretching; 15 built-in presets (Reference, Warmth, Clarity, Deep Bass, etc.), per-band EQ presets, and real-time custom tuning (multi-band EQ, preamp, automatic gain protection, stereo width, low-frequency crossfeed, harmonic coloration, and dynamics compressor) with custom effect visualizers, alongside ReplayGain, stereo balance, TPDF dither, fade-in/out, Always Play, Android native Previous Track behavior (rewind past 3s), skip silence, mono downmix, `0.01x–5x` custom playback speeds, and a dedicated **USB Exclusive Output** settings page (Bit-Perfect pass-through, preferred DAC memory, 20 ms buffer, anti-pop, and live clock/URB telemetry).
- **AuraMix v3 Smart Mixing**: Supports Camelot harmonic key matching, multi-candidate BPM and beat-regularity analysis, vocal-safe outro detection, beat-locked tempo glides, and bar-aligned Bass Swap and Filter-Wash Echo-Out transitions.
- **Local audio formats** include AIFF / AIFF-C, CAF (LPCM or ALAC), and DSF (DSD converted to PCM for playback).
- **Preset Sharing**: Import, export, and share audio presets via Aura JSON files, JSON text, or ZXing QR codes.
- **Local Tag Editor & Audio Info**: Powered by `jaudiotagger` to inspect audio codec, format, sample rate, bit depth, and bitrate, and edit title, artist, album, album artist, release date, year, track number, composer, lyricist, comment, and embedded artwork with system write confirmation. Search multiple online sources, preview results, and select which metadata fields and artwork to apply.
- **In-app updates** let you choose the GitHub or Cloud Drive channel in Settings to check for new versions and find the download link.

### Visual Customization and Localization

- Three interface styles (**Hyper**, **Material**, and **One**) built across MIUIX 0.9.5-rc03, Material 3 Expressive, and OneUI_Kit; light, dark, and system themes, Monet color generation (Classic 2021 / Expressive 2025 specs, Monet curve theming, app-wide Oklab color mode, per-theme player color themes, One UI CIELAB semantic tones, multiple palettes, and custom colors), animated OOBE onboarding cards, and a global **Disable advanced materials** solid-color fallback switch.
- Bottom navigation styles include the HyperOS bottom bar, floating HyperOS, Soft Glass, floating HarmonyOS, Liquid Glass, Material, and One UI. The Soft Glass navigation bar uses the floating HyperOS layout and interactions with a SoftGlass 1.0.0 capsule background. Choose Hyper Glass, Liquid Glass, or Soft Glass as the global material in **Settings → Appearance → Theme & material**. Liquid Glass offers versions 26 (Backdrop, default) and 27 (Mochi Compose). With version 26, floating HyperOS, floating HarmonyOS, and Liquid Glass offer adjustable blur, opacity, refraction, highlight, and dispersion. Version 27 uses Mochi's optical presets and supports adjusting background opacity. Soft Glass exposes the same 15 glass parameters as HyperChanger. The translucency slider links eight of them—glass blur, luminance mix, mix brightness, inner opacity, optical thickness, sampled background brightness, burn, and darkening—and its midpoint keeps the original material.
- Adjust translucency separately for each glass navigation style. The Liquid Glass 27 tab bar, mini player, and search button share blur and background opacity settings. Advanced mode also lets you adjust the selected capsule opacity and highlight intensity when HDR highlights are enabled. Soft Glass advanced mode shows the 15 parameters above.
- In **Settings → Appearance → Gestures & display**, choose an interface scale preset or set a custom scale from 40% to 200%. Scaling applies to the interface and Now Playing lyrics.
- Theme colors can follow the current cover art, and bottom navigation tabs can be shown or hidden. Customize the **splash screen**, dynamic **launcher shortcuts**, light/dark launcher icons, haptic strength, and high refresh rate scheduling. Search Settings to jump to a preference, open the Performance Monitor for rendering and memory metrics, or inspect and export logs from **Runtime Diagnostics**.
- Built-in Simplified Chinese, English, and Japanese interfaces and localized legal documents (User Agreement, Disclaimer, Privacy Policy), extensible via [languages/example.json](languages/example.json).

## Compatibility and Requirements

| Item | Details |
| --- | --- |
| Minimum Android version | Android 13 (API 33) |
| Compile SDK / Target SDK | Android SDK 37.2 / API 37 |
| Supported ABI | `arm64-v8a` (optional Spatial Cover & Aura Sing ONNX Runtime, QNN NPU pack & models downloaded on demand) |
| Permissions | `READ_MEDIA_AUDIO` (local library and tag editing), `INTERNET` (streaming, lyrics, and optional animated/spatial artwork downloads), `MODIFY_AUDIO_SETTINGS` (audio effects), `POST_NOTIFICATIONS` and foreground media playback service (controls and download alerts), and `SYSTEM_ALERT_WINDOW` (floating lyrics and cutout indicator outside the app) |

## Build from Source

Use JDK 21 to match CI, Android SDK 37.2 (`platforms;android-37.2`), the Android NDK, and CMake 3.22.1 or later. The project uses Gradle Wrapper 9.6.1. Set `sdk.dir` in `local.properties` and build the debug APK from the repository root.

```bash
git clone https://github.com/ColdP/AuraPlayer.git
cd AuraPlayer
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

On Windows, use PowerShell.

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:testDebugUnitTest
```

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`. See [.github/workflows/android.yml](.github/workflows/android.yml) for the CI workflow.

## Optional Self-Hosted NetEase API

If you prefer a custom API endpoint, use [NeteaseCloudMusicApiEnhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced). The [server/](server) directory pins dependencies and provides a startup script (Node.js 22+):

```powershell
cd server
npm ci
npm start
```

The default port is `3000` (configurable via `PORT`), or run `docker compose up -d` inside `server/`. Enter your LAN or HTTPS URL under Settings → Cloud → NetEase Music → Advanced connection settings.

## Project Structure

```text
Aura-Player/
|-- app/
|   |-- src/main/java/       Kotlin / Java app, player, lyrics, DSP, and UI sources
|   |-- src/main/assets/     Language packs, trilingual legal docs, licenses, and NOTICE
|   |-- src/main/res/        Android resources and adaptive launcher icons
|   |-- src/main/cpp/        Native C++ audio engine, USB exclusive output driver, and CMake config
|   `-- src/test/java/       Local unit tests
|-- languages/example.json   Language-pack template
|-- server/                  Optional NeteaseCloudMusicApiEnhanced setup and Docker Compose
|-- tools/                   Localization helper script
|-- gradle/                  Gradle Wrapper
|-- README.md                Primary Chinese README
|-- README_en.md             English README
|-- README_ja.md             Japanese README
|-- RELEASE_NOTES_1.0.3.md   1.0.3 stable release notes
|-- RELEASE_NOTES_1.0.2.md   1.0.2 stable release notes
|-- RELEASE_NOTES_1.0.1.md   1.0.1 stable release notes
|-- RELEASE_NOTES_1.0.0.md   1.0.0 stable release notes
|-- CONTRIBUTING_zh.md       Chinese contributing guide
|-- CONTRIBUTING.md          English contributing guide
|-- CONTRIBUTING_ja.md       Japanese contributing guide
|-- NOTICE.md                Upstream sources and attribution
`-- LICENSE
```

## Contributing

Issues and pull requests are welcome. Read the [English contributing guide](CONTRIBUTING.md), [Chinese contributing guide](CONTRIBUTING_zh.md), or [Japanese contributing guide](CONTRIBUTING_ja.md) before contributing.

## License and Acknowledgments

Aura Player is distributed under GNU AGPL-3.0-or-later. Ported components and third-party dependencies retain their respective licenses. Find third-party attribution in **Settings → About → Open source notices**. [Project license](LICENSE) · [Repository NOTICE](NOTICE.md) · [In-app notices](app/src/main/assets/NOTICE)

- Liquid Glass 27 uses Mochi Compose 0.3.0 (Apache-2.0). [Mochi Compose](https://github.com/feice11/mochi-compose/tree/v0.3.0)
- Soft Glass uses SoftGlass 1.0.0 (MIT). [SoftGlass](https://github.com/ColdP/SoftGlass/tree/v1.0.0)
- Super Island lyrics integration uses Lyricon Provider 0.1.85 (Apache-2.0). [Lyricon API](https://github.com/tomakino/lyricon-api)
- Software audio decoding uses Jellyfin's Media3 FFmpeg decoder 1.9.0+1 (GPL-3.0). [Jellyfin AndroidX Media](https://github.com/jellyfin/jellyfin-androidx-media/releases/tag/v1.9.0%2B1)
- UI styling, glass components, navigation motion, and About/Donate layouts from [HyperChanger](https://github.com/ColdP/HyperChanger) (AGPL-3.0-or-later); Spatial Cover on-device inference, model catalog, and layered parallax pipeline adapted from [HyperChanger Depth Wallpaper](https://github.com/ColdP/HyperChanger-Depth-Wallpaper) (AGPL-3.0-or-later) with dual-layer parallax references from [HyperExtreme](https://github.com/22Frederic/HyperExtreme) (AGPL-3.0).
- MediaStore collection and sorting draw on [Retro Music](https://github.com/RetroMusicPlayer/RetroMusicPlayer) (GPL-3.0-or-later).
- UI widgets and visual systems powered by [MIUIX 0.9.5-rc03](https://github.com/compose-miuix-ui/miuix) (Apache-2.0) and [Backdrop / Shapes](https://github.com/Kyant0/AndroidLiquidGlass) (Apache-2.0); playlist title-bar search uses [COUI-Kit](https://github.com/ItosEO/COUI-Kit) (MPL-2.0); the `One` interface style and native interactive widgets (`MonetTones`, `OneUiPalette`, `BoSwitchView`, `DragOnlySeekBar`) adapt [OneUI_Kit](https://github.com/TGP258/OneUI_Kit) (MIT, originating from [OneUIProject/oneui-design](https://github.com/OneUIProject/oneui-design) & [OneUIProject/oneui-core](https://github.com/OneUIProject/oneui-core)).
- Lyric fetching, matching, rendering, and Apple Music motion cover pipeline from [HyperMusicCover](https://github.com/zyl6932/HyperMusicCover) (AGPL-3.0), [HyperLyrics Enhanced](https://github.com/juren233/HyperLyrics-Enhanced) (GPL-3.0 / Apache-2.0), and [Accompanist Lyrics Core](https://github.com/6xingyv/Accompanist-Lyrics) (Apache-2.0).
- Optional on-device AI runtime & models: [ONNX Runtime](https://github.com/microsoft/onnxruntime) (MIT, downloaded on demand), Qualcomm AI Engine Direct (QNN) 2.51.0 acceleration pack (optional on-demand download, subject to Qualcomm proprietary SDK license), [Depth Anything V2](https://github.com/DepthAnything/Depth-Anything-V2) / [Depth Anything 3](https://github.com/ByteDance-Seed/depth-anything-3) (Apache-2.0), [MiDaS](https://github.com/isl-org/MiDaS) (MIT), [U2Net / DIS (rembg)](https://github.com/danielgatis/rembg) (MIT / Apache-2.0), [BiRefNet](https://github.com/ZhengPeng7/BiRefNet) (MIT), [Demucs v4 (HTDemucs)](https://github.com/facebookresearch/demucs) (MIT), and [UVR / MDX-Net](https://github.com/Anjok07/ultimatevocalremovergui) / [KUIELab](https://github.com/kuielab/sdx23) (MIT).
- Additional dependencies: [Media3](https://developer.android.com/media/media3), [Coil](https://github.com/coil-kt/coil), [OkHttp](https://github.com/square/okhttp), [jaudiotagger](https://github.com/Adonai/jaudiotagger-android) (LGPL-2.1), [MaterialKolor](https://github.com/jordond/MaterialKolor) (MIT), [ZXing](https://github.com/zxing/zxing) (Apache-2.0), [Shizuku](https://github.com/RikkaApps/Shizuku) (Apache-2.0), [decent-player](https://github.com/Ma145/decent-player) (MIT, USB exclusive audio driver and Media3 pipeline adaptation), [md3Music](https://github.com/zzyoxml/md3Music) (AGPL-3.0, KuGou login and playback protocol reference), [NeteaseCloudMusicApiEnhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced) (MIT), and [jsososo/QQMusicApi](https://github.com/jsososo/QQMusicApi) (GPL-3.0).

## Star History

<a href="https://www.star-history.com/?repos=ColdP%2FAuraPlayer&type=date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=ColdP/AuraPlayer&type=date&theme=dark" />
    <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=ColdP/AuraPlayer&type=date" />
    <img alt="Star History chart" src="https://api.star-history.com/chart?repos=ColdP/AuraPlayer&type=date" />
  </picture>
</a>
