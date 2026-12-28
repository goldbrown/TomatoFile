# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

TomatoFile is an Android file manager (Kotlin + Jetpack Compose + Material 3) that browses local, WebDAV, SMB 2/3 and FTP/FTPS storage, previews documents/images, and plays media through libmpv. Single Gradle module `:app`, package `com.cctomato.tomatofile`. minSdk 26, compile/targetSdk 35, JDK 17, Kotlin 2.0.21, AGP 8.7.3.

`docs/HarmonyOS-NEXT-Development.md` is a porting specification for a separate HarmonyOS NEXT project — it is not built or used by this Android codebase.

## Commands

```bash
# Debug build
./gradlew :app:assembleDebug

# Release build (signing env vars default to the in-repo CI keystore values)
TOMATO_STORE_PASSWORD=tomato-2026-release \
TOMATO_KEY_ALIAS=tomatofile \
TOMATO_KEY_PASSWORD=tomato-2026-release \
./gradlew :app:assembleRelease
# output: app/build/outputs/apk/release/app-release.apk

# JVM unit tests (pure logic: paths, sorting, author links, loopback server, text reader)
./gradlew :app:testDebugUnitTest
./gradlew :app:testDebugUnitTest --tests "com.cctomato.tomatofile.MediaStreamServerTest"

# Instrumented tests — require a connected device/emulator with arm64-v8a, armeabi-v7a or x86_64
./gradlew :app:connectedDebugAndroidTest
```

Pushing to `main`/`master` automatically builds a signed release, tags `v1.0.<run_number>`, and publishes a GitHub Release (`.github/workflows/android-release.yml`) — do not push to `main` unless a release is intended. Version comes from `VERSION_NAME`/`VERSION_CODE` env vars (defaults `1.0.0`/`1`). No ktlint/detekt is configured; lint has `abortOnError = false`, minify is disabled in release.

## Architecture

### App container and persistence

Manual DI: `TomatoApplication` constructs `AppContainer` (`settings`, `crypto`, `sources`, `cache`, `repository`); access via `Context.tomatoContainer`. No Hilt/Koin.

- `SourceStore` persists `FileSource` list as JSON in SharedPreferences; passwords are encrypted with `TokenCrypto` (Android Keystore AES/GCM) in `persist()` and decrypted in `load()`.
- `SettingsStore` holds user preferences (view/sort mode, cache limit, TV layout, theme).
- `FileRepository` is the only entry point from UI to file systems: caches one `FileSystemClient` per source id (`LOCAL`, `WEBDAV`, `SMB`, `FTP`), lists directories, opens raw streams, and resolves remote files into the local `RemoteCache` for preview.
- `RemoteCache` stores downloads under `cacheDir/remote-files/` keyed by `sourceId + path` (sha256 filename), validates against remote modified time/size, deduplicates concurrent downloads per key with a `Mutex`, and does LRU eviction against the configured size limit.

### Path model

Paths inside a source are protocol-independent, normalized (`FsPaths.normalize`: forward slashes, no `..`, leading `/`). Navigation args carry paths Base64-URL-safe encoded (`PathCodec`, used by `ui/nav/Routes.kt`) so slashes/unicode never break routes. Use `FsPaths.join/parent/name` rather than manual string concatenation.

### File types and UI routing

`FileKinds` decides `PreviewKind` by extension first (MIME only as fallback) — remote servers often report `application/octet-stream` for `m2ts/ts/wmv`. `AppNav.kt` is the single `NavHost`; screens are composables paired with `AndroidViewModel`s exposing `StateFlow` UI state, reading from `tomatoContainer`. Browsing routes: images → `ImageViewerScreen`, audio/video → `PlayerScreen`, text/PDF/Office → `PreviewScreen`.

### Media playback pipeline (the non-obvious core)

Every source is given the same seekable URL by a loopback HTTP server:

1. `PlayerViewModel` opens a `RandomAccessReader` via `RandomAccessReaders.open`: local files use `RandomAccessFile`; remote files with a reported size use ranged `openStream(path, offset)` per read (no upfront download); unknown-size remotes are cached to disk first.
2. `MediaStreamServer` (NanoHTTPD) binds IPv4 loopback `127.0.0.1` explicitly (FFmpeg resolves `127.0.0.1` to IPv4; `::1` breaks playback) and serves HEAD/GET with single byte-range support from `ReaderRangeInputStream` in 8 MB chunks. Do not drop the explicit IPv4 literal or the chunk size (measured throughput).
3. `MpvPlayer` wraps `libmpv-0.5.1.aar` (bundled FFmpeg + libass): hardware decode, audio/subtitle tracks, speed. mpv is the only playback engine — do not reintroduce ExoPlayer/VLC.
4. `MpegTsDuration` computes duration via PCR probe for BDAV `.m2ts` when mpv reports 0; lyrics are fetched from LRCLIB.

### Preview and images

- `TextFileReader` detects BOM/UTF-8 with GB18030 fallback; `OfficeTextExtractor` parses OOXML/ODF ZIP+XML directly; `PdfPageRenderer` uses `android.graphics.pdf.PdfRenderer`.
- `ImageMetadataReader` reads EXIF/XMP; `util/AuthorLink` accepts only protocol-qualified URIs (`https:`, `mailto:`, custom schemes) for external opening — never build search URLs.

### TV / large-screen

`TvSupport.kt` enables Leanback focus navigation and a forced TV layout. `SourceBridgeServer` (NanoHTTPD on LAN) + `QrCode` (ZXing) let a phone submit storage params to a TV via QR; the server should stop when the dialog closes.

## Conventions

- Comments explain *why* (often with measured numbers or Android/FFmpeg quirks), not what; follow that style.
- User-facing strings are Chinese; code identifiers are English. Remote errors go through `Throwable.friendlyMessage()` (`FileSystemClient.kt`) for readable Chinese messages.
- `FileSource` credentials stay encrypted at rest; clear-text traffic is enabled in the manifest deliberately (LAN WebDAV/FTP and the 127.0.0.1 media server).
- Adding a backend means implementing `FileSystemClient` (`list`, `openStream(path, position)`, `close`) and wiring it into `FileRepository.client`.
- Unit tests in `app/src/test` avoid Android framework dependencies; anything touching mpv, loopback sockets, or Compose belongs in `app/src/androidTest`.
