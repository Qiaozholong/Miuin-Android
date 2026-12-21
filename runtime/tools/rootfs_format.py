#!/usr/bin/env python3
"""MIUINRF1 custom streaming GZIP archive encoder, validator, and reader.

Binary wire format (inside standard GZIP stream, all integers unsigned big-endian):

Header (16 bytes):
  magic          : 8 bytes  b"MIUINRF1"
  format_version : uint16   1
  flags          : uint16   0
  reserved       : uint32   0

Records (streamed sequentially until TYPE_END):
  Phase 1 (TYPE_DIR  = 0x01): mode(u16), path_len(u16), path(utf8)
  Phase 2 (TYPE_FILE = 0x02): mode(u16), path_len(u16), path(utf8), size(u64), data(bytes)
  Phase 3 (links last):
    TYPE_HARDLINK = 0x03: path_len(u16), path(utf8), target_len(u16), target(utf8)
    TYPE_SYMLINK  = 0x04: path_len(u16), path(utf8), target_len(u16), target(utf8)
  Phase 4 (TYPE_END = 0xFF):
    entry_count(u32), total_file_bytes(u64), content_sha256(32 bytes)

Invariants enforced by both writer and reader:
  - Only DIR, FILE, HARDLINK, SYMLINK records exist (no special devices).
  - Modes strictly masked to 0o0777 (no setuid, setgid, or sticky bits).
  - Relative paths validated (no leading/trailing '/', no '\\', no NUL, no '.'/'..',
    no empty segments, bounded UTF-8 length and depth, unique paths).
  - Links strictly last (no DIR or FILE allowed after any HARDLINK or SYMLINK).
  - Hardlink targets must refer to an already-seen regular file.
  - Strict bounds on entry count, single file size, total uncompressed bytes, and lengths.
  - Inner SHA-256 covers all uncompressed bytes from offset 0 through total_file_bytes
    in TYPE_END, and no trailing uncompressed bytes may follow TYPE_END.
"""

from __future__ import annotations

import gzip
import hashlib
import io
import os
import struct
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO, Callable, Iterable

MAGIC = b"MIUINRF1"
FORMAT_VERSION = 1

TYPE_DIR = 0x01
TYPE_FILE = 0x02
TYPE_HARDLINK = 0x03
TYPE_SYMLINK = 0x04
TYPE_END = 0xFF

MODE_MASK = 0o0777

MAX_COMPRESSED_BYTES = 256 * 1024 * 1024
MAX_UNCOMPRESSED_BYTES = 512 * 1024 * 1024
MAX_SINGLE_FILE_BYTES = 128 * 1024 * 1024
MAX_ENTRIES = 65_536
MAX_PATH_BYTES = 1024
MAX_LINK_TARGET_BYTES = 1024
MAX_PATH_DEPTH = 64

HEADER_STRUCT = struct.Struct(">8sHHI")
END_PREFIX_STRUCT = struct.Struct(">BIQ")


class ArchiveFormatError(ValueError):
    """Raised when a MIUINRF1 archive violates format, integrity, or security rules."""


@dataclass(frozen=True)
class ArchiveEntry:
    kind: int  # TYPE_DIR, TYPE_FILE, TYPE_HARDLINK, TYPE_SYMLINK
    path: str
    mode: int = 0
    data: bytes = b""
    target: str = ""


@dataclass(frozen=True)
class ArchiveStats:
    entry_count: int
    dir_count: int
    file_count: int
    hardlink_count: int
    symlink_count: int
    total_file_bytes: int
    uncompressed_bytes: int
    compressed_bytes: int
    compressed_sha256: str
    content_sha256: str


def sanitize_mode(mode: int) -> int:
    """Strip file-type, setuid, setgid, and sticky bits, retaining POSIX rwx (0o0777)."""
    return mode & MODE_MASK


def validate_mode(mode: int) -> int:
    if not isinstance(mode, int) or mode < 0 or (mode & ~MODE_MASK) != 0:
        raise ArchiveFormatError(f"Invalid or privileged mode: {oct(mode)}")
    return mode


def validate_rel_path(path: str) -> bytes:
    if not path:
        raise ArchiveFormatError("Empty path")
    if "\x00" in path or "\\" in path:
        raise ArchiveFormatError(f"Illegal character in path: {path!r}")
    if path.startswith("/") or path.endswith("/"):
        raise ArchiveFormatError(f"Path must be relative without leading/trailing '/': {path!r}")
    encoded = path.encode("utf-8")
    if len(encoded) > MAX_PATH_BYTES:
        raise ArchiveFormatError(f"Path exceeds {MAX_PATH_BYTES} bytes: {path!r}")
    parts = path.split("/")
    if len(parts) > MAX_PATH_DEPTH:
        raise ArchiveFormatError(f"Path depth exceeds {MAX_PATH_DEPTH}: {path!r}")
    for seg in parts:
        if not seg or seg == "." or seg == "..":
            raise ArchiveFormatError(f"Invalid path segment {seg!r} in {path!r}")
    return encoded


def validate_symlink_target(target: str) -> bytes:
    if not target:
        raise ArchiveFormatError("Empty symlink target")
    if "\x00" in target:
        raise ArchiveFormatError(f"NUL byte in symlink target: {target!r}")
    encoded = target.encode("utf-8")
    if len(encoded) > MAX_LINK_TARGET_BYTES:
        raise ArchiveFormatError(f"Symlink target exceeds {MAX_LINK_TARGET_BYTES} bytes")
    return encoded


class _HashingWriter:
    def __init__(self, raw: BinaryIO) -> None:
        self._raw = raw
        self._hasher = hashlib.sha256()
        self.bytes_written = 0

    def write(self, data: bytes) -> None:
        if not data:
            return
        self._raw.write(data)
        self._hasher.update(data)
        self.bytes_written += len(data)
        if self.bytes_written > MAX_UNCOMPRESSED_BYTES:
            raise ArchiveFormatError(
                f"Uncompressed archive exceeds {MAX_UNCOMPRESSED_BYTES} bytes"
            )

    def write_unhashed(self, data: bytes) -> None:
        self._raw.write(data)
        self.bytes_written += len(data)
        if self.bytes_written > MAX_UNCOMPRESSED_BYTES:
            raise ArchiveFormatError(
                f"Uncompressed archive exceeds {MAX_UNCOMPRESSED_BYTES} bytes"
            )

    def digest(self) -> bytes:
        return self._hasher.digest()


def write_archive(
    dest_path: Path,
    entries: Iterable[ArchiveEntry],
    *,
    compresslevel: int = 6,
) -> ArchiveStats:
    """Write entries in strict MIUINRF1 order (dirs -> files -> hardlinks -> symlinks -> end)."""
    dirs: list[ArchiveEntry] = []
    files: list[ArchiveEntry] = []
    hardlinks: list[ArchiveEntry] = []
    symlinks: list[ArchiveEntry] = []

    seen_paths: set[str] = set()
    reg_paths: set[str] = set()

    for entry in entries:
        validate_rel_path(entry.path)
        if entry.path in seen_paths:
            raise ArchiveFormatError(f"Duplicate path: {entry.path}")
        seen_paths.add(entry.path)

        if entry.kind == TYPE_DIR:
            validate_mode(entry.mode)
            dirs.append(entry)
        elif entry.kind == TYPE_FILE:
            validate_mode(entry.mode)
            if len(entry.data) > MAX_SINGLE_FILE_BYTES:
                raise ArchiveFormatError(
                    f"File {entry.path} exceeds max size ({len(entry.data)} > {MAX_SINGLE_FILE_BYTES})"
                )
            files.append(entry)
            reg_paths.add(entry.path)
        elif entry.kind == TYPE_HARDLINK:
            validate_rel_path(entry.target)
            hardlinks.append(entry)
        elif entry.kind == TYPE_SYMLINK:
            validate_symlink_target(entry.target)
            symlinks.append(entry)
        else:
            raise ArchiveFormatError(f"Unsupported entry kind: {entry.kind}")

    for hl in hardlinks:
        if hl.target not in reg_paths:
            raise ArchiveFormatError(
                f"Hardlink {hl.path!r} target {hl.target!r} is not a regular file in archive"
            )

    total_entries = len(dirs) + len(files) + len(hardlinks) + len(symlinks)
    if total_entries > MAX_ENTRIES:
        raise ArchiveFormatError(f"Entry count {total_entries} exceeds {MAX_ENTRIES}")

    # Deterministic canonical order: parents before children via lexicographical sort.
    dirs.sort(key=lambda e: e.path)
    files.sort(key=lambda e: e.path)
    hardlinks.sort(key=lambda e: e.path)
    symlinks.sort(key=lambda e: e.path)

    dest_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = dest_path.with_name(f".{dest_path.name}.tmp.{os.getpid()}")

    total_file_bytes = 0
    try:
        with tmp_path.open("wb") as raw_out:
            with gzip.GzipFile(
                filename="",
                mode="wb",
                fileobj=raw_out,
                compresslevel=compresslevel,
                mtime=0,
            ) as gz_out:
                hw = _HashingWriter(gz_out)
                hw.write(HEADER_STRUCT.pack(MAGIC, FORMAT_VERSION, 0, 0))

                for e in dirs:
                    pbytes = validate_rel_path(e.path)
                    hw.write(struct.pack(">BHH", TYPE_DIR, e.mode, len(pbytes)))
                    hw.write(pbytes)

                for e in files:
                    pbytes = validate_rel_path(e.path)
                    fsize = len(e.data)
                    hw.write(struct.pack(">BHH", TYPE_FILE, e.mode, len(pbytes)))
                    hw.write(pbytes)
                    hw.write(struct.pack(">Q", fsize))
                    hw.write(e.data)
                    total_file_bytes += fsize

                for e in hardlinks:
                    pbytes = validate_rel_path(e.path)
                    tbytes = validate_rel_path(e.target)
                    hw.write(struct.pack(">BH", TYPE_HARDLINK, len(pbytes)))
                    hw.write(pbytes)
                    hw.write(struct.pack(">H", len(tbytes)))
                    hw.write(tbytes)

                for e in symlinks:
                    pbytes = validate_rel_path(e.path)
                    tbytes = validate_symlink_target(e.target)
                    hw.write(struct.pack(">BH", TYPE_SYMLINK, len(pbytes)))
                    hw.write(pbytes)
                    hw.write(struct.pack(">H", len(tbytes)))
                    hw.write(tbytes)

                hw.write(END_PREFIX_STRUCT.pack(TYPE_END, total_entries, total_file_bytes))
                content_digest = hw.digest()
                hw.write_unhashed(content_digest)
                uncompressed_bytes = hw.bytes_written

        compressed_bytes = tmp_path.stat().st_size
        if compressed_bytes > MAX_COMPRESSED_BYTES:
            raise ArchiveFormatError(
                f"Compressed archive exceeds {MAX_COMPRESSED_BYTES} bytes: {compressed_bytes}"
            )
        comp_hasher = hashlib.sha256()
        with tmp_path.open("rb") as fh:
            while True:
                chunk = fh.read(65536)
                if not chunk:
                    break
                comp_hasher.update(chunk)
        compressed_sha256 = comp_hasher.hexdigest()

        os.replace(tmp_path, dest_path)
    except Exception:
        try:
            if tmp_path.exists():
                tmp_path.unlink()
        except OSError:
            pass
        raise

    return ArchiveStats(
        entry_count=total_entries,
        dir_count=len(dirs),
        file_count=len(files),
        hardlink_count=len(hardlinks),
        symlink_count=len(symlinks),
        total_file_bytes=total_file_bytes,
        uncompressed_bytes=uncompressed_bytes,
        compressed_bytes=compressed_bytes,
        compressed_sha256=compressed_sha256,
        content_sha256=content_digest.hex(),
    )


class _HashingReader:
    def __init__(self, raw: BinaryIO) -> None:
        self._raw = raw
        self._hasher = hashlib.sha256()
        self.bytes_read = 0

    def read_exact(self, n: int, *, update_hash: bool = True) -> bytes:
        chunks: list[bytes] = []
        remaining = n
        while remaining > 0:
            chunk = self._raw.read(min(remaining, 65536))
            if not chunk:
                raise ArchiveFormatError(f"Unexpected EOF (needed {remaining} more bytes)")
            self.bytes_read += len(chunk)
            if self.bytes_read > MAX_UNCOMPRESSED_BYTES:
                raise ArchiveFormatError(
                    f"Uncompressed stream exceeds {MAX_UNCOMPRESSED_BYTES} bytes"
                )
            if update_hash:
                self._hasher.update(chunk)
            chunks.append(chunk)
            remaining -= len(chunk)
        return b"".join(chunks)

    def stream_exact(self, n: int, sink: Callable[[bytes], None] | None) -> None:
        remaining = n
        while remaining > 0:
            chunk = self._raw.read(min(remaining, 65536))
            if not chunk:
                raise ArchiveFormatError(f"Unexpected EOF in file payload ({remaining} left)")
            self.bytes_read += len(chunk)
            if self.bytes_read > MAX_UNCOMPRESSED_BYTES:
                raise ArchiveFormatError(
                    f"Uncompressed stream exceeds {MAX_UNCOMPRESSED_BYTES} bytes"
                )
            self._hasher.update(chunk)
            if sink is not None:
                sink(chunk)
            remaining -= len(chunk)

    def read_eof_check(self) -> None:
        extra = self._raw.read(1)
        if extra:
            raise ArchiveFormatError("Trailing uncompressed bytes after TYPE_END")

    def digest(self) -> bytes:
        return self._hasher.digest()


def verify_and_scan_archive(
    archive_path: Path,
    *,
    expected_sha256: str | None = None,
    on_entry: Callable[[int, str, int, str, bytes | None], None] | None = None,
    capture_file_bytes: Callable[[str], bool] | None = None,
) -> ArchiveStats:
    """Stream-verify a MIUINRF1 GZIP archive against all format, security, and hash checks."""
    comp_size = archive_path.stat().st_size
    if comp_size > MAX_COMPRESSED_BYTES:
        raise ArchiveFormatError(f"Compressed archive too large: {comp_size}")

    comp_hasher = hashlib.sha256()

    class _CountingCompressedStream(io.RawIOBase):
        def __init__(self, inner: BinaryIO) -> None:
            self._inner = inner
            self.total = 0

        def readable(self) -> bool:
            return True

        def read(self, n: int = -1) -> bytes:
            data = self._inner.read(n)
            if data:
                self.total += len(data)
                if self.total > MAX_COMPRESSED_BYTES:
                    raise ArchiveFormatError("Compressed stream limit exceeded")
                comp_hasher.update(data)
            return data

        def readinto(self, b: bytearray) -> int:
            data = self.read(len(b))
            b[: len(data)] = data
            return len(data)

    seen_paths: set[str] = set()
    reg_paths: set[str] = set()
    links_phase = False

    dir_count = 0
    file_count = 0
    hardlink_count = 0
    symlink_count = 0
    total_file_bytes = 0
    entry_count = 0

    with archive_path.open("rb") as fh:
        counted = _CountingCompressedStream(fh)
        buffered = io.BufferedReader(counted, buffer_size=65536)
        with gzip.GzipFile(mode="rb", fileobj=buffered) as gz_in:
            hr = _HashingReader(gz_in)
            hdr = hr.read_exact(HEADER_STRUCT.size)
            magic, version, flags, reserved = HEADER_STRUCT.unpack(hdr)
            if magic != MAGIC:
                raise ArchiveFormatError(f"Invalid magic: {magic!r}")
            if version != FORMAT_VERSION:
                raise ArchiveFormatError(f"Unsupported format version: {version}")
            if flags != 0 or reserved != 0:
                raise ArchiveFormatError(f"Non-zero header flags/reserved: {flags}/{reserved}")

            while True:
                tag = hr.read_exact(1)[0]
                if tag == TYPE_END:
                    footer_rest = hr.read_exact(12)
                    rec_count, rec_file_bytes = struct.unpack(">IQ", footer_rest)
                    actual_digest = hr.digest()
                    expected_content_digest = hr.read_exact(32, update_hash=False)
                    hr.read_eof_check()
                    if rec_count != entry_count:
                        raise ArchiveFormatError(
                            f"Footer entry count mismatch: header={rec_count} actual={entry_count}"
                        )
                    if rec_file_bytes != total_file_bytes:
                        raise ArchiveFormatError(
                            f"Footer total_file_bytes mismatch: header={rec_file_bytes} actual={total_file_bytes}"
                        )
                    if actual_digest != expected_content_digest:
                        raise ArchiveFormatError("Footer content SHA-256 mismatch")
                    uncompressed_bytes = hr.bytes_read
                    break

                entry_count += 1
                if entry_count > MAX_ENTRIES:
                    raise ArchiveFormatError(f"Entry count exceeds {MAX_ENTRIES}")

                if tag == TYPE_DIR:
                    if links_phase:
                        raise ArchiveFormatError("Links-last violation: DIR after link")
                    mode, plen = struct.unpack(">HH", hr.read_exact(4))
                    validate_mode(mode)
                    if plen == 0 or plen > MAX_PATH_BYTES:
                        raise ArchiveFormatError(f"Invalid dir path length: {plen}")
                    path = hr.read_exact(plen).decode("utf-8", errors="strict")
                    validate_rel_path(path)
                    if path in seen_paths:
                        raise ArchiveFormatError(f"Duplicate path: {path}")
                    seen_paths.add(path)
                    dir_count += 1
                    if on_entry is not None:
                        on_entry(TYPE_DIR, path, mode, "", None)

                elif tag == TYPE_FILE:
                    if links_phase:
                        raise ArchiveFormatError("Links-last violation: FILE after link")
                    mode, plen = struct.unpack(">HH", hr.read_exact(4))
                    validate_mode(mode)
                    if plen == 0 or plen > MAX_PATH_BYTES:
                        raise ArchiveFormatError(f"Invalid file path length: {plen}")
                    path = hr.read_exact(plen).decode("utf-8", errors="strict")
                    validate_rel_path(path)
                    if path in seen_paths:
                        raise ArchiveFormatError(f"Duplicate path: {path}")
                    (fsize,) = struct.unpack(">Q", hr.read_exact(8))
                    if fsize > MAX_SINGLE_FILE_BYTES:
                        raise ArchiveFormatError(f"Single file exceeds max size: {path} ({fsize})")
                    seen_paths.add(path)
                    reg_paths.add(path)
                    file_count += 1
                    total_file_bytes += fsize
                    buf: bytearray | None = bytearray() if (capture_file_bytes and capture_file_bytes(path)) else None
                    hr.stream_exact(fsize, buf.extend if buf is not None else None)
                    if on_entry is not None:
                        on_entry(TYPE_FILE, path, mode, "", bytes(buf) if buf is not None else None)

                elif tag == TYPE_HARDLINK:
                    links_phase = True
                    (plen,) = struct.unpack(">H", hr.read_exact(2))
                    if plen == 0 or plen > MAX_PATH_BYTES:
                        raise ArchiveFormatError(f"Invalid hardlink path length: {plen}")
                    path = hr.read_exact(plen).decode("utf-8", errors="strict")
                    validate_rel_path(path)
                    if path in seen_paths:
                        raise ArchiveFormatError(f"Duplicate path: {path}")
                    (tlen,) = struct.unpack(">H", hr.read_exact(2))
                    if tlen == 0 or tlen > MAX_LINK_TARGET_BYTES:
                        raise ArchiveFormatError(f"Invalid hardlink target length: {tlen}")
                    target = hr.read_exact(tlen).decode("utf-8", errors="strict")
                    validate_rel_path(target)
                    if target not in reg_paths:
                        raise ArchiveFormatError(
                            f"Hardlink target {target!r} is not an extracted regular file"
                        )
                    seen_paths.add(path)
                    hardlink_count += 1
                    if on_entry is not None:
                        on_entry(TYPE_HARDLINK, path, 0, target, None)

                elif tag == TYPE_SYMLINK:
                    links_phase = True
                    (plen,) = struct.unpack(">H", hr.read_exact(2))
                    if plen == 0 or plen > MAX_PATH_BYTES:
                        raise ArchiveFormatError(f"Invalid symlink path length: {plen}")
                    path = hr.read_exact(plen).decode("utf-8", errors="strict")
                    validate_rel_path(path)
                    if path in seen_paths:
                        raise ArchiveFormatError(f"Duplicate path: {path}")
                    (tlen,) = struct.unpack(">H", hr.read_exact(2))
                    if tlen == 0 or tlen > MAX_LINK_TARGET_BYTES:
                        raise ArchiveFormatError(f"Invalid symlink target length: {tlen}")
                    target = hr.read_exact(tlen).decode("utf-8", errors="strict")
                    validate_symlink_target(target)
                    seen_paths.add(path)
                    symlink_count += 1
                    if on_entry is not None:
                        on_entry(TYPE_SYMLINK, path, 0, target, None)

                else:
                    raise ArchiveFormatError(f"Unsupported or forbidden entry tag: 0x{tag:02x}")

        # Drain any trailing compressed bytes so full file SHA-256 is computed.
        while buffered.read(65536):
            pass

    compressed_sha256 = comp_hasher.hexdigest()
    if expected_sha256 is not None and compressed_sha256 != expected_sha256.strip().lower():
        raise ArchiveFormatError(
            f"Compressed archive SHA-256 mismatch: got {compressed_sha256}, expected {expected_sha256}"
        )

    return ArchiveStats(
        entry_count=entry_count,
        dir_count=dir_count,
        file_count=file_count,
        hardlink_count=hardlink_count,
        symlink_count=symlink_count,
        total_file_bytes=total_file_bytes,
        uncompressed_bytes=uncompressed_bytes,
        compressed_bytes=comp_size,
        compressed_sha256=compressed_sha256,
        content_sha256=actual_digest.hex(),
    )
