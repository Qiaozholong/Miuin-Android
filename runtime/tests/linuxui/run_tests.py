#!/usr/bin/env python3
"""Offline verification suite for LinuxActivity (native Chinese Linux Lab UI).

Runs:
1. Static source, security, edge-to-edge/IME startup, layout, and shared-contract audit.
2. Java 8 (--release 8, -Xlint:all -Werror) compilation + d8 (--min-api 26) verification
   using scratch stubs (or real LinuxInstaller/LinuxRunner when present).
3. Pure JVM unit tests (LinuxUiLogicTest) for self-check evaluation, busy/cancel/retry/lifecycle
   state machine, command validation, and output truncation.
4. Real Python3 execution check on the embedded self-check Python script against a temp dir.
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
LINUX_ACTIVITY = PROJECT_DIR / "src" / "dev" / "miuin" / "runtime" / "LinuxActivity.java"
LOGIC_TEST = PROJECT_DIR / "tests" / "linuxui" / "LinuxUiLogicTest.java"
DEFAULT_SDK = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "sdk")


STUB_INSTALLER = """\
package dev.miuin.runtime;
import android.content.Context;
import java.io.IOException;
import java.util.function.Consumer;
public final class LinuxInstaller {
    private LinuxInstaller() {}
    public static void ensure(Context context, Consumer<String> progress) throws IOException {
        if (progress != null) progress.accept("stub");
    }
}
"""

STUB_RUNNER = """\
package dev.miuin.runtime;
import android.content.Context;
import java.io.IOException;
public class LinuxRunner {
    public LinuxRunner(Context context) {}
    public String run(String command, int timeoutSeconds) throws IOException {
        return "[exit=0]\\n";
    }
    public void cancel() {}
}
"""

STUB_MAIN_ACTIVITY = """\
package dev.miuin.runtime;
import android.app.Activity;
public class MainActivity extends Activity {}
"""


def run_cmd(cmd: list[str | Path], label: str) -> subprocess.CompletedProcess[str]:
    proc = subprocess.run(
        [str(x) for x in cmd],
        text=True,
        encoding="utf-8",
        errors="replace",
        capture_output=True,
    )
    if proc.returncode != 0:
        detail = "\n".join(x for x in ((proc.stdout or "").strip(), (proc.stderr or "").strip()) if x)
        raise AssertionError(f"{label} failed (exit={proc.returncode}):\n{detail}")
    return proc


def resolve_android_jar(sdk_dir: Path) -> Path:
    for candidate in (
        sdk_dir / "platforms" / "android-35" / "android.jar",
        sdk_dir / "android-35" / "android.jar",
    ):
        if candidate.is_file():
            return candidate
    raise SystemExit(f"android-35/android.jar not found under {sdk_dir}")


def resolve_d8_jar(sdk_dir: Path) -> Path:
    candidates = [sdk_dir / "android-15" / "lib" / "d8.jar"]
    bt = sdk_dir / "build-tools"
    if bt.is_dir():
        for d in sorted(bt.iterdir(), reverse=True):
            candidates.append(d / "lib" / "d8.jar")
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    raise SystemExit(f"d8.jar not found under {sdk_dir}")


def strip_java_comments(src: str) -> str:
    without_block = re.sub(r"/\*.*?\*/", "", src, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", without_block)


def audit_source() -> None:
    src = LINUX_ACTIVITY.read_text(encoding="utf-8")
    code = strip_java_comments(src)

    # Package & zero external/R/WebView/Log dependencies
    assert "package dev.miuin.runtime;" in code, "Expected package dev.miuin.runtime"
    assert "import androidx." not in code, "Must not use AndroidX dependencies"
    assert "import android.webkit." not in code, "LinuxActivity must not touch WebView"
    assert "android.util.Log" not in code, "Must not import or reference android.util.Log (no sensitive logs)"
    assert not re.search(r"\bLog\.[vdiwea]\s*\(", code), "Must not call Log.* methods"
    assert not re.search(r"\bR\.(id|layout|string|drawable|color|style)\.", code), (
        "Must be programmatic UI without R.* references (manifest applicationId differs from package)"
    )

    # No external command execution via Intents
    for forbidden in ("getIntent(", "getStringExtra(", "getExtras(", "getData("):
        assert forbidden not in code, f"Must not read external commands via Intent API: {forbidden}"
    assert "protected void onNewIntent(Intent intent)" in code, "Must override onNewIntent to ignore external intents"

    # Explicit Intent to dev.miuin.runtime.MainActivity
    assert "intent.setClassName(\"dev.miuin.app\", \"dev.miuin.app.MainActivity\")" in code, (
        "打开 Miuin must launch dev.miuin.app.MainActivity via explicit Intent"
    )

    # Edge-to-edge & IME insets strictly after setContentView, without getInsetsController
    assert "getInsetsController(" not in code, "Never call getInsetsController() before/during startup"
    on_create_idx = code.index("protected void onCreate(")
    on_new_intent_idx = code.index("protected void onNewIntent(")
    on_create_body = code[on_create_idx:on_new_intent_idx]
    assert on_create_body.index("setContentView(rootContainer)") < on_create_body.index(
        "configureInsets(rootContainer)"
    ), "configureInsets(rootContainer) must run AFTER setContentView(rootContainer)"
    assert "WindowInsets.Type.systemBars()" in code, "Must handle systemBars insets"
    assert "WindowInsets.Type.displayCutout()" in code, "Must handle displayCutout insets"
    assert "WindowInsets.Type.ime()" in code, "Must handle IME insets"

    # Short-screen readability & scrollable selectable output
    assert "setFillViewport(true)" in code, "Main ScrollView must set fillViewport(true)"
    assert "setTextIsSelectable(true)" in code, "Output TextView must be selectable"

    # Required Chinese UI controls & explanations
    for text in (
        "打开 Miuin",
        "重试初始化",
        "自检",
        "长任务",
        "停止",
        "执行",
        "sleep 60",
        "/workspace/.miuin_linux_lab_selfcheck.json",
        "离线",
        "PRoot",
        "UID",
    ):
        assert text in code, f"Missing required UI text or contract marker: {text}"

    # Shared contract calls
    assert "LinuxInstaller.ensure(" in code, "Must call LinuxInstaller.ensure(Context, Consumer<String>)"
    assert "new LinuxRunner(" in code, "Must construct reusable LinuxRunner(Context)"
    assert "runner.run(" in code, "Must execute via LinuxRunner.run(command, timeoutSeconds)"
    assert "linuxRunner.cancel()" in code, "Must cancel via LinuxRunner.cancel()"

    print("PASS [1/4]: Static security, insets, layout, and contract audit")


def test_compile_dex_and_jvm(sdk_dir: Path, work_dir: Path) -> None:
    android_jar = resolve_android_jar(sdk_dir)
    d8_jar = resolve_d8_jar(sdk_dir)

    stubs_dir = work_dir / "test-stubs" / "dev" / "miuin" / "runtime"
    classes_dir = work_dir / "test-classes"
    dex_dir = work_dir / "test-dex"
    for d in (stubs_dir, classes_dir, dex_dir):
        if d.exists():
            shutil.rmtree(d)
        d.mkdir(parents=True, exist_ok=True)

    # Always compile LinuxActivity independently against the shared-contract scratch stubs
    # so UI verification never depends on other modules' helper classes or in-progress edits.
    stub_installer = stubs_dir / "LinuxInstaller.java"
    stub_installer.write_text(STUB_INSTALLER, encoding="utf-8")

    stub_runner = stubs_dir / "LinuxRunner.java"
    stub_runner.write_text(STUB_RUNNER, encoding="utf-8")

    stub_main = stubs_dir / "MainActivity.java"
    stub_main.write_text(STUB_MAIN_ACTIVITY, encoding="utf-8")

    sources: list[Path] = [
        LINUX_ACTIVITY,
        LOGIC_TEST,
        stub_installer,
        stub_runner,
        stub_main,
    ]
    classpath_parts = [str(android_jar)]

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
            os.pathsep.join(classpath_parts),
            "-d",
            classes_dir,
            *sources,
        ],
        "javac (--release 8 -Xlint:all -Werror)",
    )

    # Also verify d8 (--min-api 26) on compiled classes (excluding unit test class)
    app_classes = [
        p
        for p in sorted(classes_dir.rglob("*.class"))
        if not p.name.startswith("LinuxUiLogicTest")
    ]
    run_cmd(
        [
            "java",
            "-cp",
            d8_jar,
            "com.android.tools.r8.D8",
            "--lib",
            android_jar,
            "--min-api",
            "26",
            "--output",
            dex_dir,
            *app_classes,
        ],
        "d8 (--min-api 26)",
    )
    assert (dex_dir / "classes.dex").is_file(), "d8 did not produce classes.dex"
    print("PASS [2/4]: Java 8 compile (-Xlint:all -Werror) and d8 (--min-api 26)")

    # Run pure JVM unit tests
    jvm_cp = os.pathsep.join([str(classes_dir), str(android_jar)])
    res = run_cmd(
        ["java", "-cp", jvm_cp, "dev.miuin.runtime.LinuxUiLogicTest"],
        "LinuxUiLogicTest",
    )
    print(f"PASS [3/4]: {(res.stdout or '').strip()}")


def test_embedded_python_selfcheck(work_dir: Path) -> None:
    """Extract the python3 -c body from LinuxActivity.java and run it against a temp workspace."""
    src = LINUX_ACTIVITY.read_text(encoding="utf-8")
    m = re.search(
        r'sb\.append\("python3 -c \'\\n"\);(.*?)sb\.append\("\'\\n"\);',
        src,
        flags=re.DOTALL,
    )
    assert m, "Could not locate embedded python3 -c block in buildSelfCheckCommand"

    # Compile a tiny one-line command dump via Java would also work, or evaluate directly
    py_lines: list[str] = []
    for raw_line in m.group(1).splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if "spec.leftOperand" in line:
            py_lines.append("a, b, c = 17, 23, 9")
            continue
        if "spec.token" in line:
            py_lines.append('tok = "sc1234abcd"')
            continue
        if "spec.reservedFile" in line:
            py_lines.append('path = "__TEST_PATH__"')
            continue
        str_match = re.match(r'^sb\.append\("(.*)"\);$', line)
        if str_match:
            decoded = (
                str_match.group(1)
                .replace(r"\"", '"')
                .replace(r"\n", "")
                .replace(r"\\", "\\")
            )
            py_lines.append(decoded)

    script = "\n".join(py_lines) + "\n"
    test_file = work_dir / ".miuin_linux_lab_selfcheck.json"
    if test_file.exists():
        test_file.unlink()
    script = script.replace("__TEST_PATH__", test_file.as_posix())

    proc = run_cmd([sys.executable, "-c", script], "embedded python3 self-check execution")
    out = proc.stdout or ""
    assert "SELFCHECK_PY_ARITH=400" in out, f"Unexpected arithmetic output:\n{out}"
    assert "SELFCHECK_JSON_TOKEN=sc1234abcd" in out, f"Missing token roundtrip:\n{out}"
    assert "SELFCHECK_JSON_OK=1" in out, f"JSON self-check did not report OK=1:\n{out}"
    assert test_file.is_file(), "JSON file was not written to disk"
    print("PASS [4/4]: Embedded Python3 self-check syntax and JSON write/read execution")


def main() -> None:
    parser = argparse.ArgumentParser(description="Run LinuxActivity UI tests.")
    parser.add_argument(
        "--sdk",
        type=Path,
        default=Path(os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME") or DEFAULT_SDK),
        help="Android SDK directory containing android-35/android.jar and build-tools/android-15",
    )
    parser.add_argument(
        "--work-dir",
        type=Path,
        default=None,
        help="Optional scratch build directory (defaults to a temporary directory)",
    )
    args = parser.parse_args()

    audit_source()
    if args.work_dir is not None:
        args.work_dir.mkdir(parents=True, exist_ok=True)
        test_compile_dex_and_jvm(args.sdk, args.work_dir)
        test_embedded_python_selfcheck(args.work_dir)
    else:
        with tempfile.TemporaryDirectory(prefix="miuin-linuxui-test-") as tmp:
            tmp_path = Path(tmp)
            test_compile_dex_and_jvm(args.sdk, tmp_path)
            test_embedded_python_selfcheck(tmp_path)

    print("ALL LINUX-UI TESTS PASSED.")


if __name__ == "__main__":
    main()
