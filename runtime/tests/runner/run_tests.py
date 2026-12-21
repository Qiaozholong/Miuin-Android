#!/usr/bin/env python3
"""Reproducible JVM + Android (javac/d8) verification runner for LinuxRunner."""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
import tempfile
from pathlib import Path


def run_cmd(cmd: list[str], cwd: Path) -> None:
    print("[CMD]", " ".join(cmd))
    proc = subprocess.run(cmd, cwd=str(cwd))
    if proc.returncode != 0:
        raise SystemExit(proc.returncode)


def resolve_android_jar(sdk_dir: Path | None, explicit: Path | None) -> Path | None:
    if explicit is not None:
        return explicit.resolve()
    if sdk_dir is None:
        return None
    for candidate in (
        sdk_dir / "platforms" / "android-35" / "android.jar",
        sdk_dir / "android-35" / "android.jar",
    ):
        if candidate.is_file():
            return candidate.resolve()
    return None


def resolve_d8_jar(sdk_dir: Path | None, explicit: Path | None) -> Path | None:
    if explicit is not None:
        return explicit.resolve()
    if sdk_dir is None:
        return None
    candidates = [
        sdk_dir / "android-15" / "lib" / "d8.jar",
    ]
    bt = sdk_dir / "build-tools"
    if bt.is_dir():
        for child in sorted(bt.iterdir(), reverse=True):
            candidates.append(child / "lib" / "d8.jar")
    for candidate in candidates:
        if candidate.is_file():
            return candidate.resolve()
    return None


def run_static_audit(android_sources: list[Path]) -> None:
    forbidden_tokens = [
        "android.webkit",
        "android.util.Log",
        "/sdcard",
        "/storage/emulated",
        "EXTERNAL_STORAGE",
        "getExternalStorage",
    ]
    for src in android_sources:
        text = src.read_text(encoding="utf-8")
        for token in forbidden_tokens:
            if token in text:
                raise SystemExit(f"[FAIL] Static audit: forbidden token '{token}' found in {src.name}")
    print("[PASS] Static security audit (zero WebView, zero Log, zero shared storage)")


def run_android_stub_contract_test(
    project_root: Path, work_root: Path, android_sources: list[Path]
) -> None:
    stub_src = work_root / "android-stub-src"
    stub_out = work_root / "android-stub-classes"
    stub_src.mkdir(parents=True, exist_ok=True)
    stub_out.mkdir(parents=True, exist_ok=True)

    stubs = {
        "android/content/pm/ApplicationInfo.java": """package android.content.pm;
public class ApplicationInfo {
    public String nativeLibraryDir;
}
""",
        "android/content/Context.java": """package android.content;
import android.content.pm.ApplicationInfo;
import java.io.File;
public class Context {
    private final File filesDir;
    private final ApplicationInfo appInfo;
    private final Context appContext;
    public Context(File filesDir, String nativeLibraryDir, Context appContext) {
        this.filesDir = filesDir;
        this.appInfo = new ApplicationInfo();
        this.appInfo.nativeLibraryDir = nativeLibraryDir;
        this.appContext = appContext;
    }
    public Context getApplicationContext() { return appContext; }
    public File getFilesDir() { return filesDir; }
    public ApplicationInfo getApplicationInfo() { return appInfo; }
}
""",
        "android/os/Process.java": """package android.os;
public final class Process {
    public static int myPid() { return 4242; }
    public static int myUid() { return 10123; }
}
""",
        "android/system/ErrnoException.java": """package android.system;
public final class ErrnoException extends Exception {
    private static final long serialVersionUID = 1L;
    public final int errno;
    public ErrnoException(String functionName, int errno) {
        super(functionName + " failed: " + errno);
        this.errno = errno;
    }
}
""",
        "android/system/OsConstants.java": """package android.system;
public final class OsConstants {
    public static final int SIGTERM = 15;
    public static final int SIGKILL = 9;
}
""",
        "android/system/Os.java": """package android.system;
public final class Os {
    public static void kill(int pid, int signal) throws ErrnoException {
        throw new ErrnoException("kill", 3);
    }
}
""",
        "dev/miuin/runtime/LinuxRunnerContractTest.java": """package dev.miuin.runtime;
import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

public final class LinuxRunnerContractTest {
    private static void check(String name, boolean cond) {
        if (!cond) throw new AssertionError("FAILED: " + name);
    }
    public static void main(String[] args) throws Exception {
        // 1. Null context rejected
        try {
            new LinuxRunner(null);
            check("null context must throw", false);
        } catch (IllegalArgumentException expected) {
        }

        // 2. Constructible before rootfs exists, uses applicationContext
        File base = Files.createTempDirectory("miuin-contract-").toFile();
        try {
            File appFiles = new File(base, "app-files");
            File activityFiles = new File(base, "activity-files");
            File nativeLib = new File(base, "native-lib");
            appFiles.mkdirs();
            nativeLib.mkdirs();

            Context appCtx = new Context(appFiles, nativeLib.getAbsolutePath(), null);
            Context activityCtx = new Context(activityFiles, "/wrong/path", appCtx);
            LinuxRunner runner = new LinuxRunner(activityCtx);

            // Idle cancel is safe
            runner.cancel();

            // Seccomp toggles
            check("initial isUsingNoSeccomp false", !runner.isUsingNoSeccomp());
            runner.setForceNoSeccomp(true);
            check("forced noSeccomp true", runner.isUsingNoSeccomp());
            runner.setForceNoSeccomp(false);
            check("forced seccomp enabled", !runner.isUsingNoSeccomp());
            runner.resetSeccompAutoDetect();
            check("reset auto detect", !runner.isUsingNoSeccomp());

            // Missing libproot_exec.so throws IOException without echoing user command
            String secret = "CONTRACT_SECRET_CMD_778899";
            try {
                runner.run("echo " + secret, 5);
                check("missing proot binary must throw", false);
            } catch (IOException expected) {
                check("error mentions libproot_exec.so", expected.getMessage().contains("libproot_exec.so"));
                check("secret not leaked", !expected.getMessage().contains(secret));
            }
            System.out.println("[PASS] LinuxRunnerContractTest (Android Context contract verified)");
        } finally {
            deleteTree(base);
        }
    }
    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] c = f.listFiles();
            if (c != null) for (File x : c) deleteTree(x);
        }
        f.delete();
    }
}
""",
    }

    stub_files: list[str] = []
    for rel, content in stubs.items():
        target = stub_src / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(content, encoding="utf-8")
        stub_files.append(str(target))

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
            "-Xlint:-path",
            "-Werror",
            "-classpath",
            str(stub_out),
            "-d",
            str(stub_out),
            *stub_files,
            *[str(p) for p in android_sources],
        ],
        cwd=project_root,
    )
    run_cmd(
        [
            "java",
            "-Dfile.encoding=UTF-8",
            "-cp",
            str(stub_out),
            "dev.miuin.runtime.LinuxRunnerContractTest",
        ],
        cwd=project_root,
    )


def main(argv: list[str] | None = None) -> int:
    project_root = Path(__file__).resolve().parent.parent.parent
    parser = argparse.ArgumentParser(
        description="Compile and run pure-Java JVM tests plus optional Android javac/d8 checks for LinuxRunner."
    )
    parser.add_argument(
        "--sdk",
        type=Path,
        default=None,
        help="Optional Android SDK root containing android-35/android.jar and build-tools d8.jar",
    )
    parser.add_argument(
        "--android-jar",
        type=Path,
        default=None,
        help="Optional explicit path to android-35/android.jar",
    )
    parser.add_argument(
        "--d8-jar",
        type=Path,
        default=None,
        help="Optional explicit path to d8.jar",
    )
    parser.add_argument(
        "--work-dir",
        type=Path,
        default=None,
        help="Optional scratch directory for build outputs (defaults to a temp directory)",
    )
    args = parser.parse_args(argv)

    src_dir = project_root / "src" / "dev" / "miuin" / "runtime"
    test_file = project_root / "tests" / "runner" / "LinuxRunnerTest.java"

    pure_sources = [
        src_dir / "LinuxProcessTree.java",
        src_dir / "LinuxProcessEngine.java",
    ]
    android_sources = pure_sources + [
        src_dir / "RuntimeExecutionGate.java",
        src_dir / "LinuxRunner.java",
    ]

    def run_in_dir(work_root: Path) -> None:
        run_static_audit(android_sources)

        jvm_out = work_root / "jvm-classes"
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
                "-Xlint:-path",
                "-Werror",
                "-classpath",
                str(jvm_out),
                "-d",
                str(jvm_out),
                *[str(p) for p in pure_sources],
                str(test_file),
            ],
            cwd=project_root,
        )

        run_cmd(
            [
                "java",
                "-Dfile.encoding=UTF-8",
                "-cp",
                str(jvm_out),
                "dev.miuin.runtime.LinuxRunnerTest",
            ],
            cwd=project_root,
        )

        run_android_stub_contract_test(project_root, work_root, android_sources)

        android_jar = resolve_android_jar(args.sdk, args.android_jar)
        if android_jar is not None:
            if not android_jar.is_file():
                print(f"[FAIL] android.jar not found: {android_jar}", file=sys.stderr)
                raise SystemExit(1)

            android_out = work_root / "android-classes"
            android_out.mkdir(parents=True, exist_ok=True)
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
                    "-Xlint:-path",
                    "-Werror",
                    "-classpath",
                    str(android_jar),
                    "-d",
                    str(android_out),
                    *[str(p) for p in android_sources],
                ],
                cwd=project_root,
            )
            print("[PASS] Android javac compilation (compileSdk 35, Java 8, -Xlint:all -Werror)")

            d8_jar = resolve_d8_jar(args.sdk, args.d8_jar)
            if d8_jar is not None:
                if not d8_jar.is_file():
                    print(f"[FAIL] d8.jar not found: {d8_jar}", file=sys.stderr)
                    raise SystemExit(1)
                dex_out = work_root / "dex"
                dex_out.mkdir(parents=True, exist_ok=True)
                class_files = sorted(str(p) for p in android_out.rglob("*.class"))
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
                        str(dex_out),
                        *class_files,
                    ],
                    cwd=project_root,
                )
                dex_file = dex_out / "classes.dex"
                if not dex_file.is_file():
                    print("[FAIL] d8 did not produce classes.dex", file=sys.stderr)
                    raise SystemExit(1)
                print(
                    f"[PASS] Android d8 dexing (minApi 26, classes.dex={dex_file.stat().st_size} bytes)"
                )

    if args.work_dir is not None:
        args.work_dir.mkdir(parents=True, exist_ok=True)
        run_in_dir(args.work_dir.resolve())
    else:
        with tempfile.TemporaryDirectory(prefix="miuin-runner-test-") as tmp_str:
            run_in_dir(Path(tmp_str))

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
