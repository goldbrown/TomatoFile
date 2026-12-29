#!/usr/bin/env python3
"""Incrementally generate TomatoFile server-side thumbnails for a WebDAV root.

The script mirrors the layout documented in docs/ThumbnailServerProtocol.md:

    <root>/.tomato-thumbs/<sha256(normalized directory path)>/index.json
    <root>/.tomato-thumbs/<directory hash>/<thumb file name>.jpg

It only touches files whose size or modification time changed since the previous run, reuses
existing thumbnails whenever possible, removes thumbnails of deleted files, and writes each
index.json atomically so the WebDAV server never serves a half-written manifest.

Uses only the Python standard library and the macOS built-in `sips` command, so it runs on
macOS Intel Monterey without installing anything.

Examples:

    # One incremental pass
    /usr/bin/python3 scripts/macos/generate_thumbnails.py "/Volumes/MyDrive/Photos"

    # Rescan every 60 seconds (or schedule via launchd)
    /usr/bin/python3 scripts/macos/generate_thumbnails.py "/Volumes/MyDrive/Photos" --watch 60

    # Preview what would be generated without changing files
    /usr/bin/python3 scripts/macos/generate_thumbnails.py "/Volumes/MyDrive/Photos" --dry-run
"""

import argparse
import concurrent.futures
import hashlib
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

THUMB_ROOT_NAME = ".tomato-thumbs"
MANIFEST_NAME = "index.json"
PROTOCOL_VERSION = 1
TARGET_PX = 320
JPEG_QUALITY = 82
SIPS = "/usr/bin/sips"

# Must match FileKinds.imageExtensions in the Android app.
IMAGE_EXTENSIONS = {
    "jpg", "jpeg", "png", "gif", "webp", "bmp",
    "heic", "heif", "avif", "ico", "jfif",
}

# System / metadata directories found on macOS/exFAT/network volumes.
SKIP_DIR_NAMES = {
    ".tomato-thumbs",
    ".Spotlight-V100",
    ".fseventsd",
    ".Trashes",
    ".TemporaryItems",
    ".DocumentRevisions-V100",
    ".vol",
    "@eaDir",
    "#recycle",
    "$RECYCLE.BIN",
    "System Volume Information",
}

HASH_DIR_RE = re.compile(r"^[0-9a-f]{64}$")


def log(message: str) -> None:
    print(message, flush=True)


def warn(message: str) -> None:
    print(message, file=sys.stderr, flush=True)


def directory_key(rel_dir: str) -> str:
    return hashlib.sha256(rel_dir.encode("utf-8")).hexdigest()


def thumb_name_for(file_name: str) -> str:
    return hashlib.sha256(file_name.encode("utf-8")).hexdigest() + ".jpg"


def is_safe_thumb_name(name: object) -> bool:
    if not isinstance(name, str) or not name or name in (".", ".."):
        return False
    return "/" not in name and "\\" not in name and "\x00" not in name


def is_image_name(name: str) -> bool:
    if "." not in name:
        return False
    extension = name.rsplit(".", 1)[1].lower()
    return extension in IMAGE_EXTENSIONS


def load_manifest(path: Path) -> Dict[str, Dict]:
    try:
        with path.open("r", encoding="utf-8") as stream:
            data = json.load(stream)
    except FileNotFoundError:
        return {}
    except Exception as exc:  # corrupt/truncated manifest from an older tool
        warn(f"warning: ignoring unreadable manifest {path}: {exc}")
        return {}
    if not isinstance(data, dict) or data.get("version") != PROTOCOL_VERSION:
        return {}
    raw_items = data.get("items")
    if not isinstance(raw_items, dict):
        return {}

    items: Dict[str, Dict] = {}
    for name, raw in raw_items.items():
        if not isinstance(name, str) or not name or not isinstance(raw, dict):
            continue
        thumb = raw.get("thumb")
        size = raw.get("size")
        mtime = raw.get("mtime")
        if not is_safe_thumb_name(thumb):
            continue
        if isinstance(size, bool) or not isinstance(size, int) or size < 0:
            continue
        if isinstance(mtime, bool) or not isinstance(mtime, int) or mtime <= 0:
            continue
        width = raw.get("w")
        height = raw.get("h")
        items[name] = {
            "size": size,
            "mtime": mtime,
            "thumb": thumb,
            "w": width if isinstance(width, int) and not isinstance(width, bool) else 0,
            "h": height if isinstance(height, int) and not isinstance(height, bool) else 0,
        }
    return items


def write_manifest(thumb_dir: Path, items: Dict[str, Dict]) -> None:
    payload = {
        "version": PROTOCOL_VERSION,
        "items": {name: items[name] for name in sorted(items)},
    }
    temp = thumb_dir / f".{MANIFEST_NAME}.{os.getpid()}.{uuid.uuid4().hex}.tmp"
    try:
        with temp.open("w", encoding="utf-8") as stream:
            json.dump(payload, stream, ensure_ascii=False, indent=2)
            stream.write("\n")
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(str(temp), str(thumb_dir / MANIFEST_NAME))
    finally:
        try:
            temp.unlink()
        except FileNotFoundError:
            pass


def generate_thumbnail(source: Path, destination: Path, target_px: int) -> Tuple[bool, str]:
    temp = destination.with_name(
        f".{destination.name}.{os.getpid()}.{uuid.uuid4().hex}.tmp.jpg"
    )
    try:
        proc = subprocess.run(
            [
                SIPS,
                "-Z", str(target_px),
                "-s", "format", "jpeg",
                "-s", "formatOptions", str(JPEG_QUALITY),
                str(source),
                "--out", str(temp),
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            timeout=180,
        )
        if proc.returncode != 0 or not temp.is_file() or temp.stat().st_size == 0:
            detail = proc.stderr.decode("utf-8", "replace").strip()
            if not detail:
                if proc.returncode != 0:
                    detail = f"sips exited with code {proc.returncode}"
                else:
                    detail = "sips produced no output (unsupported or corrupt image?)"
            try:
                temp.unlink()
            except FileNotFoundError:
                pass
            return False, detail
        os.replace(str(temp), str(destination))
        return True, ""
    except Exception as exc:
        try:
            temp.unlink()
        except FileNotFoundError:
            pass
        return False, str(exc)


@dataclass
class ScanStats:
    images: int = 0
    generated: int = 0
    would_generate: int = 0
    reused: int = 0
    failed: int = 0
    manifests_written: int = 0
    stale_dirs_removed: int = 0


def process_directory(
    directory: Path,
    rel_dir: str,
    image_names: List[str],
    thumb_root: Path,
    force: bool,
    dry_run: bool,
    executor: Optional[concurrent.futures.ThreadPoolExecutor],
    target_px: int,
    verbose: bool,
    stats: ScanStats,
) -> None:
    dir_key = directory_key(rel_dir)
    thumb_dir = thumb_root / dir_key
    manifest_path = thumb_dir / MANIFEST_NAME
    existing = load_manifest(manifest_path) if manifest_path.is_file() else {}

    new_items: Dict[str, Dict] = {}
    pending: List[Tuple[str, Path, int, int]] = []
    reused_here = 0

    for name in sorted(image_names):
        source = directory / name
        try:
            info = source.stat()
        except OSError as exc:
            warn(f"warning: cannot stat {source}: {exc}")
            continue
        if not stat.S_ISREG(info.st_mode):
            continue
        stats.images += 1
        size = int(info.st_size)
        mtime = int(info.st_mtime)
        old = existing.get(name)

        if old is not None and not force and old["size"] == size and old["mtime"] == mtime:
            old_thumb = thumb_dir / old["thumb"]
            try:
                if old_thumb.is_file() and old_thumb.stat().st_size > 0:
                    new_items[name] = old
                    reused_here += 1
                    stats.reused += 1
                    continue
            except OSError:
                pass

        pending.append((name, source, size, mtime))

    if dry_run:
        stats.would_generate += len(pending)
        if pending or verbose:
            log(f"{rel_dir}: would generate {len(pending)}, reused {reused_here}")
        return

    generated_here = 0
    failed_here = 0

    if pending:
        thumb_dir.mkdir(parents=True, exist_ok=True)
        jobs: List[Tuple[str, Path, int, int, str]] = [
            (name, source, size, mtime, thumb_name_for(name))
            for name, source, size, mtime in pending
        ]
        if executor is None:
            for name, source, size, mtime, thumb_name in jobs:
                ok, error = generate_thumbnail(source, thumb_dir / thumb_name, target_px)
                if ok:
                    new_items[name] = {
                        "size": size, "mtime": mtime, "thumb": thumb_name, "w": 0, "h": 0
                    }
                    generated_here += 1
                    stats.generated += 1
                else:
                    failed_here += 1
                    stats.failed += 1
                    warn(f"warning: failed to generate thumbnail for {source}: {error}")
        else:
            future_map: Dict[concurrent.futures.Future, Tuple[str, Path, int, int, str]] = {}
            for name, source, size, mtime, thumb_name in jobs:
                future = executor.submit(
                    generate_thumbnail, source, thumb_dir / thumb_name, target_px
                )
                future_map[future] = (name, source, size, mtime, thumb_name)
            for future in concurrent.futures.as_completed(future_map):
                name, source, size, mtime, thumb_name = future_map[future]
                try:
                    ok, error = future.result()
                except Exception as exc:
                    ok, error = False, str(exc)
                if ok:
                    new_items[name] = {
                        "size": size, "mtime": mtime, "thumb": thumb_name, "w": 0, "h": 0
                    }
                    generated_here += 1
                    stats.generated += 1
                else:
                    failed_here += 1
                    stats.failed += 1
                    warn(f"warning: failed to generate thumbnail for {source}: {error}")

    if new_items:
        keep_thumbs = {item["thumb"] for item in new_items.values()}
        # Remove thumbnails of changed/deleted files and leftover temp files.
        for child in thumb_dir.iterdir():
            if not child.is_file() or child.name == MANIFEST_NAME or child.name in keep_thumbs:
                continue
            try:
                child.unlink()
            except OSError as exc:
                warn(f"warning: cannot remove stale thumbnail {child}: {exc}")
        if new_items != existing:
            write_manifest(thumb_dir, new_items)
            stats.manifests_written += 1
    elif thumb_dir.is_dir():
        # Nothing valid remains in this directory (empty folder or all generations failed).
        for child in thumb_dir.iterdir():
            if not child.is_file():
                continue
            try:
                child.unlink()
            except OSError as exc:
                warn(f"warning: cannot remove stale file {child}: {exc}")
        try:
            thumb_dir.rmdir()
        except OSError:
            pass

    if verbose or pending:
        log(f"{rel_dir}: generated {generated_here}, reused {reused_here}, failed {failed_here}")


def cleanup_orphan_dirs(thumb_root: Path, visited: Set[str]) -> int:
    if not thumb_root.is_dir():
        return 0
    removed = 0
    for child in thumb_root.iterdir():
        if not child.is_dir() or not HASH_DIR_RE.match(child.name):
            continue
        if child.name in visited:
            continue
        shutil.rmtree(child, ignore_errors=True)
        if not child.exists():
            removed += 1
    try:
        thumb_root.rmdir()  # only succeeds when no thumbnail directories remain
    except OSError:
        pass
    return removed


def run_once(root: Path, args: argparse.Namespace) -> int:
    if not root.is_dir():
        warn(f"warning: WebDAV root does not exist or is not a directory: {root}")
        return 2

    started = time.time()
    thumb_root = root / THUMB_ROOT_NAME
    stats = ScanStats()
    visited: Set[str] = set()
    walk_errors: List[OSError] = []

    def on_walk_error(error: OSError) -> None:
        walk_errors.append(error)
        warn(f"warning: cannot read {error.filename}: {error}")

    executor: Optional[concurrent.futures.ThreadPoolExecutor] = None
    if not args.dry_run and args.jobs > 1:
        executor = concurrent.futures.ThreadPoolExecutor(max_workers=args.jobs)

    try:
        for dirpath, dirnames, filenames in os.walk(
            str(root), topdown=True, onerror=on_walk_error, followlinks=False
        ):
            current = Path(dirpath)
            if current == thumb_root:
                dirnames[:] = []
                continue

            kept_dirs = []
            for name in sorted(dirnames):
                full = current / name
                if current == root and name == THUMB_ROOT_NAME:
                    continue
                if name in SKIP_DIR_NAMES:
                    continue
                if not args.include_hidden and name.startswith("."):
                    continue
                if full.is_symlink():
                    continue
                kept_dirs.append(name)
            dirnames[:] = kept_dirs

            if current == root:
                rel_dir = "/"
            else:
                rel = os.path.relpath(dirpath, str(root))
                rel_dir = "/" + rel.replace(os.sep, "/")

            visited.add(directory_key(rel_dir))
            image_names = []
            for name in filenames:
                if not args.include_hidden and name.startswith("."):
                    continue
                if not is_image_name(name):
                    continue
                image_names.append(name)

            dir_key = directory_key(rel_dir)
            if not image_names and not (thumb_root / dir_key).is_dir():
                continue

            process_directory(
                directory=current,
                rel_dir=rel_dir,
                image_names=image_names,
                thumb_root=thumb_root,
                force=args.force,
                dry_run=args.dry_run,
                executor=executor,
                target_px=TARGET_PX,
                verbose=args.verbose,
                stats=stats,
            )
    finally:
        if executor is not None:
            executor.shutdown(wait=True)

    # If part of the tree could not be read, keep orphan manifests until a clean scan.
    if not args.dry_run and not walk_errors:
        stats.stale_dirs_removed = cleanup_orphan_dirs(thumb_root, visited)

    elapsed = time.time() - started
    if args.dry_run:
        log(
            f"Dry run: {stats.images} images, would generate {stats.would_generate}, "
            f"reused {stats.reused} in {elapsed:.1f}s"
        )
    else:
        log(
            f"Done: {stats.images} images, generated {stats.generated}, reused {stats.reused}, "
            f"failed {stats.failed}, manifests written {stats.manifests_written}, "
            f"stale dirs removed {stats.stale_dirs_removed} in {elapsed:.1f}s"
        )
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Generate TomatoFile server thumbnails under <root>/.tomato-thumbs"
    )
    parser.add_argument(
        "root",
        help="WebDAV root directory on disk (the folder served by the WebDAV server)",
    )
    parser.add_argument(
        "--jobs",
        type=int,
        default=min(4, os.cpu_count() or 1),
        help="number of concurrent sips processes (default: min(4, CPU count))",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="regenerate every image thumbnail even when the manifest is up to date",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="show what would change without writing thumbnails or manifests",
    )
    parser.add_argument(
        "--include-hidden",
        action="store_true",
        help="also scan hidden files and directories (except .tomato-thumbs)",
    )
    parser.add_argument(
        "--watch",
        type=float,
        metavar="SECONDS",
        help="keep running and rescan every SECONDS seconds",
    )
    parser.add_argument("-v", "--verbose", action="store_true", help="log every directory")
    args = parser.parse_args()

    if args.jobs < 1:
        parser.error("--jobs must be >= 1")
    if args.watch is not None and args.watch <= 0:
        parser.error("--watch must be > 0")

    root = Path(os.path.abspath(os.path.expanduser(args.root)))
    if not root.is_dir():
        parser.error(f"not a directory: {root}")
    if not Path(SIPS).is_file():
        parser.error(f"sips not found at {SIPS} (required on macOS)")

    if args.watch is None:
        return run_once(root, args)

    try:
        while True:
            try:
                run_once(root, args)
            except Exception as exc:  # keep watching through transient drive/network errors
                warn(f"error: {exc}")
            time.sleep(args.watch)
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    sys.exit(main())
