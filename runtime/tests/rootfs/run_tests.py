#!/usr/bin/env python3
"""Independent test runner for Miuin offline ARM64 rootfs & LinuxInstaller.

Runs:
  1. Archive format, builder, and ARM64 Ubuntu + Python 3.12 payload tests (Python + WSL POSIX)
  2. Strict Android compilation (javac --release 8 -Xlint:all -Werror against android-35/android.jar)
  3. Android DEX verification (d8 --min-api 26)
  4. Pure-JVM LinuxInstallerTest (synthetic security/integrity/bounds/atomic tests + real libs/rootfs.gz)
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
import tempfile
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent.parent
DEFAULT_SDK = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "sdk")


def run_cmd(cmd: list[str], cwd: Path) -> None:
    print("[CMD]", " ".join(cmd))
    proc = subprocess.run(cmd, cwd=str(cwd))
    if proc.returncode != 0:
        raise SystemExit(proc.returncode)


def resolve_android_jar(sdk_dir: Path) -> Path:
    for cand in (
        sdk_dir / "platforms" / "android-35" / "android.jar",
        sdk_dir / "android-35" / "android.jar",
    ):
        if cand.is_file():
            return cand.resolve()
    raise SystemExit(f"Could not locate android-35/android.jar under {sdk_dir}")


def resolve_d8_jar(sdk_dir: Path) -> Path:
    for cand in (
        sdk_dir / "android-15" / "lib" / "d8.jar",
        *sorted((sdk_dir / "build-tools").glob("*/lib/d8.jar"), reverse=True),
    ):
        if cand.is_file():
            return cand.resolve()
    raise SystemExit(f"Could not locate d8.jar under {sdk_dir}")


def main(argv: list[str] | None = None) -> int:
    env_sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    default_sdk = Path(env_sdk) if env_sdk else DEFAULT_SDK

    parser = argparse.ArgumentParser(description="Run all rootfs archive, payload, and installer tests.")
    parser.add_argument(
        "--sdk",
        type=Path,
        default=default_sdk,
        help=f"Android SDK root (default: {default_sdk})",
    )
    parser.add_argument(
        "--archive",
        type=Path,
        default=PROJECT_ROOT / "libs" / "rootfs.gz",
        help="Path to built libs/rootfs.gz",
    )
    parser.add_argument(
        "--skip-wsl",
        action="store_true",
        help="Skip WSL POSIX real-filesystem extraction check",
    )
    args = parser.parse_args(argv)

    archive_path = args.archive.resolve()
    if not archive_path.is_file():
        print(
            f"[FAIL] Missing rootfs archive: {archive_path}\n"
            f"       Run: python tools/prepare_rootfs.py",
            file=sys.stderr,
        )
        return 1

    # 1. Archive format, builder, and ARM64 payload tests (Python + WSL POSIX)
    py_test = PROJECT_ROOT / "tests" / "rootfs" / "test_archive_and_payload.py"
    py_cmd = [sys.executable, str(py_test), "--archive", str(archive_path)]
    if args.skip_wsl:
        py_cmd.append("--skip-wsl")
    run_cmd(py_cmd, cwd=PROJECT_ROOT)

    # 2. Android javac (--release 8) + d8 (--min-api 26) + JVM LinuxInstallerTest
    android_jar = resolve_android_jar(args.sdk)
    d8_jar = resolve_d8_jar(args.sdk)
    installer_src = PROJECT_ROOT / "src" / "dev" / "miuin" / "runtime" / "LinuxInstaller.java"
    test_src = PROJECT_ROOT / "tests" / "rootfs" / "LinuxInstallerTest.java"

    with tempfile.TemporaryDirectory(prefix="miuin-rootfs-java-") as td:
        tmp = Path(td)
        classes_dir = tmp / "classes"
        test_classes_dir = tmp / "test-classes"
        dex_dir = tmp / "dex"
        classes_dir.mkdir()
        test_classes_dir.mkdir()
        dex_dir.mkdir()

        # Compile LinuxInstaller.java cleanly against Android API 35 (Java 8)
        run_cmd(
            [
                "javac",
                "-encoding",
                "UTF-8",
                "--release",
                "8",
                "-Xlint:all",
                "-Werror",
                "-classpath",
                str(android_jar),
                "-d",
                str(classes_dir),
                str(installer_src),
            ],
            cwd=PROJECT_ROOT,
        )
        print("[PASS] LinuxInstaller.java javac compilation (Java 8, compileSdk 35, 0 warnings)")

        # Dex LinuxInstaller classes with d8 (min-api 26)
        class_files = sorted(str(p) for p in classes_dir.rglob("*.class"))
        run_cmd(
            [
                "java",
                "-cp",
                str(d8_jar),
                "com.android.tools.r8.D8",
                "--min-api",
                "26",
                "--lib",
                str(android_jar),
                "--output",
                str(dex_dir),
                *class_files,
            ],
            cwd=PROJECT_ROOT,
        )
        dex_file = dex_dir / "classes.dex"
        if not dex_file.is_file():
            raise SystemExit("d8 did not produce classes.dex")
        print(f"[PASS] LinuxInstaller d8 dexing (minApi 26, classes.dex={dex_file.stat().st_size} bytes)")

        # Compile & execute LinuxInstallerTest on JVM
        test_cp = f"{classes_dir}{os.pathsep}{android_jar}"
        run_cmd(
            [
                "javac",
                "-encoding",
                "UTF-8",
                "--release",
                "8",
                "-Xlint:all",
                "-Werror",
                "-classpath",
                test_cp,
                "-d",
                str(test_classes_dir),
                str(test_src),
            ],
            cwd=PROJECT_ROOT,
        )
        run_cp = f"{test_classes_dir}{os.pathsep}{classes_dir}{os.pathsep}{android_jar}"
        run_cmd(
            [
                "java",
                "-Dfile.encoding=UTF-8",
                "-cp",
                run_cp,
                "dev.miuin.runtime.LinuxInstallerTest",
                str(archive_path),
            ],
            cwd=PROJECT_ROOT,
        )

    print("[ALL PASS] Full rootfs archive, payload, Android build, and installer verification passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
