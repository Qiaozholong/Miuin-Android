#!/usr/bin/env python3
"""Prepare and build the offline ARM64 Ubuntu 24.04.3 + Python 3.12 rootfs archive.

Outputs:
  libs/rootfs.gz  (MIUINRF1 custom streaming GZIP archive, deterministic)

Inputs (downloaded into --cache-dir and strictly SHA-256 verified):
  - Ubuntu Base 24.04.3 arm64 tarball (SHA-256 pinned)
  - 14 Ubuntu 24.04 (noble) arm64/all Python 3.12 .deb packages (GPG-audited and SHA-256 pinned)

Optional cryptographic re-verification:
  --verify-gpg downloads `dists/noble/InRelease` and `main/binary-arm64/Packages.xz`,
  verifies `InRelease` with `gpgv` (Linux or WSL `ubuntu-archive-keyring.gpg`),
  and cross-checks every pinned `.deb` digest against the signed index.
"""

from __future__ import annotations

import argparse
import hashlib
import io
import lzma
import os
import posixpath
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.error
import urllib.request
from pathlib import Path
from typing import Iterator

try:
    from compression import zstd as _stdlib_zstd  # Python 3.14+
except ImportError:
    _stdlib_zstd = None

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from rootfs_format import (  # noqa: E402
    ArchiveEntry,
    TYPE_DIR,
    TYPE_FILE,
    TYPE_HARDLINK,
    TYPE_SYMLINK,
    sanitize_mode,
    validate_rel_path,
    verify_and_scan_archive,
    write_archive,
)
from rootfs_manifest import (  # noqa: E402
    PYTHON3_DEBS,
    PinnedFile,
    UBUNTU_BASE,
    UBUNTU_PACKAGES_XZ_REL,
    UBUNTU_PACKAGES_XZ_SHA256,
    UBUNTU_PACKAGES_XZ_SIZE,
    UBUNTU_PORTS_BASE,
    UBUNTU_SIGNING_KEY_FPR,
    UBUNTU_SUITE,
)

USER_AGENT = "miuin-android-prepare-rootfs/1.0"

# Usrmerge top-level symlink directories in Ubuntu 24.04.
USRMERGE_MAP = {
    "bin": "usr/bin",
    "lib": "usr/lib",
    "sbin": "usr/sbin",
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def ensure_pinned_file(
    item: PinnedFile,
    dest_path: Path,
    *,
    timeout: float,
    offline: bool,
) -> Path:
    dest_path.parent.mkdir(parents=True, exist_ok=True)
    if dest_path.is_file():
        actual_size = dest_path.stat().st_size
        if actual_size == item.size and sha256_file(dest_path) == item.sha256:
            return dest_path
        if offline:
            raise ValueError(
                f"Cached file failed verification in --offline mode: {dest_path}"
            )
        dest_path.unlink()

    if offline:
        raise FileNotFoundError(
            f"Missing cached file in --offline mode: {dest_path} (expected {item.url})"
        )

    print(f"[FETCH] {item.url}")
    fd, tmp_name = tempfile.mkstemp(
        prefix=f".{dest_path.name}.", suffix=".tmp", dir=str(dest_path.parent)
    )
    tmp_path = Path(tmp_name)
    try:
        req = urllib.request.Request(item.url, headers={"User-Agent": USER_AGENT})
        digest = hashlib.sha256()
        total = 0
        with os.fdopen(fd, "wb") as out_fh:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > item.size + 1024 * 1024:
                        raise ValueError(
                            f"Download exceeded expected size for {item.name}: {total} > {item.size}"
                        )
                    out_fh.write(chunk)
                    digest.update(chunk)
        actual_sha = digest.hexdigest()
        if total != item.size:
            raise ValueError(
                f"Size mismatch for {item.name}: got {total}, expected {item.size}"
            )
        if actual_sha != item.sha256:
            raise ValueError(
                f"SHA-256 mismatch for {item.name}: got {actual_sha}, expected {item.sha256}"
            )
        os.replace(tmp_path, dest_path)
    except Exception:
        try:
            if tmp_path.exists():
                tmp_path.unlink()
        except OSError:
            pass
        raise
    return dest_path


def _to_wsl_path(path: Path) -> str:
    resolved = path.resolve()
    drive = resolved.drive.rstrip(":").lower()
    rest = resolved.as_posix().split(":", 1)[1]
    return f"/mnt/{drive}{rest}"


def verify_ubuntu_apt_signature(cache_dir: Path, *, timeout: float, offline: bool) -> None:
    """Verify Ubuntu noble InRelease via gpgv and cross-check all pinned .deb hashes."""
    apt_dir = cache_dir / "apt"
    apt_dir.mkdir(parents=True, exist_ok=True)
    inrelease_path = apt_dir / f"{UBUNTU_SUITE}-InRelease"
    packages_path = apt_dir / f"{UBUNTU_SUITE}-Packages.xz"

    if not inrelease_path.is_file():
        if offline:
            raise FileNotFoundError(f"Missing {inrelease_path} in --offline mode")
        url = f"{UBUNTU_PORTS_BASE}/dists/{UBUNTU_SUITE}/InRelease"
        print(f"[FETCH] {url}")
        req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            inrelease_path.write_bytes(resp.read())

    keyring = "/usr/share/keyrings/ubuntu-archive-keyring.gpg"
    if os.name == "nt":
        cmd = ["wsl", "--", "gpgv", "--keyring", keyring, _to_wsl_path(inrelease_path)]
    else:
        cmd = ["gpgv", "--keyring", keyring, str(inrelease_path)]

    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode != 0:
        raise RuntimeError(
            f"gpgv verification failed (rc={proc.returncode}):\n{proc.stderr or proc.stdout}"
        )
    gpg_out = (proc.stderr or "") + (proc.stdout or "")
    if UBUNTU_SIGNING_KEY_FPR not in gpg_out:
        raise RuntimeError(
            f"Unexpected signing key in gpgv output (expected {UBUNTU_SIGNING_KEY_FPR}):\n{gpg_out}"
        )
    print(f"[GPG OK] Verified {UBUNTU_SUITE}/InRelease with key {UBUNTU_SIGNING_KEY_FPR}")

    # Parse signed SHA256 section for main/binary-arm64/Packages.xz
    in_sha256 = False
    signed_sha = None
    signed_size = None
    for line in inrelease_path.read_text(encoding="utf-8").splitlines():
        if line.startswith("SHA256:"):
            in_sha256 = True
            continue
        if in_sha256:
            if not line.startswith(" "):
                break
            parts = line.split()
            if len(parts) == 3 and parts[2] == UBUNTU_PACKAGES_XZ_REL:
                signed_sha, signed_size = parts[0], int(parts[1])
                break
    if signed_sha != UBUNTU_PACKAGES_XZ_SHA256 or signed_size != UBUNTU_PACKAGES_XZ_SIZE:
        raise RuntimeError(
            f"InRelease Packages.xz digest mismatch: got ({signed_sha}, {signed_size})"
        )

    if not packages_path.is_file():
        if offline:
            raise FileNotFoundError(f"Missing {packages_path} in --offline mode")
        url = f"{UBUNTU_PORTS_BASE}/dists/{UBUNTU_SUITE}/{UBUNTU_PACKAGES_XZ_REL}"
        print(f"[FETCH] {url}")
        req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            packages_path.write_bytes(resp.read())

    if packages_path.stat().st_size != signed_size or sha256_file(packages_path) != signed_sha:
        raise RuntimeError("Packages.xz failed SHA-256 check against signed InRelease")

    text = lzma.open(packages_path, "rt", encoding="utf-8").read()
    index: dict[str, dict[str, str]] = {}
    for block in text.strip().split("\n\n"):
        rec: dict[str, str] = {}
        for line in block.splitlines():
            if ": " in line and not line.startswith(" "):
                k, v = line.split(": ", 1)
                rec[k] = v
        if "Package" in rec:
            index[rec["Package"]] = rec

    for deb in PYTHON3_DEBS:
        rec = index.get(deb.name)
        if rec is None:
            raise RuntimeError(f"Package {deb.name} missing from signed Packages.xz")
        if (
            rec.get("Version") != deb.version
            or rec.get("Filename") != deb.pool_path
            or int(rec.get("Size", "-1")) != deb.size
            or rec.get("SHA256") != deb.sha256
        ):
            raise RuntimeError(f"Pinned metadata mismatch for {deb.name} vs signed Packages.xz")
    print(f"[GPG OK] All {len(PYTHON3_DEBS)} pinned .deb digests match signed {UBUNTU_SUITE} index")


def _iter_ar_members(data: bytes) -> Iterator[tuple[str, bytes]]:
    if len(data) < 8 or data[:8] != b"!<arch>\n":
        raise ValueError("Invalid .deb (not an ar archive)")
    pos = 8
    while pos < len(data):
        if pos + 60 > len(data):
            raise ValueError("Truncated ar member header")
        hdr = data[pos : pos + 60]
        if hdr[58:60] != b"`\n":
            raise ValueError(f"Corrupt ar header magic at offset {pos}")
        name = hdr[:16].decode("ascii").strip().rstrip("/")
        size = int(hdr[48:58].decode("ascii").strip())
        pos += 60
        if pos + size > len(data):
            raise ValueError(f"Truncated ar member payload for {name}")
        payload = data[pos : pos + size]
        pos += size + (size % 2)
        yield name, payload


def _decompress_zstd(payload: bytes) -> bytes:
    if _stdlib_zstd is not None:
        return _stdlib_zstd.decompress(payload)
    try:
        import zstandard  # type: ignore

        return zstandard.ZstdDecompressor().decompress(payload)
    except ImportError:
        pass
    zstd_bin = shutil.which("zstd")
    if zstd_bin:
        proc = subprocess.run([zstd_bin, "-d", "-c"], input=payload, capture_output=True)
        if proc.returncode == 0:
            return proc.stdout
    raise RuntimeError(
        "Cannot decompress .tar.zst: require Python 3.14+ (compression.zstd), "
        "zstandard package, or zstd CLI."
    )


def _open_deb_data_tar(deb_path: Path) -> tarfile.TarFile:
    raw = deb_path.read_bytes()
    for name, payload in _iter_ar_members(raw):
        if name == "data.tar.zst":
            return tarfile.open(fileobj=io.BytesIO(_decompress_zstd(payload)), mode="r:")
        if name == "data.tar.xz":
            return tarfile.open(fileobj=io.BytesIO(payload), mode="r:xz")
        if name == "data.tar.gz":
            return tarfile.open(fileobj=io.BytesIO(payload), mode="r:gz")
        if name == "data.tar":
            return tarfile.open(fileobj=io.BytesIO(payload), mode="r:")
    raise ValueError(f"No data.tar.* member found in {deb_path}")


def _normalize_tar_path(raw_name: str, *, apply_usrmerge: bool) -> str:
    p = raw_name.replace("\\", "/")
    while p.startswith("./"):
        p = p[2:]
    p = p.lstrip("/").rstrip("/")
    if not p or p == ".":
        return ""
    norm = posixpath.normpath(p)
    if norm == "." or norm.startswith("../") or norm == "..":
        raise ValueError(f"Unsafe tar member path: {raw_name!r}")
    if apply_usrmerge:
        head, sep, tail = norm.partition("/")
        if head in USRMERGE_MAP and sep:
            norm = f"{USRMERGE_MAP[head]}/{tail}"
    validate_rel_path(norm)
    return norm


def _ensure_parent_dirs(tree: dict[str, ArchiveEntry], path: str) -> None:
    parts = path.split("/")
    for i in range(1, len(parts)):
        parent = "/".join(parts[:i])
        existing = tree.get(parent)
        if existing is None:
            tree[parent] = ArchiveEntry(kind=TYPE_DIR, path=parent, mode=0o755)
        elif existing.kind != TYPE_DIR:
            raise ValueError(
                f"Cannot create parent directory {parent!r} for {path!r}: "
                f"occupied by kind={existing.kind}"
            )


def _merge_tar(
    tree: dict[str, ArchiveEntry],
    tf: tarfile.TarFile,
    *,
    source_label: str,
    apply_usrmerge: bool,
) -> tuple[int, int]:
    added = 0
    skipped_special = 0
    for member in tf.getmembers():
        # Explicitly omit special devices (char, block, FIFO, etc.).
        if member.ischr() or member.isblk() or member.isfifo():
            skipped_special += 1
            continue
        if not (member.isdir() or member.isreg() or member.issym() or member.islnk()):
            skipped_special += 1
            continue

        path = _normalize_tar_path(member.name, apply_usrmerge=apply_usrmerge)
        if not path:
            continue

        # In overlay .debs, skip bare top-level usrmerge dir entries (bin/lib/sbin)
        # that would clobber the base rootfs usrmerge symlinks.
        if apply_usrmerge and path in USRMERGE_MAP and member.isdir():
            existing = tree.get(path)
            if existing is not None and existing.kind == TYPE_SYMLINK:
                continue

        _ensure_parent_dirs(tree, path)

        if member.isdir():
            mode = sanitize_mode(member.mode)
            if (mode & 0o700) == 0:
                mode |= 0o700
            existing = tree.get(path)
            if existing is None:
                tree[path] = ArchiveEntry(kind=TYPE_DIR, path=path, mode=mode)
                added += 1
            elif existing.kind != TYPE_DIR:
                raise ValueError(
                    f"[{source_label}] Directory {path!r} conflicts with existing kind={existing.kind}"
                )
        elif member.isreg():
            mode = sanitize_mode(member.mode)
            ef = tf.extractfile(member)
            data = ef.read() if ef is not None else b""
            tree[path] = ArchiveEntry(kind=TYPE_FILE, path=path, mode=mode, data=data)
            added += 1
        elif member.islnk():
            target = _normalize_tar_path(member.linkname, apply_usrmerge=apply_usrmerge)
            if not target:
                raise ValueError(f"[{source_label}] Empty hardlink target for {path!r}")
            tree[path] = ArchiveEntry(kind=TYPE_HARDLINK, path=path, target=target)
            added += 1
        elif member.issym():
            target = member.linkname
            if not target:
                raise ValueError(f"[{source_label}] Empty symlink target for {path!r}")
            tree[path] = ArchiveEntry(kind=TYPE_SYMLINK, path=path, target=target)
            added += 1

    return added, skipped_special


def _apply_rootfs_post_overlay(tree: dict[str, ArchiveEntry]) -> None:
    """Apply minimal deterministic configuration equivalent to offline dpkg postinst."""
    # 1. Guest /workspace mountpoint required by LinuxInstaller / LinuxRunner contract.
    if "workspace" not in tree:
        tree["workspace"] = ArchiveEntry(kind=TYPE_DIR, path="workspace", mode=0o755)

    # 2. Local dist-packages directory created by python3.12-minimal postinst.
    for d in (
        "usr/local",
        "usr/local/lib",
        "usr/local/lib/python3.12",
        "usr/local/lib/python3.12/dist-packages",
        "etc/python3",
        "var/lib/python",
    ):
        _ensure_parent_dirs(tree, d)
        if d not in tree:
            tree[d] = ArchiveEntry(kind=TYPE_DIR, path=d, mode=0o755)

    # 3. Ensure /etc/python3.12/sitecustomize.py exists so symlink is never dangling.
    if "etc/python3.12/sitecustomize.py" not in tree:
        _ensure_parent_dirs(tree, "etc/python3.12/sitecustomize.py")
        tree["etc/python3.12/sitecustomize.py"] = ArchiveEntry(
            kind=TYPE_FILE,
            path="etc/python3.12/sitecustomize.py",
            mode=0o644,
            data=b"# Empty sitecustomize.py\n",
        )

    # 4. /etc/python3/debian_config (python3 postinst).
    if "etc/python3/debian_config" not in tree:
        tree["etc/python3/debian_config"] = ArchiveEntry(
            kind=TYPE_FILE,
            path="etc/python3/debian_config",
            mode=0o644,
            data=b"[DEFAULT]\nbyte-compile = standard\n",
        )

    # 5. /etc/hosts (netbase postinst) if empty or absent.
    existing_hosts = tree.get("etc/hosts")
    if existing_hosts is None or (
        existing_hosts.kind == TYPE_FILE and len(existing_hosts.data) == 0
    ):
        tree["etc/hosts"] = ArchiveEntry(
            kind=TYPE_FILE,
            path="etc/hosts",
            mode=0o644,
            data=(
                b"127.0.0.1\tlocalhost\n"
                b"::1\t\tlocalhost ip6-localhost ip6-loopback\n"
                b"ff02::1\t\tip6-allnodes\n"
                b"ff02::2\t\tip6-allrouters\n"
            ),
        )

    # 6. Default UTC timezone (tzdata postinst) if absent.
    if "etc/localtime" not in tree:
        tree["etc/localtime"] = ArchiveEntry(
            kind=TYPE_SYMLINK,
            path="etc/localtime",
            target="../usr/share/zoneinfo/Etc/UTC",
        )
    if "etc/timezone" not in tree:
        tree["etc/timezone"] = ArchiveEntry(
            kind=TYPE_FILE,
            path="etc/timezone",
            mode=0o644,
            data=b"Etc/UTC\n",
        )


def build_rootfs(
    *,
    cache_dir: Path,
    output_path: Path,
    timeout: float,
    offline: bool,
    verify_gpg: bool,
    compresslevel: int,
) -> int:
    if verify_gpg:
        verify_ubuntu_apt_signature(cache_dir, timeout=timeout, offline=offline)

    base_path = ensure_pinned_file(
        UBUNTU_BASE,
        cache_dir / UBUNTU_BASE.name,
        timeout=timeout,
        offline=offline,
    )
    print(f"[OK] Ubuntu Base verified: {base_path.name} ({UBUNTU_BASE.sha256[:16]}...)")

    debs_dir = cache_dir / "debs"
    deb_paths: list[tuple[PinnedFile, Path]] = []
    for deb in PYTHON3_DEBS:
        deb_file = debs_dir / Path(deb.pool_path).name
        ensure_pinned_file(deb, deb_file, timeout=timeout, offline=offline)
        deb_paths.append((deb, deb_file))
    print(f"[OK] All {len(deb_paths)} Ubuntu noble Python 3.12 .deb packages verified")

    tree: dict[str, ArchiveEntry] = {}

    with tarfile.open(base_path, "r:gz") as base_tf:
        base_added, base_skipped = _merge_tar(
            tree, base_tf, source_label=UBUNTU_BASE.name, apply_usrmerge=False
        )
    print(f"[MERGE] Base rootfs: {base_added} entries (skipped {base_skipped} special devices)")

    overlay_total = 0
    overlay_skipped = 0
    for deb, deb_file in deb_paths:
        with _open_deb_data_tar(deb_file) as deb_tf:
            n_add, n_skip = _merge_tar(
                tree, deb_tf, source_label=deb.name, apply_usrmerge=True
            )
            overlay_total += n_add
            overlay_skipped += n_skip
    print(
        f"[MERGE] Python 3.12 overlay: {overlay_total} entries from {len(deb_paths)} .debs "
        f"(skipped {overlay_skipped} special devices)"
    )

    _apply_rootfs_post_overlay(tree)

    # Sanity check critical paths before packing.
    required_paths = (
        "usr/bin/python3",
        "usr/bin/python3.12",
        "usr/lib/python3.12/json/__init__.py",
        "usr/lib/python3.12/csv.py",
        "usr/lib/aarch64-linux-gnu/libexpat.so.1",
        "usr/lib/aarch64-linux-gnu/libc.so.6",
        "usr/lib/ld-linux-aarch64.so.1",
        "bin",
        "lib",
        "etc/os-release",
        "workspace",
    )
    missing = [p for p in required_paths if p not in tree]
    if missing:
        raise RuntimeError(f"Merged rootfs missing required paths: {missing}")

    print(f"[PACK] Writing {output_path} (compresslevel={compresslevel})...")
    stats = write_archive(output_path, tree.values(), compresslevel=compresslevel)

    # Immediately stream-verify the written archive end-to-end.
    verified = verify_and_scan_archive(output_path, expected_sha256=stats.compressed_sha256)
    assert verified.content_sha256 == stats.content_sha256
    assert verified.entry_count == stats.entry_count

    print(f"[OK] Built and verified {output_path}")
    print(f"     Format:           MIUINRF1 v1 (streaming GZIP)")
    print(
        f"     Entries:          {stats.entry_count} "
        f"(dirs={stats.dir_count}, files={stats.file_count}, "
        f"hardlinks={stats.hardlink_count}, symlinks={stats.symlink_count})"
    )
    print(f"     File bytes:       {stats.total_file_bytes:,} bytes")
    print(f"     Uncompressed:     {stats.uncompressed_bytes:,} bytes")
    print(f"     Compressed:       {stats.compressed_bytes:,} bytes ({stats.compressed_bytes / (1024 * 1024):.2f} MiB)")
    print(f"     rootfs.gz SHA256: {stats.compressed_sha256}")
    print(f"     Content SHA256:   {stats.content_sha256}")
    return 0


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    project_root = SCRIPT_DIR.parent
    default_output = project_root / "libs" / "rootfs.gz"
    default_cache = project_root.parent / "work-rootfs"

    parser = argparse.ArgumentParser(
        description="Build offline ARM64 Ubuntu 24.04.3 + Python 3.12 rootfs archive (libs/rootfs.gz)."
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=default_output,
        help=f"Output archive path (default: {default_output})",
    )
    parser.add_argument(
        "--cache-dir",
        type=Path,
        default=default_cache,
        help=f"Cache directory for downloaded base tarball and .debs (default: {default_cache})",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=120.0,
        help="HTTP download timeout in seconds (default: 120)",
    )
    parser.add_argument(
        "--compresslevel",
        type=int,
        default=6,
        choices=range(1, 10),
        help="GZIP compression level 1..9 (default: 6)",
    )
    parser.add_argument(
        "--offline",
        action="store_true",
        help="Do not download anything; require all pinned inputs in --cache-dir",
    )
    parser.add_argument(
        "--verify-gpg",
        action="store_true",
        help="Also verify Ubuntu noble InRelease signature via gpgv (Linux/WSL)",
    )
    parser.add_argument(
        "--verify-only",
        action="store_true",
        help="Verify an existing --output archive without rebuilding",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    if args.verify_only:
        if not args.output.is_file():
            print(f"[FAIL] Archive not found: {args.output}", file=sys.stderr)
            return 1
        stats = verify_and_scan_archive(args.output)
        print(f"[OK] Verified {args.output}")
        print(
            f"     Entries:          {stats.entry_count} "
            f"(dirs={stats.dir_count}, files={stats.file_count}, "
            f"hardlinks={stats.hardlink_count}, symlinks={stats.symlink_count})"
        )
        print(f"     Compressed:       {stats.compressed_bytes:,} bytes")
        print(f"     rootfs.gz SHA256: {stats.compressed_sha256}")
        print(f"     Content SHA256:   {stats.content_sha256}")
        return 0

    try:
        return build_rootfs(
            cache_dir=args.cache_dir.resolve(),
            output_path=args.output.resolve(),
            timeout=args.timeout,
            offline=args.offline,
            verify_gpg=args.verify_gpg,
            compresslevel=args.compresslevel,
        )
    except (urllib.error.URLError, OSError, ValueError, RuntimeError) as exc:
        print(f"[FAIL] {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
