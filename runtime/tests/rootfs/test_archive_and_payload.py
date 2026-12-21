#!/usr/bin/env python3
"""Independent archive format, builder, and ARM64 Ubuntu + Python3 payload tests."""

from __future__ import annotations

import argparse
import ast
import hashlib
import os
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent.parent
TOOLS_DIR = PROJECT_ROOT / "tools"
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from rootfs_format import (  # noqa: E402
    ArchiveEntry,
    ArchiveFormatError,
    TYPE_DIR,
    TYPE_FILE,
    TYPE_HARDLINK,
    TYPE_SYMLINK,
    sanitize_mode,
    validate_mode,
    validate_rel_path,
    verify_and_scan_archive,
    write_archive,
)


def assert_raises(exc_type: type[BaseException], fn, *args, **kwargs) -> None:
    try:
        fn(*args, **kwargs)
    except exc_type:
        return
    except Exception as e:
        raise AssertionError(f"Expected {exc_type.__name__}, got {type(e).__name__}: {e}") from e
    raise AssertionError(f"Expected {exc_type.__name__}, but no exception was raised")


def test_format_roundtrip_and_determinism() -> None:
    with tempfile.TemporaryDirectory(prefix="miuin-rf-fmt-") as td:
        tmp = Path(td)
        entries = [
            ArchiveEntry(kind=TYPE_SYMLINK, path="bin", target="usr/bin"),
            ArchiveEntry(kind=TYPE_FILE, path="usr/bin/hello.py", mode=0o755, data=b"print(40 + 2)\n"),
            ArchiveEntry(kind=TYPE_HARDLINK, path="usr/bin/hello2.py", target="usr/bin/hello.py"),
            ArchiveEntry(kind=TYPE_DIR, path="usr", mode=0o755),
            ArchiveEntry(kind=TYPE_DIR, path="usr/bin", mode=0o755),
            ArchiveEntry(kind=TYPE_DIR, path="workspace", mode=0o755),
        ]
        a1 = tmp / "a1.gz"
        a2 = tmp / "a2.gz"
        s1 = write_archive(a1, entries)
        s2 = write_archive(a2, list(reversed(entries)))

        assert a1.read_bytes() == a2.read_bytes(), "Archive output must be deterministic"
        assert s1.compressed_sha256 == s2.compressed_sha256
        assert s1.content_sha256 == s2.content_sha256
        assert s1.entry_count == 6
        assert s1.dir_count == 3
        assert s1.file_count == 1
        assert s1.hardlink_count == 1
        assert s1.symlink_count == 1

        seen_order: list[tuple[int, str, int, str]] = []
        v = verify_and_scan_archive(
            a1,
            expected_sha256=s1.compressed_sha256,
            on_entry=lambda k, p, m, t, _d: seen_order.append((k, p, m, t)),
        )
        assert v == s1
        # Verify strict phase order: dirs -> files -> hardlinks -> symlinks
        kinds = [x[0] for x in seen_order]
        assert kinds == [TYPE_DIR, TYPE_DIR, TYPE_DIR, TYPE_FILE, TYPE_HARDLINK, TYPE_SYMLINK], kinds
    print("[PASS] format roundtrip, links-last order, and determinism")


def test_format_validation_rules() -> None:
    # Mode sanitization and validation
    assert sanitize_mode(0o104755) == 0o755
    assert sanitize_mode(0o042755) == 0o755
    assert sanitize_mode(0o041777) == 0o777
    assert validate_mode(0o755) == 0o755
    assert_raises(ArchiveFormatError, validate_mode, 0o4755)
    assert_raises(ArchiveFormatError, validate_mode, 0o2755)
    assert_raises(ArchiveFormatError, validate_mode, 0o1777)
    assert_raises(ArchiveFormatError, validate_mode, -1)

    # Path validation
    for bad in ("", "/etc/passwd", "etc/", "../evil", "a/../b", "a/./b", "a//b", "a\\b", "a\x00b"):
        assert_raises(ArchiveFormatError, validate_rel_path, bad)

    # Duplicate path & bad hardlink target rejected by writer
    with tempfile.TemporaryDirectory(prefix="miuin-rf-val-") as td:
        tmp = Path(td)
        assert_raises(
            ArchiveFormatError,
            write_archive,
            tmp / "dup.gz",
            [
                ArchiveEntry(kind=TYPE_FILE, path="a", mode=0o644, data=b"1"),
                ArchiveEntry(kind=TYPE_FILE, path="a", mode=0o644, data=b"2"),
            ],
        )
        assert_raises(
            ArchiveFormatError,
            write_archive,
            tmp / "badhl.gz",
            [
                ArchiveEntry(kind=TYPE_DIR, path="d", mode=0o755),
                ArchiveEntry(kind=TYPE_HARDLINK, path="h", target="d"),
            ],
        )
    print("[PASS] mode, path, duplicate, and hardlink validation rules")


def _parse_elf64(data: bytes) -> dict[str, object] | None:
    if len(data) < 64 or data[:4] != b"\x7fELF":
        return None
    ei_class, ei_data = data[4], data[5]
    if ei_class != 2 or ei_data != 1:
        return {"class": ei_class, "data": ei_data}
    _e_type, e_machine = struct.unpack_from("<HH", data, 16)
    e_phoff, e_shoff = struct.unpack_from("<QQ", data, 32)
    e_phentsize, e_phnum, e_shentsize, e_shnum, _e_shstrndx = struct.unpack_from("<HHHHH", data, 54)
    interp = None
    needed: list[str] = []
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, _flags, p_offset, _vaddr, _paddr, p_filesz, _memsz, _align = struct.unpack_from(
            "<IIQQQQQQ", data, off
        )
        if p_type == 3:
            interp = data[p_offset : p_offset + p_filesz].rstrip(b"\x00").decode("ascii", "replace")
    shs = [
        struct.unpack_from("<IIQQQQIIQQ", data, e_shoff + i * e_shentsize)
        for i in range(e_shnum)
    ]
    for sh in shs:
        if sh[1] == 6 and sh[9] > 0:
            strtab_sh = shs[sh[6]]
            strtab = data[strtab_sh[4] : strtab_sh[4] + strtab_sh[5]]
            for d_off in range(sh[4], sh[4] + sh[5], sh[9]):
                d_tag, d_val = struct.unpack_from("<qQ", data, d_off)
                if d_tag == 0:
                    break
                if d_tag == 1:
                    end = strtab.index(b"\x00", d_val)
                    needed.append(strtab[d_val:end].decode("ascii", "replace"))
    return {"machine": e_machine, "interp": interp, "needed": needed}


def test_real_rootfs_archive_and_payload(archive_path: Path) -> None:
    assert archive_path.is_file(), f"Missing built rootfs archive: {archive_path}"

    entries: dict[str, tuple[int, int, str]] = {}
    captured: dict[str, bytes] = {}

    # Capture key ELFs, config files, and Python stdlib modules for deep payload inspection.
    interesting_exact = {
        "etc/os-release",
        "usr/lib/os-release",
        "etc/hosts",
        "etc/timezone",
        "etc/python3.12/sitecustomize.py",
        "usr/bin/python3.12",
        "usr/bin/dash",
        "usr/bin/bash",
        "usr/lib/python3.12/json/__init__.py",
        "usr/lib/python3.12/json/decoder.py",
        "usr/lib/python3.12/json/encoder.py",
        "usr/lib/python3.12/csv.py",
        "usr/lib/python3.12/io.py",
        "usr/lib/python3.12/os.py",
        "usr/lib/python3.12/pathlib.py",
        "usr/lib/python3.12/decimal.py",
        "usr/lib/python3.12/fractions.py",
        "usr/lib/python3.12/statistics.py",
        "usr/lib/python3.12/shutil.py",
        "usr/lib/python3.12/tempfile.py",
        "usr/lib/python3.12/site.py",
        "usr/lib/python3.12/encodings/utf_8.py",
    }

    def want_bytes(path: str) -> bool:
        return path in interesting_exact or (
            path.startswith("usr/lib/python3.12/lib-dynload/") and path.endswith(".so")
        )

    def on_entry(kind: int, path: str, mode: int, target: str, data: bytes | None) -> None:
        assert (mode & ~0o0777) == 0, f"Privileged mode leaked: {path} {oct(mode)}"
        entries[path] = (kind, mode, target)
        if data is not None:
            captured[path] = data

    stats = verify_and_scan_archive(
        archive_path,
        on_entry=on_entry,
        capture_file_bytes=want_bytes,
    )
    assert stats.entry_count > 4000, f"Unexpectedly small rootfs: {stats.entry_count}"
    assert stats.file_count > 3000
    assert stats.hardlink_count >= 2
    assert stats.symlink_count >= 200

    # 1. Verify Ubuntu 24.04.3 Base identity and workspace mountpoint
    os_rel = (captured.get("etc/os-release") or captured.get("usr/lib/os-release") or b"").decode("utf-8")
    assert "24.04.3 LTS" in os_rel, f"Unexpected os-release: {os_rel}"
    assert entries.get("workspace") == (TYPE_DIR, 0o755, "")
    assert entries.get("bin") == (TYPE_SYMLINK, 0, "usr/bin")
    assert entries.get("lib") == (TYPE_SYMLINK, 0, "usr/lib")
    assert entries.get("sbin") == (TYPE_SYMLINK, 0, "usr/sbin")

    # 2. Verify Python 3.12 binary, symlink, executable modes, and stdlib files
    assert entries.get("usr/bin/python3") == (TYPE_SYMLINK, 0, "python3.12")
    assert entries["usr/bin/python3.12"][0] == TYPE_FILE
    assert (entries["usr/bin/python3.12"][1] & 0o111) == 0o111, "python3.12 must be executable"
    assert entries["usr/bin/dash"][0] == TYPE_FILE
    assert (entries["usr/bin/dash"][1] & 0o111) == 0o111

    for py_mod in (
        "usr/lib/python3.12/json/__init__.py",
        "usr/lib/python3.12/json/decoder.py",
        "usr/lib/python3.12/json/encoder.py",
        "usr/lib/python3.12/csv.py",
        "usr/lib/python3.12/io.py",
        "usr/lib/python3.12/os.py",
        "usr/lib/python3.12/pathlib.py",
        "usr/lib/python3.12/decimal.py",
        "usr/lib/python3.12/fractions.py",
        "usr/lib/python3.12/statistics.py",
        "usr/lib/python3.12/shutil.py",
        "usr/lib/python3.12/tempfile.py",
        "usr/lib/python3.12/site.py",
        "usr/lib/python3.12/encodings/utf_8.py",
        "etc/python3.12/sitecustomize.py",
    ):
        assert py_mod in captured, f"Missing Python stdlib module: {py_mod}"
        ast.parse(captured[py_mod].decode("utf-8"), filename=py_mod)

    # 3. Verify all shared libs needed by python3.12, dash, bash, and lib-dynload/*.so exist in rootfs
    avail_libs = {
        p.rsplit("/", 1)[-1]
        for p in entries
        if p.startswith("usr/lib/aarch64-linux-gnu/") or p.startswith("usr/lib/")
    }
    dynload_sos = [p for p in captured if p.startswith("usr/lib/python3.12/lib-dynload/")]
    assert len(dynload_sos) >= 20, f"Too few lib-dynload modules: {len(dynload_sos)}"
    assert any("_json." in p for p in dynload_sos), "Missing _json C extension"

    for elf_path in ["usr/bin/python3.12", "usr/bin/dash", "usr/bin/bash"] + sorted(dynload_sos):
        info = _parse_elf64(captured[elf_path])
        assert info is not None and info.get("machine") == 183, f"Not AArch64 ELF: {elf_path} -> {info}"
        if elf_path in ("usr/bin/python3.12", "usr/bin/dash", "usr/bin/bash"):
            assert info["interp"] == "/lib/ld-linux-aarch64.so.1", f"Bad interp for {elf_path}: {info['interp']}"
        missing = [lib for lib in info["needed"] if lib not in avail_libs]
        assert not missing, f"Unresolved DT_NEEDED for {elf_path}: {missing}"

    # Verify dynamic linker target chain resolves inside rootfs
    assert "usr/lib/ld-linux-aarch64.so.1" in entries
    assert "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1" in entries

    print(
        f"[PASS] real rootfs archive & payload audit "
        f"(entries={stats.entry_count}, compressed={stats.compressed_bytes:,}B, "
        f"dynload_sos={len(dynload_sos)}, all AArch64 DT_NEEDED resolved)"
    )


def _to_wsl_path(path: Path) -> str:
    resolved = path.resolve()
    drive = resolved.drive.rstrip(":").lower()
    rest = resolved.as_posix().split(":", 1)[1]
    return f"/mnt/{drive}{rest}"


def test_wsl_posix_extraction(archive_path: Path) -> None:
    """Extract libs/rootfs.gz on a real POSIX Linux filesystem (WSL /tmp) and audit modes/links/ELFs."""
    if os.name == "nt" and shutil.which("wsl") is None:
        print("[SKIP] WSL not available for POSIX extraction test")
        return

    posix_script = r"""
import gzip, hashlib, os, shutil, stat, struct, subprocess, sys, tempfile

archive = sys.argv[1]
tmp = tempfile.mkdtemp(prefix="miuin-rootfs-posix-")
try:
    with gzip.open(archive, "rb") as gz:
        h = hashlib.sha256()
        def rx(n, upd=True):
            b = gz.read(n)
            assert len(b) == n, f"short read {len(b)} != {n}"
            if upd: h.update(b)
            return b
        hdr = rx(16)
        magic, ver, flags, res = struct.unpack(">8sHHI", hdr)
        assert magic == b"MIUINRF1" and ver == 1 and flags == 0 and res == 0
        count = 0
        fbytes = 0
        links_started = False
        while True:
            tag = rx(1)[0]
            if tag == 0xFF:
                rc, rf = struct.unpack(">IQ", rx(12))
                actual = h.digest()
                expected = rx(32, upd=False)
                assert gz.read(1) == b"", "trailing uncompressed data"
                assert rc == count and rf == fbytes and actual == expected
                break
            count += 1
            if tag == 1:
                assert not links_started
                mode, plen = struct.unpack(">HH", rx(4))
                assert (mode & ~0o777) == 0
                rel = rx(plen).decode("utf-8")
                dst = os.path.join(tmp, rel)
                os.makedirs(dst, exist_ok=True)
                os.chmod(dst, mode)
            elif tag == 2:
                assert not links_started
                mode, plen = struct.unpack(">HH", rx(4))
                assert (mode & ~0o777) == 0
                rel = rx(plen).decode("utf-8")
                (sz,) = struct.unpack(">Q", rx(8))
                dst = os.path.join(tmp, rel)
                os.makedirs(os.path.dirname(dst), exist_ok=True)
                with open(dst, "wb") as out:
                    rem = sz
                    while rem > 0:
                        chunk = rx(min(rem, 65536))
                        out.write(chunk)
                        rem -= len(chunk)
                os.chmod(dst, mode)
                fbytes += sz
            elif tag == 3:
                links_started = True
                (plen,) = struct.unpack(">H", rx(2))
                rel = rx(plen).decode("utf-8")
                (tlen,) = struct.unpack(">H", rx(2))
                tgt = rx(tlen).decode("utf-8")
                dst = os.path.join(tmp, rel)
                os.makedirs(os.path.dirname(dst), exist_ok=True)
                os.link(os.path.join(tmp, tgt), dst)
            elif tag == 4:
                links_started = True
                (plen,) = struct.unpack(">H", rx(2))
                rel = rx(plen).decode("utf-8")
                (tlen,) = struct.unpack(">H", rx(2))
                tgt = rx(tlen).decode("utf-8")
                dst = os.path.join(tmp, rel)
                os.makedirs(os.path.dirname(dst), exist_ok=True)
                os.symlink(tgt, dst)
            else:
                raise AssertionError(f"bad tag {tag}")

    # Audit extracted POSIX filesystem
    walked = 0
    for root, dirs, files in os.walk(tmp, followlinks=False):
        for name in dirs + files:
            p = os.path.join(root, name)
            st = os.lstat(p)
            walked += 1
            if not stat.S_ISLNK(st.st_mode):
                assert (st.st_mode & 0o7000) == 0, f"special bit on {p}: {oct(st.st_mode)}"
            assert not (stat.S_ISCHR(st.st_mode) or stat.S_ISBLK(st.st_mode) or stat.S_ISFIFO(st.st_mode) or stat.S_ISSOCK(st.st_mode)), f"special device: {p}"

    assert walked == count, f"walked={walked} != count={count}"
    assert os.readlink(os.path.join(tmp, "bin")) == "usr/bin"
    assert os.readlink(os.path.join(tmp, "usr/bin/python3")) == "python3.12"
    assert os.path.isdir(os.path.join(tmp, "workspace"))
    # Verify hardlinks share exact POSIX inode
    st_perl = os.lstat(os.path.join(tmp, "usr/bin/perl"))
    st_perl_hl = os.lstat(os.path.join(tmp, "usr/bin/perl5.38.2"))
    assert st_perl.st_ino == st_perl_hl.st_ino and st_perl.st_nlink == 2
    st_py = os.lstat(os.path.join(tmp, "usr/bin/python3.12"))
    assert stat.S_IMODE(st_py.st_mode) == 0o755
    # Verify colon filenames extracted cleanly on POSIX
    dpkg_info = os.listdir(os.path.join(tmp, "var/lib/dpkg/info"))
    assert any(":arm64" in x for x in dpkg_info), "Expected :arm64 dpkg files"
    # Verify readelf/file on python3.12
    f_out = subprocess.check_output(["file", os.path.join(tmp, "usr/bin/python3.12")], text=True)
    assert "ELF 64-bit LSB" in f_out and "ARM aarch64" in f_out, f_out
    print(f"POSIX_OK walked={walked} py_mode={oct(stat.S_IMODE(st_py.st_mode))} file={f_out.strip()}")
finally:
    shutil.rmtree(tmp, ignore_errors=True)
"""
    if os.name == "nt":
        cmd = ["wsl", "--", "python3", "-c", posix_script, _to_wsl_path(archive_path)]
    else:
        cmd = [sys.executable, "-c", posix_script, str(archive_path)]

    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode != 0:
        raise AssertionError(
            f"WSL/POSIX extraction test failed (rc={proc.returncode}):\n"
            f"STDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}"
        )
    print(f"[PASS] WSL/POSIX real filesystem extraction: {proc.stdout.strip()}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Test MIUINRF1 archive format and real rootfs payload.")
    parser.add_argument(
        "--archive",
        type=Path,
        default=PROJECT_ROOT / "libs" / "rootfs.gz",
        help="Path to built rootfs.gz archive",
    )
    parser.add_argument(
        "--skip-wsl",
        action="store_true",
        help="Skip WSL POSIX filesystem extraction check",
    )
    args = parser.parse_args(argv)

    test_format_roundtrip_and_determinism()
    test_format_validation_rules()
    test_real_rootfs_archive_and_payload(args.archive.resolve())
    if not args.skip_wsl:
        test_wsl_posix_extraction(args.archive.resolve())
    print("[ALL PASS] Archive & payload tests succeeded.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
