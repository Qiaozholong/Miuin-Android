#!/usr/bin/env python3
"""Compile and run pure-JVM tests for the native05 permission/tool-controller layer.

Only pure-Java sources are compiled (no android.jar / no Android classes), and the Runtime
workspace transport is replaced by in-test stubs matching the parallel RuntimeClient.workspace
contract. No device, network, model request, or real Runtime is used.
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
from pathlib import Path

PROJECT_DIR = Path(__file__).resolve().parents[2]
REPO_ROOT = PROJECT_DIR.parent
DEFAULT_JDK = Path(r"C:\Program Files\Java\jdk-21")

PURE_SOURCES = [
    "MiniJson.java",
    "RuntimeRemoteException.java",
    "LinuxApprovalPolicy.java",
    "ToolCatalog.java",
    "ToolPolicy.java",
    "ToolArgumentValidator.java",
    "ToolErrors.java",
    "ToolApprovalPresenter.java",
    "ToolRequestController.java",
]

TEST_CLASSES = [
    "dev.miuin.app.ToolPolicyTest",
    "dev.miuin.app.ToolRequestValidationTest",
    "dev.miuin.app.ToolApprovalPresenterTest",
    "dev.miuin.app.ToolRequestControllerTest",
]


def exe(base: str) -> str:
    return base + ".exe" if os.name == "nt" else base


def run(cmd: list[str | Path], *, label: str, cwd: Path, check: bool = True):
    proc = subprocess.run(
        [str(x) for x in cmd],
        cwd=cwd,
        text=True,
        encoding="utf-8",
        errors="replace",
        capture_output=True,
    )
    if check and proc.returncode != 0:
        sys.stdout.write(proc.stdout or "")
        sys.stderr.write(proc.stderr or "")
        raise SystemExit(f"{label} failed with exit {proc.returncode}")
    return proc


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--jdk", type=Path,
                        default=Path(os.environ.get("JAVA_HOME") or DEFAULT_JDK))
    parser.add_argument("--work-dir", type=Path,
                        default=REPO_ROOT / "work" / "native05-jvm")
    args = parser.parse_args()

    work_dir = args.work_dir.resolve()
    classes_dir = work_dir / "classes"
    classes_dir.mkdir(parents=True, exist_ok=True)

    src_dir = PROJECT_DIR / "src" / "dev" / "miuin" / "app"
    sources = [src_dir / name for name in PURE_SOURCES]
    tests_dir = PROJECT_DIR / "tests" / "native05"
    sources.extend(sorted(tests_dir.glob("*.java")))
    for source in sources:
        if not source.is_file():
            raise SystemExit(f"missing source: {source}")

    run(
        [
            args.jdk / "bin" / exe("javac"),
            "-encoding", "UTF-8",
            "-d", classes_dir,
            *sources,
        ],
        label="javac-native05",
        cwd=work_dir,
    )

    java = args.jdk / "bin" / exe("java")
    ok = True
    for main_class in TEST_CLASSES:
        proc = run(
            [java, "-cp", classes_dir, main_class],
            label=main_class,
            cwd=work_dir,
            check=False,
        )
        sys.stdout.write(proc.stdout or "")
        if proc.stderr:
            sys.stderr.write(proc.stderr)
        if proc.returncode != 0:
            ok = False
            print(f"FAILED {main_class} exit={proc.returncode}")
        else:
            print(f"PASS {main_class}")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
