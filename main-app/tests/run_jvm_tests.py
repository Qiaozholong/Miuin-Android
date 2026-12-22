#!/usr/bin/env python3
"""Compile and run pure-JVM regression tests for the Miuin main app.

Covers:
- LinuxApprovalTest (policy validation, controller single-flight/cancel/race/error mapping)
- HostLogicTest (MainActivity static whitelist/SAF/encoding helpers)
- ModelClientTest (strict HTTPS endpoint, SSE streaming, tool-call assembly, redirect rejection,
  auth mapping, size limits, cancellation) against a local self-signed test HTTPS server.
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
from pathlib import Path

PROJECT_DIR = Path(__file__).resolve().parents[1]
WORKSPACE_ROOT = PROJECT_DIR.parent
DEFAULT_SDK = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "sdk")
DEFAULT_JDK = Path(r"C:\Program Files\Java\jdk-21")
TLS_PASS = "preview03-local-test-cert"


def exe(base: str) -> str:
    return base + ".exe" if os.name == "nt" else base


def run(cmd: list[str | Path], *, label: str, cwd: Path, check: bool = True) -> subprocess.CompletedProcess[str]:
    proc = subprocess.run(
        [str(x) for x in cmd], cwd=cwd, text=True, encoding="utf-8", errors="replace", capture_output=True
    )
    if check and proc.returncode != 0:
        sys.stdout.write(proc.stdout or "")
        sys.stderr.write(proc.stderr or "")
        raise SystemExit(f"{label} failed with exit {proc.returncode}")
    return proc


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--sdk", type=Path, default=DEFAULT_SDK)
    parser.add_argument("--jdk", type=Path, default=DEFAULT_JDK)
    parser.add_argument("--work-dir", type=Path, default=WORKSPACE_ROOT / "work" / "main-jvm")
    args = parser.parse_args()

    work_dir = args.work_dir.resolve()
    classes_dir = work_dir / "classes"
    tls_dir = work_dir / "test-tls"
    classes_dir.mkdir(parents=True, exist_ok=True)
    tls_dir.mkdir(parents=True, exist_ok=True)

    android_jar = (args.sdk / "platforms" / "android-35" / "android.jar").resolve()
    if not android_jar.is_file():
        android_jar = (args.sdk / "android-35" / "android.jar").resolve()
    rhino_jar = (PROJECT_DIR / "libs" / "rhino-runtime-1.7.15.jar").resolve()
    if not android_jar.is_file():
        raise SystemExit(f"android.jar not found under {args.sdk}")

    ks = tls_dir / "localhost.p12"
    if not ks.is_file():
        run(
            [
                args.jdk / "bin" / exe("keytool"),
                "-genkeypair", "-keystore", ks, "-storetype", "PKCS12",
                "-storepass", TLS_PASS, "-keypass", TLS_PASS,
                "-alias", "localhost", "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "30", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1",
            ],
            label="keytool-test-tls",
            cwd=work_dir,
        )

    sources = sorted((PROJECT_DIR / "src").rglob("*.java"))
    test_sources = [
        PROJECT_DIR / "tests" / "approval" / "LinuxApprovalTest.java",
        PROJECT_DIR / "tests" / "host" / "HostLogicTest.java",
        PROJECT_DIR / "tests" / "model" / "ModelClientTest.java",
        PROJECT_DIR / "tests" / "web07" / "WebPolicyTest.java",
        PROJECT_DIR / "tests" / "web06" / "WebTest.java",
        PROJECT_DIR / "tests" / "profiles06" / "ProfileTest.java",
    ]
    classpath = os.pathsep.join(str(p) for p in [android_jar, rhino_jar])
    run(
        [
            args.jdk / "bin" / exe("javac"),
            "-encoding", "UTF-8",
            "-classpath", classpath,
            "-d", classes_dir,
            *sources,
            *test_sources,
        ],
        label="javac-jvm-tests",
        cwd=work_dir,
    )

    run_cp = os.pathsep.join(str(p) for p in [android_jar, rhino_jar, classes_dir])
    java = args.jdk / "bin" / exe("java")
    ok = True
    for main_class in ("dev.miuin.app.LinuxApprovalTest", "dev.miuin.app.HostLogicTest",
                       "dev.miuin.app.WebPolicyTest", "dev.miuin.app.WebTest",
                       "dev.miuin.app.ProfileTest"):
        proc = run([java, "-cp", run_cp, main_class], label=main_class, cwd=work_dir, check=False)
        sys.stdout.write(proc.stdout or "")
        if proc.stderr:
            sys.stderr.write(proc.stderr)
        if proc.returncode != 0:
            ok = False
            print(f"FAILED {main_class} exit={proc.returncode}")
        else:
            print(f"PASS {main_class}")
    proc = run(
        [java, "-cp", run_cp, "dev.miuin.app.ModelClientTest", str(ks), TLS_PASS],
        label="ModelClientTest",
        cwd=work_dir,
        check=False,
    )
    sys.stdout.write(proc.stdout or "")
    if proc.stderr:
        sys.stderr.write(proc.stderr)
    if proc.returncode != 0:
        ok = False
        print(f"FAILED dev.miuin.app.ModelClientTest exit={proc.returncode}")
    else:
        print("PASS dev.miuin.app.ModelClientTest")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
