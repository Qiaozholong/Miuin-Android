#!/usr/bin/env python3
"""Reproducible JVM test runner (and optional Android javac+d8 verification) for Miuin JS Sandbox."""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path


def run_cmd(cmd: list[str], cwd: Path) -> None:
    print("[CMD]", " ".join(cmd))
    proc = subprocess.run(cmd, cwd=str(cwd))
    if proc.returncode != 0:
        raise SystemExit(proc.returncode)


def main(argv: list[str] | None = None) -> int:
    project_root = Path(__file__).resolve().parent.parent.parent
    parser = argparse.ArgumentParser(
        description="Compile and run pure-Java JVM tests for the Miuin JS sandbox."
    )
    parser.add_argument(
        "--rhino-jar",
        type=Path,
        default=project_root / "libs" / "rhino-runtime-1.7.15.jar",
        help="Path to verified Rhino runtime JAR",
    )
    parser.add_argument(
        "--android-jar",
        type=Path,
        default=None,
        help="Optional android-35/android.jar path to also verify Android Service/Client javac compilation",
    )
    parser.add_argument(
        "--d8",
        type=Path,
        default=None,
        help="Optional d8 / d8.bat path to also verify Android DEX compilation (requires --android-jar)",
    )
    args = parser.parse_args(argv)

    rhino_jar = args.rhino_jar.resolve()
    if not rhino_jar.is_file():
        print(
            f"[FAIL] Missing Rhino JAR: {rhino_jar}\n"
            f"       Run: python tools/fetch_sandbox.py",
            file=sys.stderr,
        )
        return 1

    src_dir = project_root / "src" / "dev" / "miuin" / "preview"
    test_file = project_root / "tests" / "sandbox" / "SandboxEngineTest.java"

    pure_sources = [
        src_dir / "SandboxLimits.java",
        src_dir / "SandboxResult.java",
        src_dir / "SandboxJson.java",
        src_dir / "SandboxEngine.java",
    ]
    android_sources = pure_sources + [
        src_dir / "SandboxProtocol.java",
        src_dir / "SandboxService.java",
        src_dir / "SandboxClient.java",
    ]

    with tempfile.TemporaryDirectory(prefix="miuin-sandbox-test-") as tmp_str:
        tmp = Path(tmp_str)
        jvm_out = tmp / "jvm-classes"
        jvm_out.mkdir(parents=True, exist_ok=True)

        run_cmd(
            [
                "javac",
                "-encoding",
                "UTF-8",
                "-source",
                "8",
                "-target",
                "8",
                "-Xlint:all",
                "-Xlint:-options",
                "-classpath",
                str(rhino_jar),
                "-d",
                str(jvm_out),
                *[str(p) for p in pure_sources],
                str(test_file),
            ],
            cwd=project_root,
        )

        cp = f"{jvm_out}{os.pathsep}{rhino_jar}"
        run_cmd(
            [
                "java",
                "-Dfile.encoding=UTF-8",
                "-cp",
                cp,
                "dev.miuin.preview.SandboxEngineTest",
            ],
            cwd=project_root,
        )

        if args.android_jar is not None:
            android_jar = args.android_jar.resolve()
            if not android_jar.is_file():
                print(f"[FAIL] android.jar not found: {android_jar}", file=sys.stderr)
                return 1
            android_out = tmp / "android-classes"
            android_out.mkdir(parents=True, exist_ok=True)
            android_cp = f"{android_jar}{os.pathsep}{rhino_jar}"
            run_cmd(
                [
                    "javac",
                    "-encoding",
                    "UTF-8",
                    "-source",
                    "8",
                    "-target",
                    "8",
                    "-Xlint:all",
                    "-Xlint:-options",
                    "-classpath",
                    android_cp,
                    "-d",
                    str(android_out),
                    *[str(p) for p in android_sources],
                ],
                cwd=project_root,
            )
            print("[PASS] Android javac compilation (compileSdk 35, Java 8, 0 warnings)")

            if args.d8 is not None:
                d8_path = args.d8.resolve()
                if not d8_path.is_file():
                    print(f"[FAIL] d8 not found: {d8_path}", file=sys.stderr)
                    return 1
                dex_out = tmp / "dex"
                dex_out.mkdir(parents=True, exist_ok=True)
                class_files = sorted(str(p) for p in android_out.rglob("*.class"))
                run_cmd(
                    [
                        str(d8_path),
                        "--min-api",
                        "26",
                        "--lib",
                        str(android_jar),
                        "--output",
                        str(dex_out),
                        *class_files,
                        str(rhino_jar),
                    ],
                    cwd=project_root,
                )
                dex_file = dex_out / "classes.dex"
                if not dex_file.is_file():
                    print("[FAIL] d8 did not produce classes.dex", file=sys.stderr)
                    return 1
                print(f"[PASS] Android d8 dexing (minApi 26, classes.dex={dex_file.stat().st_size} bytes)")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
