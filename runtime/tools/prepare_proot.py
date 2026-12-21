#!/usr/bin/env python3
"""Extract and verify ARM64 PRoot binaries for Miuin Linux local preview.

Provenance (read-only extraction from local RikkaHub tag 3.2.0):
  Source repo:     https://github.com/rikkahub/rikkahub (read-only `git show`, never modified)
  Source git tag:  3.2.0 (commit e033a47d395fe57d16db2144069c3abdb7117547)
  Upstream PRoot:  termux/proot v5.1.107.96 (commit a179d3e8a4e045aaa1fb8cc3284f23509d96d353)
  Build recipe:    rikkahub/termux-packages@655ffad041 (static libtalloc 2.5.0 + libandroid-shmem v0.7)

License & Redistribution Notice:
  - Effective binary license: GPL-3.0-or-later (termux/proot GPL-2.0-or-later statically
    linked with Samba talloc 2.5.0 LGPL-3.0-or-later and termux/libandroid-shmem v0.7
    BSD-3-Clause; loader alone is GPL-2.0-or-later).
  - RikkaHub repository code is AGPL-3.0-or-later: NEVER copy RikkaHub source code.
  - This extraction is for local offline technical preview only. Any external
    redistribution MUST fulfill GPL-3.0-or-later section 6 (Corresponding Source +
    build recipe + license notices) and should use a clean Miuin-owned CI build.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import struct
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

DEFAULT_RIKKAHUB_REPO = Path("RikkaHub")
DEFAULT_GIT_REF = "3.2.0"
EXPECTED_TAG_COMMIT = "e033a47d395fe57d16db2144069c3abdb7117547"

ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
EM_AARCH64 = 183
ET_EXEC = 2
ET_DYN = 3

PT_LOAD = 1
PT_DYNAMIC = 2
PT_INTERP = 3

DT_NULL = 0
DT_NEEDED = 1
DT_STRTAB = 5
DT_RPATH = 15
DT_RUNPATH = 29

REQUIRED_PAGE_ALIGN = 0x4000  # 16KB


@dataclass(frozen=True)
class ProotBinarySpec:
    filename: str
    git_path: str
    expected_size: int
    expected_sha256: str
    expected_elf_type: int
    expected_interp: str | None
    expected_needed: frozenset[str]
    required_pt_load_align: int = REQUIRED_PAGE_ALIGN


PROOT_SPECS: tuple[ProotBinarySpec, ...] = (
    ProotBinarySpec(
        filename="libproot_exec.so",
        git_path="workspace/src/main/jniLibs/arm64-v8a/libproot_exec.so",
        expected_size=274352,
        expected_sha256="3c5b3e4cd1da43b0ecada2fd3f7b1e276385abc13a6546ebde2c77664b1dc65d",
        expected_elf_type=ET_DYN,
        expected_interp="/system/bin/linker64",
        expected_needed=frozenset({"libc.so", "liblog.so"}),
    ),
    ProotBinarySpec(
        filename="libproot_loader.so",
        git_path="workspace/src/main/jniLibs/arm64-v8a/libproot_loader.so",
        expected_size=18136,
        expected_sha256="cbdef0e652c2b78af25d867e1719fdebbb0915e25aae2dd35b3b5c1835f6b551",
        expected_elf_type=ET_EXEC,
        expected_interp=None,
        expected_needed=frozenset(),
    ),
)

PROOT_SPEC_BY_NAME: dict[str, ProotBinarySpec] = {spec.filename: spec for spec in PROOT_SPECS}


def _read_c_string(data: bytes, offset: int) -> str:
    if offset < 0 or offset >= len(data):
        raise ValueError(f"C-string offset out of bounds: {offset}")
    end = data.find(b"\x00", offset)
    if end < 0:
        raise ValueError(f"Unterminated C-string at offset {offset}")
    return data[offset:end].decode("utf-8", errors="strict")


def _vaddr_to_offset(vaddr: int, load_segments: list[tuple[int, int, int, int]]) -> int:
    for p_offset, p_vaddr, p_filesz, _p_align in load_segments:
        if p_vaddr <= vaddr < p_vaddr + p_filesz:
            return p_offset + (vaddr - p_vaddr)
    raise ValueError(f"Unable to map virtual address 0x{vaddr:x} to file offset")


def inspect_elf64_aarch64(data: bytes) -> dict[str, Any]:
    """Parse minimal ELF64 AArch64 headers, PT_LOAD alignments, PT_INTERP, and DT_NEEDED."""
    if len(data) < 64:
        raise ValueError(f"ELF image too small: {len(data)} bytes")
    if data[:4] != ELF_MAGIC:
        raise ValueError("Invalid ELF magic header")
    ei_class = data[4]
    ei_data = data[5]
    if ei_class != ELFCLASS64:
        raise ValueError(f"Expected ELFCLASS64 ({ELFCLASS64}), got {ei_class}")
    if ei_data != ELFDATA2LSB:
        raise ValueError(f"Expected little-endian ELF ({ELFDATA2LSB}), got {ei_data}")

    e_type, e_machine = struct.unpack_from("<HH", data, 16)
    if e_machine != EM_AARCH64:
        raise ValueError(f"Expected EM_AARCH64 ({EM_AARCH64}), got {e_machine}")

    (e_phoff,) = struct.unpack_from("<Q", data, 32)
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    if e_phentsize < 56 or e_phnum == 0:
        raise ValueError(f"Invalid program header table: phentsize={e_phentsize}, phnum={e_phnum}")
    if e_phoff + e_phentsize * e_phnum > len(data):
        raise ValueError("Program header table extends past EOF")

    load_segments: list[tuple[int, int, int, int]] = []
    dynamic_segment: tuple[int, int] | None = None
    interp: str | None = None

    for idx in range(e_phnum):
        off = e_phoff + idx * e_phentsize
        p_type, _p_flags, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, p_align = (
            struct.unpack_from("<IIQQQQQQ", data, off)
        )
        if p_offset + p_filesz > len(data):
            raise ValueError(f"Program header {idx} extends past EOF")
        if p_type == PT_LOAD:
            load_segments.append((p_offset, p_vaddr, p_filesz, p_align))
        elif p_type == PT_INTERP:
            raw_interp = data[p_offset : p_offset + p_filesz]
            interp = raw_interp.split(b"\x00", 1)[0].decode("utf-8", errors="strict")
        elif p_type == PT_DYNAMIC:
            dynamic_segment = (p_offset, p_filesz)

    needed: list[str] = []
    rpaths: list[str] = []
    runpaths: list[str] = []

    if dynamic_segment is not None:
        dyn_off, dyn_size = dynamic_segment
        entries: list[tuple[int, int]] = []
        strtab_vaddr: int | None = None
        for pos in range(dyn_off, dyn_off + dyn_size - 15, 16):
            d_tag, d_val = struct.unpack_from("<qQ", data, pos)
            if d_tag == DT_NULL:
                break
            entries.append((d_tag, d_val))
            if d_tag == DT_STRTAB:
                strtab_vaddr = d_val

        if strtab_vaddr is not None:
            strtab_off = _vaddr_to_offset(strtab_vaddr, load_segments)
            for d_tag, d_val in entries:
                if d_tag == DT_NEEDED:
                    needed.append(_read_c_string(data, strtab_off + d_val))
                elif d_tag == DT_RPATH:
                    rpaths.append(_read_c_string(data, strtab_off + d_val))
                elif d_tag == DT_RUNPATH:
                    runpaths.append(_read_c_string(data, strtab_off + d_val))

    return {
        "e_type": e_type,
        "e_machine": e_machine,
        "interp": interp,
        "needed": needed,
        "rpaths": rpaths,
        "runpaths": runpaths,
        "pt_load_aligns": [seg[3] for seg in load_segments],
    }


def verify_proot_bytes(spec: ProotBinarySpec, data: bytes) -> dict[str, Any]:
    """Validate exact size, SHA-256, and AArch64 ELF constraints for one PRoot binary."""
    actual_size = len(data)
    if actual_size != spec.expected_size:
        raise ValueError(
            f"{spec.filename}: size mismatch (got {actual_size}, expected {spec.expected_size})"
        )

    actual_sha256 = hashlib.sha256(data).hexdigest()
    if actual_sha256 != spec.expected_sha256:
        raise ValueError(
            f"{spec.filename}: SHA-256 mismatch\n"
            f"  got:      {actual_sha256}\n"
            f"  expected: {spec.expected_sha256}"
        )

    elf = inspect_elf64_aarch64(data)
    if elf["e_type"] != spec.expected_elf_type:
        raise ValueError(
            f"{spec.filename}: unexpected ELF e_type {elf['e_type']} "
            f"(expected {spec.expected_elf_type})"
        )
    if elf["interp"] != spec.expected_interp:
        raise ValueError(
            f"{spec.filename}: unexpected PT_INTERP {elf['interp']!r} "
            f"(expected {spec.expected_interp!r})"
        )
    if frozenset(elf["needed"]) != spec.expected_needed:
        raise ValueError(
            f"{spec.filename}: unexpected DT_NEEDED {sorted(elf['needed'])} "
            f"(expected {sorted(spec.expected_needed)})"
        )
    if elf["rpaths"] or elf["runpaths"]:
        raise ValueError(
            f"{spec.filename}: forbidden RPATH/RUNPATH present "
            f"(rpath={elf['rpaths']}, runpath={elf['runpaths']})"
        )
    aligns = elf["pt_load_aligns"]
    if not aligns or any(a != spec.required_pt_load_align for a in aligns):
        raise ValueError(
            f"{spec.filename}: unexpected PT_LOAD p_align values {aligns} "
            f"(expected all 0x{spec.required_pt_load_align:x})"
        )

    return {
        "filename": spec.filename,
        "size": actual_size,
        "sha256": actual_sha256,
        "elf": elf,
    }


def verify_proot_file(spec: ProotBinarySpec, path: Path) -> dict[str, Any]:
    if not path.is_file():
        raise FileNotFoundError(f"Missing PRoot binary: {path}")
    return verify_proot_bytes(spec, path.read_bytes())


def verify_proot_dir(proot_dir: Path) -> list[dict[str, Any]]:
    results: list[dict[str, Any]] = []
    for spec in PROOT_SPECS:
        results.append(verify_proot_file(spec, proot_dir / spec.filename))
    return results


def git_resolve_commit(repo_dir: Path, ref: str) -> str:
    proc = subprocess.run(
        ["git", "-C", str(repo_dir), "rev-parse", "--verify", f"{ref}^{{commit}}"],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        raise ValueError(f"Cannot resolve git ref {ref!r} in {repo_dir}: {err}")
    return proc.stdout.decode("ascii", errors="strict").strip()


def git_show_bytes(repo_dir: Path, ref: str, git_path: str) -> bytes:
    """Read raw blob bytes from a local Git repository without modifying worktree/index."""
    proc = subprocess.run(
        ["git", "-C", str(repo_dir), "show", f"{ref}:{git_path}"],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        raise ValueError(f"git show {ref}:{git_path} failed in {repo_dir}: {err}")
    return proc.stdout


def atomic_write_bytes(target: Path, data: bytes) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{target.name}-", suffix=".tmp", dir=str(target.parent))
    tmp_path = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(data)
        os.replace(str(tmp_path), str(target))
    except Exception:
        try:
            if tmp_path.exists():
                tmp_path.unlink()
        except OSError:
            pass
        raise


def prepare_proot(
    *,
    repo_dir: Path,
    ref: str,
    dest_dir: Path,
    force: bool = False,
    verify_only: bool = False,
) -> dict[str, Any]:
    if verify_only:
        verified = verify_proot_dir(dest_dir)
        return {
            "mode": "verify-only",
            "dest": str(dest_dir.resolve()),
            "files": verified,
        }

    if not force:
        try:
            verified = verify_proot_dir(dest_dir)
            return {
                "mode": "already-verified",
                "dest": str(dest_dir.resolve()),
                "files": verified,
            }
        except (FileNotFoundError, ValueError):
            pass

    if not repo_dir.is_dir():
        raise FileNotFoundError(f"RikkaHub Git repository not found: {repo_dir}")

    commit = git_resolve_commit(repo_dir, ref)
    if ref == DEFAULT_GIT_REF and commit != EXPECTED_TAG_COMMIT:
        raise ValueError(
            f"Tag {ref!r} resolved to unexpected commit {commit} "
            f"(expected {EXPECTED_TAG_COMMIT})"
        )

    extracted: list[dict[str, Any]] = []
    for spec in PROOT_SPECS:
        raw = git_show_bytes(repo_dir, ref, spec.git_path)
        info = verify_proot_bytes(spec, raw)
        atomic_write_bytes(dest_dir / spec.filename, raw)
        # Re-read from disk to confirm on-disk integrity after atomic replace.
        verify_proot_file(spec, dest_dir / spec.filename)
        extracted.append(info)

    return {
        "mode": "extracted",
        "repo": str(repo_dir.resolve()),
        "ref": ref,
        "commit": commit,
        "dest": str(dest_dir.resolve()),
        "files": extracted,
    }


def main(argv: list[str] | None = None) -> int:
    default_dest = Path(__file__).resolve().parent.parent / "libs" / "arm64-v8a"
    default_repo = Path(os.environ.get("RIKKAHUB_REPO", str(DEFAULT_RIKKAHUB_REPO)))

    parser = argparse.ArgumentParser(
        description=(
            "Extract and SHA-256/ELF verify tag 3.2.0 ARM64 PRoot binaries via read-only "
            "git show into libs/arm64-v8a/."
        )
    )
    parser.add_argument(
        "--repo",
        type=Path,
        default=default_repo,
        help=f"Local RikkaHub git repository path (default: {default_repo})",
    )
    parser.add_argument(
        "--ref",
        default=DEFAULT_GIT_REF,
        help=f"Git tag/ref to extract from (default: {DEFAULT_GIT_REF})",
    )
    parser.add_argument(
        "--dest",
        type=Path,
        default=default_dest,
        help=f"Destination directory (default: {default_dest})",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="Re-extract even if verified binaries already exist in --dest",
    )
    parser.add_argument(
        "--verify-only",
        action="store_true",
        help="Verify existing binaries in --dest without accessing --repo",
    )
    parser.add_argument(
        "--json",
        action="store_true",
        help="Print verification summary as JSON",
    )
    args = parser.parse_args(argv)

    try:
        summary = prepare_proot(
            repo_dir=args.repo,
            ref=args.ref,
            dest_dir=args.dest,
            force=args.force,
            verify_only=args.verify_only,
        )
    except (FileNotFoundError, ValueError, OSError) as exc:
        print(f"[FAIL] {exc}", file=sys.stderr)
        return 1

    if args.json:
        print(json.dumps(summary, indent=2, sort_keys=True))
        return 0

    print(f"[OK] PRoot ARM64 binaries ({summary['mode']}): {summary['dest']}")
    if "commit" in summary:
        print(f"     Source: {summary['repo']} @ {summary['ref']} ({summary['commit']})")
    for item in summary["files"]:
        elf = item["elf"]
        print(
            f"     - {item['filename']}: {item['size']} bytes, sha256={item['sha256']}, "
            f"needed={sorted(elf['needed'])}, interp={elf['interp']}, "
            f"pt_load_align={[hex(a) for a in elf['pt_load_aligns']]}"
        )
    print(
        "     License: GPL-3.0-or-later effective binary (termux/proot v5.1.107.96 + "
        "talloc 2.5.0 + libandroid-shmem v0.7); local preview only."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
