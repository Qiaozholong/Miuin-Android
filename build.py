#!/usr/bin/env python3
"""Reproducible local APK builder for Miuin Android 0.9.0-preview01.

Compiles Java 8 sources + local libs/*.jar with javac and d8, links resources
and assets with aapt2, aligns with zipalign, signs with apksigner (v2/v3),
and verifies the resulting APK without leaking local paths or signing secrets.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import re
import secrets
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

IS_WINDOWS = os.name == "nt"
DEFAULT_MIN_SDK = 26
DEFAULT_TARGET_SDK = 35
DEFAULT_VERSION_CODE = 1
DEFAULT_VERSION_NAME = "0.9.0-preview01"
EXPECTED_PACKAGE = "dev.miuin.preview"

FORBIDDEN_APK_SUFFIXES = (".p12", ".jks", ".keystore", ".pfx", ".pass", ".pem", ".key")
IGNORED_ASSET_NAMES = {".DS_Store", "Thumbs.db", "__pycache__"}


def exe_name(base: str) -> str:
    return f"{base}.exe" if IS_WINDOWS else base


def resolve_jdk_tool(jdk_dir: Path | None, name: str) -> Path:
    candidates: list[Path] = []
    if jdk_dir is not None:
        candidates.append(jdk_dir / "bin" / exe_name(name))
        candidates.append(jdk_dir / exe_name(name))
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidates.append(Path(java_home) / "bin" / exe_name(name))
    for path in candidates:
        if path.is_file():
            return path.resolve()
    found = shutil.which(exe_name(name)) or shutil.which(name)
    if found:
        return Path(found).resolve()
    raise SystemExit(
        f"Missing JDK tool '{name}'. Pass --jdk <path> or set JAVA_HOME / PATH."
    )


def resolve_android_jar(sdk_dir: Path | None, explicit_jar: Path | None) -> Path:
    if explicit_jar is not None:
        if not explicit_jar.is_file():
            raise SystemExit(f"Specified --android-jar not found: {explicit_jar}")
        return explicit_jar.resolve()

    if sdk_dir is None:
        raise SystemExit(
            "Android SDK path required. Pass --sdk <dir> (or set ANDROID_SDK_ROOT / ANDROID_HOME)."
        )

    direct_candidates = [
        sdk_dir / "platforms" / f"android-{DEFAULT_TARGET_SDK}" / "android.jar",
        sdk_dir / f"android-{DEFAULT_TARGET_SDK}" / "android.jar",
    ]
    for candidate in direct_candidates:
        if candidate.is_file():
            return candidate.resolve()

    for match in sorted(sdk_dir.rglob("android.jar")):
        if f"android-{DEFAULT_TARGET_SDK}" in match.parts:
            return match.resolve()

    raise SystemExit(
        f"Could not locate android-{DEFAULT_TARGET_SDK}/android.jar under SDK directory: {sdk_dir}"
    )


def _is_valid_build_tools_dir(directory: Path) -> bool:
    return (
        directory.is_dir()
        and (directory / exe_name("aapt2")).is_file()
        and (directory / exe_name("zipalign")).is_file()
        and (directory / "lib" / "d8.jar").is_file()
        and (directory / "lib" / "apksigner.jar").is_file()
    )


def resolve_build_tools(sdk_dir: Path | None, explicit_dir: Path | None) -> Path:
    if explicit_dir is not None:
        if not _is_valid_build_tools_dir(explicit_dir):
            raise SystemExit(
                f"Specified --build-tools directory is missing aapt2/zipalign/lib/d8.jar/lib/apksigner.jar: {explicit_dir}"
            )
        return explicit_dir.resolve()

    if sdk_dir is None:
        raise SystemExit(
            "Android SDK path required. Pass --sdk <dir> or --build-tools <dir>."
        )

    candidates: list[Path] = []
    std_bt = sdk_dir / "build-tools"
    if std_bt.is_dir():
        versions = sorted(
            [p for p in std_bt.iterdir() if p.is_dir()],
            key=lambda p: p.name,
            reverse=True,
        )
        candidates.extend(versions)

    # Support compact SDK layout where Android 15 (API 35) build-tools live under android-15/
    candidates.append(sdk_dir / "android-15")

    for candidate in candidates:
        if _is_valid_build_tools_dir(candidate):
            return candidate.resolve()

    for aapt2_path in sorted(sdk_dir.rglob(exe_name("aapt2"))):
        parent = aapt2_path.parent
        if _is_valid_build_tools_dir(parent):
            return parent.resolve()

    raise SystemExit(
        f"Could not locate Android build-tools (aapt2, zipalign, lib/d8.jar, lib/apksigner.jar) under: {sdk_dir}"
    )


def run_cmd(
    args: list[str | Path],
    *,
    cwd: Path,
    capture: bool = False,
    label: str = "",
) -> subprocess.CompletedProcess[str]:
    cmd = [str(a) for a in args]
    try:
        return subprocess.run(
            cmd,
            cwd=cwd,
            check=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            capture_output=capture,
        )
    except subprocess.CalledProcessError as exc:
        detail = ""
        if capture:
            out = (exc.stdout or "").strip()
            err = (exc.stderr or "").strip()
            detail = "\n".join(x for x in (out, err) if x)
        msg = f"Step failed ({label or Path(cmd[0]).name}), exit={exc.returncode}"
        if detail:
            msg += f":\n{detail}"
        raise SystemExit(msg) from exc


def stage_assets(
    assets_dir: Path,
    staged_dir: Path,
    portrait_override: Path | None,
) -> Path:
    if not assets_dir.is_dir():
        raise SystemExit(f"Assets directory not found: {assets_dir}")

    if staged_dir.exists():
        shutil.rmtree(staged_dir)

    def _ignore(_dir: str, names: list[str]) -> set[str]:
        return {n for n in names if n in IGNORED_ASSET_NAMES}

    shutil.copytree(assets_dir, staged_dir, ignore=_ignore)

    if portrait_override is not None:
        if not portrait_override.is_file():
            raise SystemExit(f"Portrait override file not found: {portrait_override}")
        if portrait_override.suffix.lower() not in (".html", ".htm"):
            raise SystemExit(
                f"Portrait override must be an HTML file (.html/.htm): {portrait_override}"
            )
        target = staged_dir / "portrait.html"
        shutil.copyfile(portrait_override, target)
        print("Portrait asset: private build-time override applied to staged assets/portrait.html")
    else:
        print("Portrait asset: public assets/portrait.html")

    return staged_dir


def collect_java_sources(src_dirs: list[Path]) -> list[Path]:
    sources: list[Path] = []
    for src_dir in src_dirs:
        if not src_dir.is_dir():
            raise SystemExit(f"Source directory not found: {src_dir}")
        sources.extend(sorted(src_dir.rglob("*.java")))
    if not sources:
        raise SystemExit("No .java source files found to compile.")
    return sources


def collect_lib_jars(libs_dir: Path) -> list[Path]:
    if not libs_dir.is_dir():
        return []
    return sorted(p.resolve() for p in libs_dir.glob("*.jar") if p.is_file())


def should_merge_jar_resource(entry_name: str) -> bool:
    if not entry_name or entry_name.endswith("/"):
        return False
    lower = entry_name.lower()
    if lower.endswith(".class"):
        return False
    if lower in ("androidmanifest.xml", "resources.arsc"):
        return False
    if lower.startswith(("res/", "assets/")):
        return False
    if re.fullmatch(r"classes\d*\.dex", lower):
        return False
    if lower.startswith("meta-inf/"):
        if lower in ("meta-inf/manifest.mf", "meta-inf/index.list"):
            return False
        if lower.startswith("meta-inf/versions/"):
            return False
        if lower.endswith((".sf", ".dsa", ".rsa", ".ec")):
            return False
        return False
    if lower.endswith(FORBIDDEN_APK_SUFFIXES):
        return False
    return True


def package_dex_and_resources(
    apk_path: Path,
    dex_dir: Path,
    lib_jars: list[Path],
) -> list[str]:
    dex_files = sorted(dex_dir.glob("classes*.dex"))
    if not dex_files:
        raise SystemExit("d8 produced no classes*.dex files.")

    merged_resources: list[str] = []
    with zipfile.ZipFile(apk_path, "a") as apk_zip:
        existing = set(apk_zip.namelist())
        for dex in dex_files:
            apk_zip.write(dex, dex.name, compress_type=zipfile.ZIP_STORED)
            existing.add(dex.name)

        for jar_path in lib_jars:
            with zipfile.ZipFile(jar_path, "r") as jar_zip:
                for info in jar_zip.infolist():
                    name = info.filename
                    if name in existing or not should_merge_jar_resource(name):
                        continue
                    apk_zip.writestr(
                        name,
                        jar_zip.read(name),
                        compress_type=zipfile.ZIP_DEFLATED,
                    )
                    existing.add(name)
                    merged_resources.append(name)

    return merged_resources


def ensure_keystore(
    keytool: Path,
    keystore_path: Path,
    store_pass_file: Path,
    alias: str,
    allow_create: bool,
    cwd: Path,
) -> None:
    if keystore_path.is_file():
        if not store_pass_file.is_file():
            raise SystemExit(
                f"Keystore exists but password file is missing: {store_pass_file}"
            )
        return

    if not allow_create:
        raise SystemExit(
            f"Keystore not found: {keystore_path}. Pass --create-keystore to generate a local test keystore."
        )

    keystore_path.parent.mkdir(parents=True, exist_ok=True)
    store_pass_file.parent.mkdir(parents=True, exist_ok=True)

    # Generate high-entropy password without ever printing it.
    token = secrets.token_urlsafe(32)
    store_pass_file.write_text(token, encoding="ascii")
    try:
        os.chmod(store_pass_file, 0o600)
    except OSError:
        pass

    run_cmd(
        [
            keytool,
            "-genkeypair",
            "-keystore",
            keystore_path,
            "-storetype",
            "PKCS12",
            "-storepass:file",
            store_pass_file,
            "-keypass:file",
            store_pass_file,
            "-alias",
            alias,
            "-keyalg",
            "RSA",
            "-keysize",
            "2048",
            "-validity",
            "3650",
            "-dname",
            "CN=Miuin Preview Local Test, O=Local Development, C=CN",
        ],
        cwd=cwd,
        capture=True,
        label="keytool-genkeypair",
    )
    print(f"Created local test keystore: {keystore_path.name} (alias={alias})")


def verify_apk(
    apk_path: Path,
    java: Path,
    build_tools: Path,
    min_sdk: int,
    expected_portrait_bytes: bytes | None,
    cwd: Path,
) -> None:
    apksigner_jar = build_tools / "lib" / "apksigner.jar"
    zipalign = build_tools / exe_name("zipalign")
    aapt2 = build_tools / exe_name("aapt2")

    # 1. Verify APK signature schemes v2 and v3
    sig_proc = run_cmd(
        [
            java,
            "-jar",
            apksigner_jar,
            "verify",
            "--verbose",
            "--min-sdk-version",
            str(min_sdk),
            apk_path,
        ],
        cwd=cwd,
        capture=True,
        label="apksigner-verify",
    )
    sig_out = sig_proc.stdout or ""
    v2_ok = "Verified using v2 scheme (APK Signature Scheme v2): true" in sig_out
    v3_ok = "Verified using v3 scheme (APK Signature Scheme v3): true" in sig_out
    if not (v2_ok and v3_ok):
        raise SystemExit(
            f"APK signature verification failed v2/v3 check (v2={v2_ok}, v3={v3_ok}):\n{sig_out}"
        )

    # 2. Verify 4-byte zipalign
    run_cmd(
        [zipalign, "-c", "4", apk_path],
        cwd=cwd,
        capture=True,
        label="zipalign-check",
    )

    # 3. Verify manifest badging (package, SDK versions, zero permissions)
    badging_proc = run_cmd(
        [aapt2, "dump", "badging", apk_path],
        cwd=cwd,
        capture=True,
        label="aapt2-badging",
    )
    badging = badging_proc.stdout or ""
    if f"package: name='{EXPECTED_PACKAGE}'" not in badging:
        raise SystemExit(f"Unexpected package in APK badging:\n{badging}")
    if f"minSdkVersion:'{min_sdk}'" not in badging and f"sdkVersion:'{min_sdk}'" not in badging:
        raise SystemExit(f"Unexpected minSdkVersion in APK badging:\n{badging}")
    if f"targetSdkVersion:'{DEFAULT_TARGET_SDK}'" not in badging:
        raise SystemExit(f"Unexpected targetSdkVersion in APK badging:\n{badging}")
    if "uses-permission:" in badging:
        raise SystemExit(
            f"APK must not declare any uses-permission (found in badging):\n{badging}"
        )

    # 4. Verify SandboxService isolatedProcess=true and exported=false
    xml_proc = run_cmd(
        [aapt2, "dump", "xmltree", apk_path, "--file", "AndroidManifest.xml"],
        cwd=cwd,
        capture=True,
        label="aapt2-xmltree",
    )
    xml_out = xml_proc.stdout or ""
    service_idx = xml_out.find("E: service")
    if service_idx < 0:
        raise SystemExit("AndroidManifest.xml is missing <service> declaration.")
    service_block = xml_out[service_idx:]
    if "dev.miuin.preview.SandboxService" not in service_block and ".SandboxService" not in service_block:
        raise SystemExit("AndroidManifest.xml is missing .SandboxService declaration.")
    if not re.search(r"isolatedProcess[^=\n]*=(?:true|0xffffffff)\b", service_block):
        raise SystemExit("SandboxService is missing android:isolatedProcess=\"true\".")
    if not re.search(r"exported[^=\n]*=(?:false|0x0)\b", service_block):
        raise SystemExit("SandboxService is missing android:exported=\"false\".")

    # 5. Inspect APK archive contents
    with zipfile.ZipFile(apk_path, "r") as zf:
        names = set(zf.namelist())
        required = {
            "AndroidManifest.xml",
            "resources.arsc",
            "classes.dex",
            "assets/index.html",
            "assets/portrait.html",
        }
        missing = sorted(required - names)
        if missing:
            raise SystemExit(f"APK is missing required entries: {', '.join(missing)}")

        leaked = [n for n in names if n.lower().endswith(FORBIDDEN_APK_SUFFIXES)]
        if leaked:
            raise SystemExit(f"Forbidden key/secret files found inside APK: {leaked}")

        portrait_bytes = zf.read("assets/portrait.html")
        portrait_sha = hashlib.sha256(portrait_bytes).hexdigest()[:16]
        if expected_portrait_bytes is not None and portrait_bytes != expected_portrait_bytes:
            raise SystemExit("APK assets/portrait.html bytes do not match staged portrait source.")

        asset_entries = sorted(n for n in names if n.startswith("assets/"))
        dex_entries = sorted(n for n in names if re.fullmatch(r"classes\d*\.dex", n))

    print(
        f"Verified APK: v2=true, v3=true, zipalign=ok, permissions=0, "
        f"isolatedService=ok, dex={len(dex_entries)}, assets={len(asset_entries)}, "
        f"portrait_sha256_prefix={portrait_sha}"
    )


def parse_args(argv: list[str]) -> argparse.Namespace:
    script_dir = Path(__file__).resolve().parent
    default_sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    default_jdk = os.environ.get("JAVA_HOME")
    default_ks = os.environ.get("MIUIN_KEYSTORE")
    default_pass = os.environ.get("MIUIN_STORE_PASS_FILE")
    default_alias = os.environ.get("MIUIN_KEY_ALIAS", "miuin-preview")

    parser = argparse.ArgumentParser(
        description="Build and verify Miuin Android 0.9.0-preview01 APK."
    )
    parser.add_argument(
        "--sdk",
        type=Path,
        default=Path(default_sdk) if default_sdk else None,
        help="Android SDK root containing android-35/android.jar and build-tools (or env ANDROID_SDK_ROOT).",
    )
    parser.add_argument(
        "--android-jar",
        type=Path,
        default=None,
        help="Explicit path to android-35/android.jar.",
    )
    parser.add_argument(
        "--build-tools",
        type=Path,
        default=None,
        help="Explicit path to Android build-tools directory (aapt2, zipalign, lib/d8.jar, lib/apksigner.jar).",
    )
    parser.add_argument(
        "--jdk",
        type=Path,
        default=Path(default_jdk) if default_jdk else None,
        help="JDK home or bin directory (defaults to JAVA_HOME or PATH).",
    )
    parser.add_argument(
        "--project-dir",
        type=Path,
        default=script_dir,
        help="Project root directory (default: directory of build.py).",
    )
    parser.add_argument(
        "--src-dir",
        type=Path,
        default=None,
        help="Java source root (default: <project-dir>/src).",
    )
    parser.add_argument(
        "--extra-src",
        type=Path,
        action="append",
        default=[],
        help="Additional Java source directory (repeatable, useful for isolated stub builds).",
    )
    parser.add_argument(
        "--assets-dir",
        type=Path,
        default=None,
        help="Assets directory (default: <project-dir>/assets).",
    )
    parser.add_argument(
        "--libs-dir",
        type=Path,
        default=None,
        help="Local jars directory (default: <project-dir>/libs).",
    )
    parser.add_argument(
        "--res-dir",
        type=Path,
        default=None,
        help="Android resources directory (default: <project-dir>/res).",
    )
    parser.add_argument(
        "--manifest",
        type=Path,
        default=None,
        help="AndroidManifest.xml path (default: <project-dir>/AndroidManifest.xml).",
    )
    parser.add_argument(
        "--build-dir",
        type=Path,
        default=None,
        help="Intermediate build output directory (default: <project-dir>/build).",
    )
    parser.add_argument(
        "--out",
        type=Path,
        default=None,
        help="Final signed APK path (default: <build-dir>/miuin-android-<version>.apk).",
    )
    parser.add_argument(
        "--portrait",
        type=Path,
        default=None,
        help="Optional local HTML file to replace assets/portrait.html at build time only.",
    )
    parser.add_argument(
        "--keystore",
        type=Path,
        default=Path(default_ks) if default_ks else None,
        help="PKCS12/JKS keystore path (default: <build-dir>/local-debug.p12 or env MIUIN_KEYSTORE).",
    )
    parser.add_argument(
        "--store-pass-file",
        type=Path,
        default=Path(default_pass) if default_pass else None,
        help="File containing keystore password (never printed; default: <keystore>.pass).",
    )
    parser.add_argument(
        "--key-pass-file",
        type=Path,
        default=None,
        help="File containing key password (defaults to --store-pass-file).",
    )
    parser.add_argument(
        "--key-alias",
        default=default_alias,
        help="Keystore alias (default: miuin-preview or env MIUIN_KEY_ALIAS).",
    )
    parser.add_argument(
        "--create-keystore",
        action="store_true",
        help="Create a local RSA-2048 PKCS12 test keystore if --keystore does not exist.",
    )
    parser.add_argument(
        "--version-code",
        type=int,
        default=DEFAULT_VERSION_CODE,
        help=f"APK versionCode (default: {DEFAULT_VERSION_CODE}).",
    )
    parser.add_argument(
        "--version-name",
        default=DEFAULT_VERSION_NAME,
        help=f"APK versionName (default: {DEFAULT_VERSION_NAME}).",
    )
    parser.add_argument(
        "--min-sdk",
        type=int,
        default=DEFAULT_MIN_SDK,
        help=f"Minimum Android SDK API level (default: {DEFAULT_MIN_SDK}).",
    )
    parser.add_argument(
        "--no-verify",
        action="store_true",
        help="Skip post-build apksigner/zipalign/aapt2 verification.",
    )
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)

    project_dir = args.project_dir.resolve()
    src_dir = (args.src_dir or (project_dir / "src")).resolve()
    assets_dir = (args.assets_dir or (project_dir / "assets")).resolve()
    libs_dir = (args.libs_dir or (project_dir / "libs")).resolve()
    res_dir = (args.res_dir or (project_dir / "res")).resolve()
    manifest_path = (args.manifest or (project_dir / "AndroidManifest.xml")).resolve()
    build_dir = (args.build_dir or (project_dir / "build")).resolve()
    portrait_override = args.portrait.resolve() if args.portrait else None

    if not manifest_path.is_file():
        raise SystemExit(f"AndroidManifest.xml not found: {manifest_path}")
    if not res_dir.is_dir():
        raise SystemExit(f"res/ directory not found: {res_dir}")

    android_jar = resolve_android_jar(args.sdk, args.android_jar)
    build_tools = resolve_build_tools(args.sdk, args.build_tools)
    java = resolve_jdk_tool(args.jdk, "java")
    javac = resolve_jdk_tool(args.jdk, "javac")
    keytool = resolve_jdk_tool(args.jdk, "keytool")

    build_dir.mkdir(parents=True, exist_ok=True)
    classes_dir = build_dir / "classes"
    dex_dir = build_dir / "dex"
    staged_assets_dir = build_dir / "staged-assets"
    for d in (classes_dir, dex_dir):
        if d.exists():
            shutil.rmtree(d)
        d.mkdir(parents=True, exist_ok=True)

    # 1. Stage assets (with optional private --portrait override)
    stage_assets(assets_dir, staged_assets_dir, portrait_override)
    staged_portrait = staged_assets_dir / "portrait.html"
    expected_portrait_bytes = staged_portrait.read_bytes() if staged_portrait.is_file() else None

    # 2. Compile Java 8 sources
    src_dirs = [src_dir] + [p.resolve() for p in args.extra_src]
    java_sources = collect_java_sources(src_dirs)
    lib_jars = collect_lib_jars(libs_dir)
    classpath_entries = [str(android_jar)] + [str(j) for j in lib_jars]
    classpath = os.pathsep.join(classpath_entries)

    print(f"Compiling {len(java_sources)} Java source(s) with {len(lib_jars)} local jar(s)...")
    run_cmd(
        [
            javac,
            "-encoding",
            "UTF-8",
            "--release",
            "8",
            "-classpath",
            classpath,
            "-d",
            classes_dir,
            *java_sources,
        ],
        cwd=project_dir,
        capture=True,
        label="javac",
    )

    classes_jar = build_dir / "classes.jar"
    with zipfile.ZipFile(classes_jar, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for cls in sorted(classes_dir.rglob("*.class")):
            zf.write(cls, cls.relative_to(classes_dir).as_posix())

    # 3. Convert bytecode to DEX via d8
    print("Running d8...")
    d8_jar = build_tools / "lib" / "d8.jar"
    run_cmd(
        [
            java,
            "-cp",
            d8_jar,
            "com.android.tools.r8.D8",
            "--lib",
            android_jar,
            "--min-api",
            str(args.min_sdk),
            "--output",
            dex_dir,
            classes_jar,
            *lib_jars,
        ],
        cwd=project_dir,
        capture=True,
        label="d8",
    )

    # 4. Compile & link Android resources + staged assets
    print("Compiling and linking resources with aapt2...")
    aapt2 = build_tools / exe_name("aapt2")
    resources_zip = build_dir / "resources.zip"
    if resources_zip.exists():
        resources_zip.unlink()
    run_cmd(
        [aapt2, "compile", "--dir", res_dir, "-o", resources_zip],
        cwd=project_dir,
        capture=True,
        label="aapt2-compile",
    )

    unsigned_apk = build_dir / "unsigned.apk"
    if unsigned_apk.exists():
        unsigned_apk.unlink()
    run_cmd(
        [
            aapt2,
            "link",
            "-o",
            unsigned_apk,
            "-I",
            android_jar,
            "--manifest",
            manifest_path,
            "-A",
            staged_assets_dir,
            "--min-sdk-version",
            str(args.min_sdk),
            "--target-sdk-version",
            str(DEFAULT_TARGET_SDK),
            "--version-code",
            str(args.version_code),
            "--version-name",
            args.version_name,
            resources_zip,
        ],
        cwd=project_dir,
        capture=True,
        label="aapt2-link",
    )

    # 5. Add classes*.dex and safe Java resources from libs/*.jar
    merged_res = package_dex_and_resources(unsigned_apk, dex_dir, lib_jars)
    if merged_res:
        print(f"Merged {len(merged_res)} jar resource(s) into APK.")

    # 6. Align APK
    aligned_apk = build_dir / "aligned.apk"
    zipalign = build_tools / exe_name("zipalign")
    run_cmd(
        [zipalign, "-f", "4", unsigned_apk, aligned_apk],
        cwd=project_dir,
        capture=True,
        label="zipalign",
    )

    # 7. Sign APK (v2 + v3 enabled)
    using_default_ks = args.keystore is None
    keystore_path = (
        (build_dir / "local-debug.p12") if using_default_ks else args.keystore.resolve()
    )
    store_pass_file = (
        args.store_pass_file.resolve()
        if args.store_pass_file is not None
        else keystore_path.with_suffix(".pass")
    )
    key_pass_file = (
        args.key_pass_file.resolve()
        if args.key_pass_file is not None
        else None
    )

    ensure_keystore(
        keytool=keytool,
        keystore_path=keystore_path,
        store_pass_file=store_pass_file,
        alias=args.key_alias,
        allow_create=(using_default_ks or args.create_keystore),
        cwd=project_dir,
    )

    default_out_name = (
        f"miuin-android-{args.version_name}-private.apk"
        if portrait_override is not None
        else f"miuin-android-{args.version_name}.apk"
    )
    out_apk = (args.out.resolve() if args.out is not None else (build_dir / default_out_name))
    out_apk.parent.mkdir(parents=True, exist_ok=True)

    apksigner_jar = build_tools / "lib" / "apksigner.jar"
    print("Signing APK (APK Signature Scheme v2 + v3)...")
    sign_cmd: list[str | Path] = [
        java,
        "-jar",
        apksigner_jar,
        "sign",
        "--ks",
        keystore_path,
        "--ks-key-alias",
        args.key_alias,
        "--ks-pass",
        f"file:{store_pass_file}",
    ]
    if key_pass_file is not None and key_pass_file != store_pass_file:
        sign_cmd.extend(["--key-pass", f"file:{key_pass_file}"])
    sign_cmd.extend(
        [
            "--min-sdk-version",
            str(args.min_sdk),
            "--v1-signing-enabled",
            "true",
            "--v2-signing-enabled",
            "true",
            "--v3-signing-enabled",
            "true",
            "--v4-signing-enabled",
            "false",
            "--out",
            out_apk,
            aligned_apk,
        ]
    )
    run_cmd(
        sign_cmd,
        cwd=project_dir,
        capture=True,
        label="apksigner-sign",
    )

    # 8. Verify APK
    if not args.no_verify:
        verify_apk(
            apk_path=out_apk,
            java=java,
            build_tools=build_tools,
            min_sdk=args.min_sdk,
            expected_portrait_bytes=expected_portrait_bytes,
            cwd=project_dir,
        )

    print(f"Built APK: {out_apk}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
