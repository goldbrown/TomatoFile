# Server-side Thumbnail Protocol

TomatoFile can consume thumbnails pre-generated next to the WebDAV-served files, so browsing a
large photo directory does not download full-size originals. The client already implements this
protocol and falls back to generating local thumbnails when the server files are missing or stale.

## Layout

Place a reserved folder at the WebDAV source root (the directory served as the WebDAV base URL):

```
/<webdav-root>/.tomato-thumbs/
  <sha256(normalized directory path)>/
    index.json
    <thumb file name>.jpg
```

- Directory path hashing: take the source-relative directory path, normalize it with a leading
  `/`, no trailing `/` (root is `/`), encode as UTF-8, and SHA-256 hex (lowercase).
  - `/` -> `8a5edab282632443219e051e4ade2d1d5bbc671c781051bf1437897cbdfea0f1`
  - `/Photos` -> `00e474bd8bd7deaff27bf0cb49698785c33d963ac3708a975ad8e6db12b98259`
- `index.json` describes the images directly inside that directory:

```json
{
  "version": 1,
  "items": {
    "IMG_0001.jpg": {
      "size": 4123456,
      "mtime": 1710000000,
      "thumb": "a1b2c3d4.jpg",
      "w": 320,
      "h": 240
    }
  }
}
```

- `items` keys are the on-disk file names (not full paths).
- `size` is the original file's byte size.
- `mtime` is the original file's modification time in **epoch seconds** (integer), matching
  HTTP/WebDAV `getlastmodified` precision.
- `thumb` is a plain file name inside the same hash directory (no `/`, `\`, or `..`); the client
  rejects unsafe names.
- Thumbnails should fit within 320 px on the longer edge and be JPEG. The client re-encodes any
  downloaded thumbnail to a 320 px JPEG, so `w`/`h` are informational.
- The client ignores items whose `size` or `mtime` no longer match the directory listing, and
  generates a local thumbnail from the original as fallback.
- `/.tomato-thumbs` is hidden by the client from WebDAV directory listings.

## macOS generator sketch

`sips` is built into macOS and handles JPEG/PNG/HEIC/TIFF:

```bash
sips -Z 320 -s format jpeg -s formatOptions 82 input.heic --out output.jpg
```

When writing the generator, compare each file's `st_mtime` (seconds) and size with the existing
`index.json`, only regenerate changed entries, remove entries for deleted files, and write
`index.json` atomically (temp file + rename).

A ready-to-use incremental script lives at `scripts/macos/generate_thumbnails.py`. It only needs
the system Python 3 (3.9 on Monterey) and `/usr/bin/sips`:

```bash
# Run once (root = the folder served as WebDAV root)
/usr/bin/python3 scripts/macos/generate_thumbnails.py "/Volumes/MyDrive/Photos"

# Rescan forever every 60 seconds
/usr/bin/python3 scripts/macos/generate_thumbnails.py "/Volumes/MyDrive/Photos" --watch 60

# Preview changes without writing anything
/usr/bin/python3 scripts/macos/generate_thumbnails.py "/Volumes/MyDrive/Photos" --dry-run
```

Useful flags: `--jobs N` (parallel `sips`, default up to 4), `--force` (regenerate all),
`--include-hidden` (also scan dot files/folders), `-v` (log every directory).

For a launchd timer on Monterey, create `~/Library/LaunchAgents/com.cctomato.tomato-thumbs.plist`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN"
  "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>com.cctomato.tomato-thumbs</string>
  <key>ProgramArguments</key>
  <array>
    <string>/usr/bin/python3</string>
    <string>/Users/you/SelfCode/TomatoFile/scripts/macos/generate_thumbnails.py</string>
    <string>/Volumes/MyDrive/Photos</string>
    <string>--jobs</string><string>4</string>
  </array>
  <key>StartInterval</key><integer>300</integer>
  <key>StandardOutPath</key><string>/tmp/tomato-thumbs.log</string>
  <key>StandardErrorPath</key><string>/tmp/tomato-thumbs.err</string>
</dict>
</plist>
```

Load it with `launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.cctomato.tomato-thumbs.plist`
(or `launchctl load -w ...`), and check `/tmp/tomato-thumbs.err` for failures.
