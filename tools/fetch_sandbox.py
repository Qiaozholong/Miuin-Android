#!/usr/bin/env python3
"""Download and verify the local Rhino runtime JAR for Miuin Android JS Sandbox.

Artifact:
  GroupId:    org.mozilla
  ArtifactId: rhino-runtime
  Version:    1.7.15
  License:    Mozilla Public License, Version 2.0 (MPL-2.0)
              https://www.mozilla.org/MPL/2.0/index.txt
  Homepage:   https://mozilla.github.io/rhino/
  SHA-256:    4f38c96499c614145b87442700e196df39b0af808b1b1204eaccaa15bef17c2b
  Size:       1224752 bytes

Note:
  Downloaded JAR files in libs/ are local build dependencies and must not be committed to Git.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import sys
import tempfile
import urllib.error
import urllib.request
from pathlib import Path

ARTIFACT_GROUP_PATH = "org/mozilla"
ARTIFACT_ID = "rhino-runtime"
ARTIFACT_VERSION = "1.7.15"
ARTIFACT_FILENAME = f"{ARTIFACT_ID}-{ARTIFACT_VERSION}.jar"
ARTIFACT_REL_URL = (
    f"{ARTIFACT_GROUP_PATH}/{ARTIFACT_ID}/{ARTIFACT_VERSION}/{ARTIFACT_FILENAME}"
)
DEFAULT_REPO_BASE = "https://repo1.maven.org/maven2"
EXPECTED_SHA256 = "4f38c96499c614145b87442700e196df39b0af808b1b1204eaccaa15bef17c2b"
EXPECTED_SIZE = 1224752
LICENSE_NAME = "Mozilla Public License, Version 2.0 (MPL-2.0)"
LICENSE_URL = "https://www.mozilla.org/MPL/2.0/index.txt"


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def verify_existing(target: Path) -> bool:
    if not target.is_file():
        return False
    size = target.stat().st_size
    if size != EXPECTED_SIZE:
        return False
    return sha256_file(target) == EXPECTED_SHA256


def download_and_verify(url: str, target: Path, timeout: float) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".rhino-fetch-", suffix=".tmp", dir=str(target.parent))
    tmp_path = Path(tmp_name)
    try:
        req = urllib.request.Request(
            url,
            headers={"User-Agent": "miuin-android-fetch-sandbox/0.9.0"},
        )
        digest = hashlib.sha256()
        total = 0
        with os.fdopen(fd, "wb") as out_fh:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > EXPECTED_SIZE + 1024 * 1024:
                        raise ValueError(
                            f"Download exceeded expected size limit ({total} > {EXPECTED_SIZE})"
                        )
                    out_fh.write(chunk)
                    digest.update(chunk)

        actual_sha256 = digest.hexdigest()
        if total != EXPECTED_SIZE:
            raise ValueError(
                f"Size mismatch for {ARTIFACT_FILENAME}: got {total}, expected {EXPECTED_SIZE}"
            )
        if actual_sha256 != EXPECTED_SHA256:
            raise ValueError(
                f"SHA-256 mismatch for {ARTIFACT_FILENAME}:\n"
                f"  got:      {actual_sha256}\n"
                f"  expected: {EXPECTED_SHA256}"
            )

        os.replace(str(tmp_path), str(target))
    except Exception:
        try:
            if tmp_path.exists():
                tmp_path.unlink()
        except OSError:
            pass
        raise


def main(argv: list[str] | None = None) -> int:
    default_dest = Path(__file__).resolve().parent.parent / "libs"
    parser = argparse.ArgumentParser(
        description="Fetch and SHA-256 verify Rhino 1.7.15 runtime JAR into libs/."
    )
    parser.add_argument(
        "--dest",
        type=Path,
        default=default_dest,
        help=f"Destination directory (default: {default_dest})",
    )
    parser.add_argument(
        "--repo",
        default=DEFAULT_REPO_BASE,
        help=f"Maven repository base URL (default: {DEFAULT_REPO_BASE})",
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=30.0,
        help="HTTP timeout in seconds (default: 30)",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="Re-download even if an existing verified JAR is present",
    )
    parser.add_argument(
        "--verify-only",
        action="store_true",
        help="Only verify an existing JAR without downloading",
    )
    args = parser.parse_args(argv)

    target = args.dest / ARTIFACT_FILENAME

    if args.verify_only:
        if verify_existing(target):
            print(f"[OK] Verified {target}")
            print(f"     SHA-256: {EXPECTED_SHA256}")
            print(f"     License: {LICENSE_NAME} ({LICENSE_URL})")
            return 0
        print(f"[FAIL] Missing or invalid {target}", file=sys.stderr)
        return 1

    if not args.force and verify_existing(target):
        print(f"[OK] Already verified: {target}")
        print(f"     SHA-256: {EXPECTED_SHA256}")
        print(f"     License: {LICENSE_NAME} ({LICENSE_URL})")
        return 0

    url = f"{args.repo.rstrip('/')}/{ARTIFACT_REL_URL}"
    print(f"[FETCH] {url}")
    try:
        download_and_verify(url, target, args.timeout)
    except (urllib.error.URLError, OSError, ValueError) as exc:
        print(f"[FAIL] {exc}", file=sys.stderr)
        return 1

    print(f"[OK] Saved and verified: {target}")
    print(f"     Size:    {EXPECTED_SIZE} bytes")
    print(f"     SHA-256: {EXPECTED_SHA256}")
    print(f"     License: {LICENSE_NAME} ({LICENSE_URL})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
