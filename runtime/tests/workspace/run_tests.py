#!/usr/bin/env python3
"""Offline verification suite for Runtime preview02 workspace backend and protocol/client.

Runs:
1. Static audits: pure workspace modules stay Android-free; both RuntimeProtocol copies stay in
   sync for shared constants; RuntimeService authenticates and dispatches TX_WORKSPACE.
2. Desktop JVM tests for JSON codec, path/symlink containment, bounded file ops, search/grep,
   Python script isolation, execution output/log bounds, cancellation, and error mapping.
3. Protocol contract tests for both RuntimeProtocol copies.
4. Optional Android compile (javac against android-35/android.jar) and d8 dex check for all
   runtime sources and the main-app RuntimeClient subset.
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

PROJECT_DIR = Path(__file__).resolve().parents[2]
REPO_ROOT = PROJECT_DIR.parent
RUNTIME_SRC = PROJECT_DIR / "src" / "dev" / "miuin" / "runtime"
CLIENT_SRC = REPO_ROOT / "main-app" / "src" / "dev" / "miuin" / "app"
DEFAULT_SDK = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "sdk")

PURE_SOURCES = [
    "RuntimeWorkspace.java",
    "RuntimeWorkspaceTools.java",
    "WorkspaceJson.java",
    "WorkspaceToolException.java",
    "RuntimeExecutionGate.java",
    "LinuxApprovalPolicy.java",
]

SHARED_PROTOCOL_CONSTANTS = [
    "PROTOCOL_MAJOR",
    "PROTOCOL_MINOR",
    "FEATURE_NONE",
    "FEATURE_WORKSPACE",
    "TX_HANDSHAKE",
    "TX_RUN",
    "TX_CANCEL",
    "TX_WORKSPACE",
    "MAX_REQUEST_ID_CHARS",
    "MAX_TOOL_NAME_CHARS",
    "MAX_COMMAND_UTF8_BYTES",
    "MAX_OUTPUT_UTF8_BYTES",
    "MAX_TIMEOUT_SECONDS",
    "MAX_WORKSPACE_TIMEOUT_SECONDS",
    "MAX_WORKSPACE_ARGS_UTF8_BYTES",
    "HANDSHAKE_OK",
    "HANDSHAKE_MAJOR_MISMATCH",
    "HANDSHAKE_DENIED",
    "STATUS_OK",
    "STATUS_CANCELLED",
    "STATUS_TIMEOUT",
    "STATUS_ERROR",
    "STATUS_BUSY",
    "STATUS_DENIED",
]


def run_cmd(cmd: list[str | Path], label: str, cwd: Path, quiet: bool = False) -> None:
    if not quiet:
        print("[CMD]", " ".join(str(x) for x in cmd))
    proc = subprocess.run(
        [str(x) for x in cmd],
        cwd=str(cwd),
        text=True,
        encoding="utf-8",
        errors="replace",
        capture_output=True,
    )
    if proc.stdout and (not quiet or proc.returncode != 0):
        sys.stdout.write(proc.stdout)
    if proc.stderr and proc.returncode != 0:
        sys.stderr.write(proc.stderr)
    if proc.returncode != 0:
        raise SystemExit(f"{label} failed with exit {proc.returncode}")


def resolve_android_jar(sdk_dir: Path) -> Path | None:
    for candidate in (
        sdk_dir / "platforms" / "android-35" / "android.jar",
        sdk_dir / "android-35" / "android.jar",
    ):
        if candidate.is_file():
            return candidate.resolve()
    return None


def resolve_d8_jar(sdk_dir: Path) -> Path | None:
    candidates = [sdk_dir / "android-15" / "lib" / "d8.jar"]
    bt = sdk_dir / "build-tools"
    if bt.is_dir():
        for child in sorted(bt.iterdir(), reverse=True):
            candidates.append(child / "lib" / "d8.jar")
    for candidate in candidates:
        if candidate.is_file():
            return candidate.resolve()
    return None


def strip_java_comments(src: str) -> str:
    without_block = re.sub(r"/\*.*?\*/", "", src, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", without_block)


def audit_sources() -> None:
    forbidden = [
        "android.webkit",
        "android.util.Log",
        "/sdcard",
        "/storage/emulated",
        "EXTERNAL_STORAGE",
        "getExternalStorage",
    ]
    for name in PURE_SOURCES:
        path = RUNTIME_SRC / name
        text = path.read_text(encoding="utf-8")
        code = strip_java_comments(text)
        assert "import android." not in code, f"{name} must stay Android-free"
        assert "android." not in code, f"{name} must not reference android.*"
        for token in forbidden:
            assert token not in text, f"forbidden token {token} in {name}"
        assert "Log." not in re.sub(r"\"[^\"]*\"", "", code), f"logging call found in {name}"

    server_protocol = (RUNTIME_SRC / "RuntimeProtocol.java").read_text(encoding="utf-8")
    client_protocol = (CLIENT_SRC / "RuntimeProtocol.java").read_text(encoding="utf-8")
    server_consts = dict(re.findall(
        r"static final int (\w+)\s*=\s*([^;]+);", server_protocol))
    client_consts = dict(re.findall(
        r"static final int (\w+)\s*=\s*([^;]+);", client_protocol))
    for key in SHARED_PROTOCOL_CONSTANTS:
        assert key in server_consts, f"server RuntimeProtocol missing {key}"
        assert key in client_consts, f"client RuntimeProtocol missing {key}"
        assert server_consts[key].strip() == client_consts[key].strip(), (
            f"RuntimeProtocol mismatch for {key}: "
            f"server={server_consts[key]!r} client={client_consts[key]!r}"
        )
    for method in ("isValidRequestId(", "isValidToolName(", "isMajorCompatible(",
                   "isWorkspaceSupported(", "clampTimeoutSeconds(", "clampWorkspaceTimeoutSeconds("):
        assert method in server_protocol, f"server RuntimeProtocol missing {method}"
        assert method in client_protocol, f"client RuntimeProtocol missing {method}"
    assert "SERVER_FEATURES" in server_consts, "server SERVER_FEATURES missing"
    assert "FEATURE_WORKSPACE" in server_consts["SERVER_FEATURES"], (
        "server must advertise workspace feature"
    )
    assert "(serverFeatures & FEATURE_WORKSPACE)" in server_protocol
    assert "CLIENT_FEATURES" in client_consts, "client CLIENT_FEATURES missing"
    assert client_consts["CLIENT_FEATURES"].strip() == "FEATURE_WORKSPACE", (
        "client must request workspace feature"
    )

    service = (RUNTIME_SRC / "RuntimeService.java").read_text(encoding="utf-8")
    transaction = service.split("protected boolean onTransact(", 1)[1].split(
        "private void handleHandshake", 1)[0]
    assert "RuntimeProtocol.TX_WORKSPACE" in transaction, "TX_WORKSPACE not dispatched"
    for method in ("handleHandshake(", "handleRun(", "handleCancel(", "handleWorkspace("):
        assert transaction.index("verifyCaller();") < transaction.index(method), (
            f"verifyCaller must run before {method}"
        )
    assert "RuntimeProtocol.SERVER_FEATURES" in service, "server handshake features missing"
    assert "RuntimeExecutionGate.tryEnter()" in service, "workspace operations not serialized"

    runner = (RUNTIME_SRC / "LinuxRunner.java").read_text(encoding="utf-8")
    assert "RuntimeExecutionGate.tryEnter()" in runner, "UI runner not serialized"

    print("[PASS] Static audits (Android-free workspace, protocol sync, auth dispatch, gate)")


def run_binding_check() -> None:
    script = PROJECT_DIR / "tests" / "check_binding.py"
    run_cmd([sys.executable, str(script)], "check_binding", cwd=REPO_ROOT, quiet=True)
    print("[PASS] check_binding.py")


def run_desktop_tests(work_dir: Path) -> None:
    classes = work_dir / "desktop-classes"
    classes.mkdir(parents=True, exist_ok=True)
    sources = [RUNTIME_SRC / name for name in PURE_SOURCES]
    test_source = PROJECT_DIR / "tests" / "workspace" / "WorkspaceDesktopTest.java"
    run_cmd(
        [
            "javac", "-encoding", "UTF-8", "--release", "8",
            "-Xlint:all", "-Xlint:-options", "-Xlint:-path", "-Werror",
            "-d", classes, *sources, test_source,
        ],
        "javac-desktop",
        cwd=work_dir,
    )
    run_cmd(
        [
            "java", "-Dfile.encoding=UTF-8", "-cp", classes,
            "dev.miuin.runtime.WorkspaceDesktopTest",
        ],
        "WorkspaceDesktopTest",
        cwd=work_dir,
    )


def run_protocol_tests(work_dir: Path, android_jar: Path | None) -> None:
    cp: list[str] = []
    if android_jar is not None:
        cp.append(str(android_jar))
    else:
        stub_src = work_dir / "protocol-stub-src" / "android" / "os" / "IBinder.java"
        stub_src.parent.mkdir(parents=True, exist_ok=True)
        stub_src.write_text(
            "package android.os;\npublic final class IBinder {\n"
            "    public static final int FIRST_CALL_TRANSACTION = 1;\n}\n",
            encoding="utf-8",
        )
        stub_classes = work_dir / "protocol-stub-classes"
        stub_classes.mkdir(parents=True, exist_ok=True)
        run_cmd(
            ["javac", "-encoding", "UTF-8", "--release", "8", "-Xlint:all",
             "-Xlint:-options", "-Xlint:-path", "-Werror",
             "-d", stub_classes, stub_src],
            "javac-protocol-stub",
            cwd=work_dir,
        )
        cp.append(str(stub_classes))

    server_classes = work_dir / "protocol-server-classes"
    server_classes.mkdir(parents=True, exist_ok=True)
    server_sources = [
        RUNTIME_SRC / "RuntimeProtocol.java",
        PROJECT_DIR / "tests" / "workspace" / "ProtocolServerTest.java",
    ]
    cmd = [
        "javac", "-encoding", "UTF-8", "--release", "8",
        "-Xlint:all", "-Xlint:-options", "-Xlint:-path", "-Werror",
        "-d", server_classes,
    ]
    if cp:
        cmd += ["-classpath", os.pathsep.join(cp)]
    cmd += [str(s) for s in server_sources]
    run_cmd(cmd, "javac-protocol-server", cwd=work_dir)
    run_cp = os.pathsep.join([str(server_classes)] + cp)
    run_cmd(
        ["java", "-Dfile.encoding=UTF-8", "-cp", run_cp,
         "dev.miuin.runtime.ProtocolServerTest"],
        "ProtocolServerTest",
        cwd=work_dir,
    )

    client_classes = work_dir / "protocol-client-classes"
    client_classes.mkdir(parents=True, exist_ok=True)
    client_sources = [
        CLIENT_SRC / "RuntimeProtocol.java",
        PROJECT_DIR / "tests" / "workspace" / "ProtocolClientTest.java",
    ]
    cmd = [
        "javac", "-encoding", "UTF-8", "--release", "8",
        "-Xlint:all", "-Xlint:-options", "-Xlint:-path", "-Werror",
        "-d", client_classes,
    ]
    if cp:
        cmd += ["-classpath", os.pathsep.join(cp)]
    cmd += [str(s) for s in client_sources]
    run_cmd(cmd, "javac-protocol-client", cwd=work_dir)
    run_cp = os.pathsep.join([str(client_classes)] + cp)
    run_cmd(
        ["java", "-Dfile.encoding=UTF-8", "-cp", run_cp,
         "dev.miuin.app.ProtocolClientTest"],
        "ProtocolClientTest",
        cwd=work_dir,
    )


def run_android_checks(work_dir: Path, sdk_dir: Path) -> None:
    android_jar = resolve_android_jar(sdk_dir)
    if android_jar is None:
        print(f"[SKIP] android-35/android.jar not found under {sdk_dir}; Android compile skipped")
        return

    runtime_classes = work_dir / "runtime-classes"
    runtime_classes.mkdir(parents=True, exist_ok=True)
    runtime_sources = sorted((PROJECT_DIR / "src").rglob("*.java"))
    run_cmd(
        [
            "javac", "-encoding", "UTF-8", "--release", "8",
            "-Xlint:all", "-Xlint:-options", "-Xlint:-path", "-Werror",
            "-classpath", android_jar,
            "-d", runtime_classes, *runtime_sources,
        ],
        "javac-runtime-android",
        cwd=work_dir,
    )
    print("[PASS] Runtime Android javac compile (Java 8, -Xlint:all -Werror)")

    client_classes = work_dir / "client-classes"
    client_classes.mkdir(parents=True, exist_ok=True)
    client_sources = [
        CLIENT_SRC / "RuntimeClient.java",
        CLIENT_SRC / "RuntimeProtocol.java",
        CLIENT_SRC / "RuntimeRemoteException.java",
        CLIENT_SRC / "SignatureTrust.java",
    ]
    missing = [s for s in client_sources if not s.is_file()]
    if missing:
        print(f"[SKIP] main-app client sources missing: {[s.name for s in missing]}")
    else:
        run_cmd(
            [
                "javac", "-encoding", "UTF-8", "--release", "8",
                "-Xlint:all", "-Xlint:-options", "-Xlint:-path", "-Xlint:-serial", "-Werror",
                "-classpath", android_jar,
                "-d", client_classes, *client_sources,
            ],
            "javac-client-android",
            cwd=work_dir,
        )
        print("[PASS] Main-app RuntimeClient Android javac compile (Java 8)")

    d8_jar = resolve_d8_jar(sdk_dir)
    if d8_jar is not None:
        dex_dir = work_dir / "runtime-dex"
        dex_dir.mkdir(parents=True, exist_ok=True)
        class_files = sorted(str(p) for p in runtime_classes.rglob("*.class"))
        run_cmd(
            [
                "java", "-cp", d8_jar, "com.android.tools.r8.D8",
                "--min-api", "26", "--lib", android_jar,
                "--output", dex_dir, *class_files,
            ],
            "d8-runtime",
            cwd=work_dir,
        )
        dex = dex_dir / "classes.dex"
        assert dex.is_file(), "d8 did not produce classes.dex"
        print(f"[PASS] Runtime d8 dex (minApi 26, classes.dex={dex.stat().st_size} bytes)")
    else:
        print("[SKIP] d8.jar not found; dex check skipped")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run Runtime workspace + protocol offline tests.")
    parser.add_argument("--sdk", type=Path, default=DEFAULT_SDK, help="Android SDK directory")
    parser.add_argument("--work-dir", type=Path, default=None, help="Scratch build directory")
    args = parser.parse_args(argv)

    audit_sources()
    run_binding_check()

    if args.work_dir is not None:
        work_dir = args.work_dir.resolve()
        work_dir.mkdir(parents=True, exist_ok=True)
        run_desktop_tests(work_dir)
        run_protocol_tests(work_dir, resolve_android_jar(args.sdk))
        run_android_checks(work_dir, args.sdk)
    else:
        with tempfile.TemporaryDirectory(prefix="miuin-workspace-test-") as tmp:
            work_dir = Path(tmp)
            run_desktop_tests(work_dir)
            run_protocol_tests(work_dir, resolve_android_jar(args.sdk))
            run_android_checks(work_dir, args.sdk)

    print("ALL RUNTIME WORKSPACE TESTS PASSED.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
