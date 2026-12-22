#!/usr/bin/env python3
"""Reproducible local APK builder for the Miuin main app 0.9.0-preview07.

The main app intentionally contains NO PRoot binaries, Ubuntu rootfs, LinuxRunner, or same-UID
shell fallback. It compiles Android resources with aapt2, Java 8 sources + Rhino jar with
javac/d8, packages only WebView assets and the Rhino sandbox runtime, aligns with zipalign,
signs with apksigner (v2/v3), and verifies the resulting APK contract.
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
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

IS_WINDOWS = os.name == "nt"
DEFAULT_MIN_SDK = 26
DEFAULT_TARGET_SDK = 35
DEFAULT_VERSION_CODE = 7
DEFAULT_VERSION_NAME = "0.9.0-preview07"
EXPECTED_PACKAGE = "dev.miuin.app"
DEFAULT_R_PACKAGE = "dev.miuin.app"
EXPECTED_LABEL = "Miuin"
EXPECTED_LAUNCHER_ACTIVITY = "dev.miuin.app.MainActivity"
EXPECTED_SETTINGS_ACTIVITY = "dev.miuin.app.SettingsActivity"
EXPECTED_SANDBOX_SERVICE = "dev.miuin.app.SandboxService"
EXPECTED_RUNTIME_PACKAGE = "dev.miuin.runtime"
EXPECTED_PERMISSIONS = {
    "android.permission.INTERNET",
    "dev.miuin.runtime.permission.BIND_RUNTIME",
}
EXPECTED_CERT_SHA256 = "b2a26d00e08ba1f91624e08512b0e57996c181ce5157795bda6081352034c3de"

FORBIDDEN_APK_SUFFIXES = (".p12", ".jks", ".keystore", ".pfx", ".pass", ".pem", ".key")
IGNORED_ASSET_NAMES = {".DS_Store", "Thumbs.db", "__pycache__"}
FORBIDDEN_DEX_STRINGS = (
    b"Ldev/miuin/app/LinuxRunner;",
    b"Ldev/miuin/app/LinuxInstaller;",
    b"Ldev/miuin/app/LinuxProcessEngine;",
    b"Ldev/miuin/app/LinuxProcessTree;",
    b"Ldev/miuin/app/LinuxActivity;",
    b"Ldev/miuin/runtime/RuntimeService;",
    b"libproot_exec.so",
    b"libproot_loader.so",
    b"miuin/rootfs.gz",
    b"dev.miuin.linuxlab",
)
REQUIRED_DEX_STRINGS = (
    b"Ldev/miuin/app/WebPolicy;",
    b"Ldev/miuin/app/WebSettingsDialog;",
    b"deepseek_web_search",
    b"deepseek_read_url",
    b"webState",
    b"toggleWeb",
    b"Ldev/miuin/app/MainActivity;",
    b"Ldev/miuin/app/SandboxService;",
    b"Ldev/miuin/app/RuntimeClient;",
    b"Ldev/miuin/app/ModelClient;",
    b"Ldev/miuin/app/SettingsActivity;",
    b"Ldev/miuin/app/ModelConfigStore;",
    b"Ldev/miuin/app/HistoryStore;",
    b"Ldev/miuin/app/HistoryCodec;",
    b"Ldev/miuin/app/ModelPresets;",
)
REQUIRED_ENTRIES = {
    "assets/core/context.js",
    "assets/style-preview06.css",
    "assets/ui-preferences-controller.js",
    "assets/ui-preview06-adapters.js",
    "assets/view-assistant.js",
    "assets/core/budget.js",
    "assets/core/calc.js",
    "assets/core/loop.js",
    "assets/core/protocol.js",
    "assets/core/registry.js",
    "assets/core/schemas.js",
    "assets/core/session.js",
    "assets/core/store.js",
    "assets/core/usage.js",
    "assets/style-preview05.css",
    "assets/tools-api.js",
    "assets/ui-chat-controller.js",
    "assets/ui-diff.js",
    "assets/ui-format.js",
    "assets/ui-observe.js",
    "assets/ui-session-model.js",
    "assets/ui-tool-policy.js",
    "assets/ui-tools-controller.js",
    "assets/ui-workspace-controller.js",
    "assets/view-tasks.js",
    "assets/view-tools.js",
    "assets/view-workspace.js",
    "AndroidManifest.xml",
    "resources.arsc",
    "classes.dex",
    "assets/index.html",
    "assets/portrait.html",
    "assets/ui.js",
    "assets/view-chat.js",
    "assets/view-history.js",
    "assets/bridge.js",
    "assets/preferences.js",
    "assets/agent.js",
    "assets/history.js",
    "assets/render.js",
    "assets/render.css",
    "assets/style.css",
    "assets/core/index.js",
}


def exe_name(base: str) -> str:
    return f"{base}.exe" if IS_WINDOWS else base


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
    raise SystemExit(f"Missing JDK tool '{name}'. Pass --jdk <path> or set JAVA_HOME / PATH.")


def resolve_android_jar(sdk_dir: Path | None, explicit_jar: Path | None) -> Path:
    if explicit_jar is not None:
        if not explicit_jar.is_file():
            raise SystemExit(f"Specified --android-jar not found: {explicit_jar}")
        return explicit_jar.resolve()
    if sdk_dir is None:
        raise SystemExit("Android SDK path required. Pass --sdk <dir>.")
    for candidate in (
        sdk_dir / "platforms" / f"android-{DEFAULT_TARGET_SDK}" / "android.jar",
        sdk_dir / f"android-{DEFAULT_TARGET_SDK}" / "android.jar",
    ):
        if candidate.is_file():
            return candidate.resolve()
    for match in sorted(sdk_dir.rglob("android.jar")):
        if f"android-{DEFAULT_TARGET_SDK}" in match.parts:
            return match.resolve()
    raise SystemExit(f"Could not locate android-{DEFAULT_TARGET_SDK}/android.jar under SDK directory: {sdk_dir}")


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
            raise SystemExit(f"Invalid --build-tools directory: {explicit_dir}")
        return explicit_dir.resolve()
    if sdk_dir is None:
        raise SystemExit("Android SDK path required. Pass --sdk <dir> or --build-tools <dir>.")
    candidates: list[Path] = []
    std_bt = sdk_dir / "build-tools"
    if std_bt.is_dir():
        versions = sorted([p for p in std_bt.iterdir() if p.is_dir()], key=lambda p: p.name, reverse=True)
        candidates.extend(versions)
    candidates.append(sdk_dir / "android-15")
    for candidate in candidates:
        if _is_valid_build_tools_dir(candidate):
            return candidate.resolve()
    for aapt2_path in sorted(sdk_dir.rglob(exe_name("aapt2"))):
        parent = aapt2_path.parent
        if _is_valid_build_tools_dir(parent):
            return parent.resolve()
    raise SystemExit(f"Could not locate Android build-tools under: {sdk_dir}")


def stage_assets(assets_dir: Path, staged_dir: Path, portrait_override: Path | None) -> Path:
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
            raise SystemExit("Portrait override must be an HTML file (.html/.htm).")
        shutil.copyfile(portrait_override, staged_dir / "portrait.html")
        print("Portrait asset: private build-time override applied to staged assets/portrait.html")
    else:
        print("Portrait asset: public assets/portrait.html")
    return staged_dir


def collect_java_sources(src_dirs: list[Path], optional_dirs: list[Path] | None = None) -> list[Path]:
    sources: list[Path] = []
    for src_dir in src_dirs:
        if not src_dir.is_dir():
            raise SystemExit(f"Source directory not found: {src_dir}")
        sources.extend(sorted(src_dir.rglob("*.java")))
    for opt_dir in optional_dirs or []:
        if opt_dir.is_dir():
            sources.extend(sorted(opt_dir.rglob("*.java")))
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
    if lower.startswith(("res/", "assets/", "lib/", "miuin/")):
        return False
    if re.fullmatch(r"classes\d*\.dex", lower):
        return False
    if lower.startswith("meta-inf/"):
        return False
    if lower.endswith(FORBIDDEN_APK_SUFFIXES):
        return False
    return True


def package_apk_payloads(*, apk_path: Path, dex_dir: Path, lib_jars: list[Path]) -> list[str]:
    dex_files = sorted(dex_dir.glob("classes*.dex"))
    if not dex_files:
        raise SystemExit("d8 produced no classes*.dex files.")
    merged_resources: list[str] = []
    with zipfile.ZipFile(apk_path, "a") as apk_zip:
        existing = set(apk_zip.namelist())
        for dex in dex_files:
            if dex.name in existing:
                raise SystemExit(f"Duplicate APK entry before dex add: {dex.name}")
            apk_zip.write(dex, dex.name, compress_type=zipfile.ZIP_STORED)
            existing.add(dex.name)
        for jar_path in lib_jars:
            with zipfile.ZipFile(jar_path, "r") as jar_zip:
                for info in jar_zip.infolist():
                    name = info.filename
                    if name in existing or not should_merge_jar_resource(name):
                        continue
                    apk_zip.writestr(name, jar_zip.read(name), compress_type=zipfile.ZIP_DEFLATED)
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
            raise SystemExit(f"Keystore exists but password file is missing: {store_pass_file}")
        return
    if not allow_create:
        raise SystemExit(f"Keystore not found: {keystore_path}. Pass --create-keystore to generate a local test keystore.")
    keystore_path.parent.mkdir(parents=True, exist_ok=True)
    store_pass_file.parent.mkdir(parents=True, exist_ok=True)
    token = secrets.token_urlsafe(32)
    store_pass_file.write_text(token, encoding="ascii")
    try:
        os.chmod(store_pass_file, 0o600)
    except OSError:
        pass
    run_cmd(
        [
            keytool, "-genkeypair", "-keystore", keystore_path, "-storetype", "PKCS12",
            "-storepass:file", store_pass_file, "-keypass:file", store_pass_file,
            "-alias", alias, "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650",
            "-dname", "CN=Miuin Preview03 Local Test, O=Local Development, C=CN",
        ],
        cwd=cwd,
        capture=True,
        label="keytool-genkeypair",
    )
    print(f"Created local test keystore: {keystore_path.name} (alias={alias})")


@dataclass
class XmlTreeNode:
    tag: str
    indent: int
    attrs: dict[str, str] = field(default_factory=dict)
    children: list["XmlTreeNode"] = field(default_factory=list)


def parse_aapt2_xmltree(text: str) -> XmlTreeNode:
    root = XmlTreeNode(tag="__root__", indent=-1)
    stack: list[XmlTreeNode] = [root]
    elem_re = re.compile(r"^(\s*)E:\s+([^\s(]+)")
    attr_re = re.compile(r"^(\s*)A:\s+([^\s=(]+)(?:\([^)]*\))?=(.*)$")
    for line in text.splitlines():
        m_elem = elem_re.match(line)
        if m_elem:
            indent = len(m_elem.group(1))
            tag = m_elem.group(2)
            while len(stack) > 1 and stack[-1].indent >= indent:
                stack.pop()
            node = XmlTreeNode(tag=tag, indent=indent)
            stack[-1].children.append(node)
            stack.append(node)
            continue
        m_attr = attr_re.match(line)
        if m_attr and len(stack) > 1:
            indent = len(m_attr.group(1))
            while len(stack) > 1 and stack[-1].indent >= indent:
                stack.pop()
            if len(stack) > 1:
                raw_key = m_attr.group(2)
                key = raw_key.rsplit(":", 1)[-1]
                stack[-1].attrs[key] = m_attr.group(3).strip()
    return root


def _parse_xml_string(val: str | None) -> str | None:
    if val is None:
        return None
    m = re.match(r'^"([^"]*)"', val)
    return m.group(1) if m else val


def _parse_xml_bool(val: str | None) -> bool | None:
    if val is None:
        return None
    low = val.lower()
    if re.match(r"^(?:true|0xffffffff|\(type 0x12\)0xffffffff)\b", low):
        return True
    if re.match(r"^(?:false|0x0|\(type 0x12\)0x0)\b", low):
        return False
    return None


def _iter_nodes(node: XmlTreeNode) -> list[XmlTreeNode]:
    out = [node]
    for child in node.children:
        out.extend(_iter_nodes(child))
    return out


def verify_apk(
    apk_path: Path,
    java: Path,
    build_tools: Path,
    min_sdk: int,
    expected_portrait_bytes: bytes | None,
    cwd: Path,
    *,
    expected_version_code: int = DEFAULT_VERSION_CODE,
    expected_version_name: str = DEFAULT_VERSION_NAME,
) -> None:
    apksigner_jar = build_tools / "lib" / "apksigner.jar"
    zipalign = build_tools / exe_name("zipalign")
    aapt2 = build_tools / exe_name("aapt2")

    # 1. Verify signature v2/v3 and pinned certificate.
    sig_proc = run_cmd(
        [java, "-jar", apksigner_jar, "verify", "--verbose", "--print-certs", "--min-sdk-version", str(min_sdk), apk_path],
        cwd=cwd,
        capture=True,
        label="apksigner-verify",
    )
    sig_out = sig_proc.stdout or ""
    v2_ok = "Verified using v2 scheme (APK Signature Scheme v2): true" in sig_out
    v3_ok = "Verified using v3 scheme (APK Signature Scheme v3): true" in sig_out
    if not (v2_ok and v3_ok):
        raise SystemExit(f"APK signature verification failed v2/v3 check (v2={v2_ok}, v3={v3_ok}):\n{sig_out}")
    digest_match = re.search(r"Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})", sig_out)
    if not digest_match:
        raise SystemExit("Could not read APK signer certificate SHA-256 digest.")
    cert_sha = digest_match.group(1).lower()
    if cert_sha != EXPECTED_CERT_SHA256:
        raise SystemExit(
            f"APK signing certificate mismatch: got {cert_sha}, expected pinned {EXPECTED_CERT_SHA256}"
        )

    # 2. Verify 4-byte zipalign.
    run_cmd([zipalign, "-c", "4", apk_path], cwd=cwd, capture=True, label="zipalign-check")

    # 3. Verify manifest badging.
    badging_proc = run_cmd([aapt2, "dump", "badging", apk_path], cwd=cwd, capture=True, label="aapt2-badging")
    badging = badging_proc.stdout or ""
    if f"package: name='{EXPECTED_PACKAGE}'" not in badging:
        raise SystemExit(f"Unexpected package in APK badging:\n{badging}")
    if f"versionCode='{expected_version_code}'" not in badging:
        raise SystemExit(f"Unexpected versionCode in APK badging:\n{badging}")
    if f"versionName='{expected_version_name}'" not in badging:
        raise SystemExit(f"Unexpected versionName in APK badging:\n{badging}")
    if f"minSdkVersion:'{min_sdk}'" not in badging and f"sdkVersion:'{min_sdk}'" not in badging:
        raise SystemExit(f"Unexpected minSdkVersion in APK badging:\n{badging}")
    if f"targetSdkVersion:'{DEFAULT_TARGET_SDK}'" not in badging:
        raise SystemExit(f"Unexpected targetSdkVersion in APK badging:\n{badging}")
    if f"application-label:'{EXPECTED_LABEL}'" not in badging:
        raise SystemExit(f"Unexpected application-label in APK badging:\n{badging}")
    if f"launchable-activity: name='{EXPECTED_LAUNCHER_ACTIVITY}'" not in badging:
        raise SystemExit(f"Unexpected launchable-activity in APK badging:\n{badging}")
    if "native-code:" in badging:
        raise SystemExit(f"Main app must not bundle native code (found in badging):\n{badging}")
    found_perms = set(re.findall(r"uses-permission(?:-sdk-23)?: name='([^']+)'", badging))
    if found_perms != EXPECTED_PERMISSIONS:
        raise SystemExit(
            f"Main app permission set mismatch. Found={sorted(found_perms)} expected={sorted(EXPECTED_PERMISSIONS)}"
        )

    # 4. Verify structured AndroidManifest.xml tree.
    xml_proc = run_cmd(
        [aapt2, "dump", "xmltree", apk_path, "--file", "AndroidManifest.xml"],
        cwd=cwd,
        capture=True,
        label="aapt2-xmltree",
    )
    tree = parse_aapt2_xmltree(xml_proc.stdout or "")
    all_nodes = _iter_nodes(tree)
    manifest_nodes = [n for n in tree.children if n.tag == "manifest"]
    if len(manifest_nodes) != 1:
        raise SystemExit("AndroidManifest.xml does not have a single <manifest> root.")
    manifest_node = manifest_nodes[0]
    if _parse_xml_string(manifest_node.attrs.get("package")) != EXPECTED_PACKAGE:
        raise SystemExit("AndroidManifest.xml <manifest package> mismatch.")
    perm_nodes = [n for n in all_nodes if n.tag in ("uses-permission", "uses-permission-sdk-23")]
    perm_names = {_parse_xml_string(n.attrs.get("name")) for n in perm_nodes}
    if perm_names != EXPECTED_PERMISSIONS:
        raise SystemExit(f"Manifest uses-permission set mismatch: {sorted(str(x) for x in perm_names)}")
    declared_perms = [n for n in all_nodes if n.tag == "permission"]
    bind_perm = [n for n in declared_perms if _parse_xml_string(n.attrs.get("name")) == "dev.miuin.runtime.permission.BIND_RUNTIME"]
    if len(bind_perm) != 1:
        raise SystemExit("Missing signature BIND_RUNTIME permission declaration in main manifest.")
    pl = (bind_perm[0].attrs.get("protectionLevel") or "").lower()
    pl_num = int(pl, 16) if pl.startswith("0x") else -1
    if pl_num != 2:
        raise SystemExit(f"BIND_RUNTIME permission must be protectionLevel=signature: {bind_perm[0].attrs.get('protectionLevel')}")

    queries_nodes = [n for n in manifest_node.children if n.tag == "queries"]
    if len(queries_nodes) != 1:
        raise SystemExit("Manifest must declare a <queries> element.")
    query_pkgs = [
        _parse_xml_string(c.attrs.get("name"))
        for c in queries_nodes[0].children
        if c.tag == "package"
    ]
    if EXPECTED_RUNTIME_PACKAGE not in query_pkgs:
        raise SystemExit(f"Manifest <queries> must include {EXPECTED_RUNTIME_PACKAGE}: {query_pkgs}")

    app_nodes = [n for n in manifest_node.children if n.tag == "application"]
    if len(app_nodes) != 1:
        raise SystemExit("AndroidManifest.xml does not have a single <application> element.")
    app_node = app_nodes[0]
    if _parse_xml_bool(app_node.attrs.get("allowBackup")) is not False:
        raise SystemExit('Main app must set android:allowBackup="false".')
    if _parse_xml_bool(app_node.attrs.get("usesCleartextTraffic")) is not False:
        raise SystemExit('Main app must set android:usesCleartextTraffic="false".')
    if _parse_xml_bool(app_node.attrs.get("extractNativeLibs")) is True:
        raise SystemExit("Main app must not extract native libs (no native payload allowed).")

    activities = {_parse_xml_string(n.attrs.get("name")): n for n in app_node.children if n.tag == "activity"}
    if EXPECTED_LAUNCHER_ACTIVITY not in activities:
        raise SystemExit(f"Missing launcher activity {EXPECTED_LAUNCHER_ACTIVITY}.")
    if EXPECTED_SETTINGS_ACTIVITY not in activities:
        raise SystemExit(f"Missing settings activity {EXPECTED_SETTINGS_ACTIVITY}.")
    launcher_node = activities[EXPECTED_LAUNCHER_ACTIVITY]
    if _parse_xml_bool(launcher_node.attrs.get("exported")) is not True:
        raise SystemExit("Launcher activity must be exported=true.")
    has_main_launcher = False
    for flt in [c for c in launcher_node.children if c.tag == "intent-filter"]:
        actions = {_parse_xml_string(c.attrs.get("name")) for c in flt.children if c.tag == "action"}
        cats = {_parse_xml_string(c.attrs.get("name")) for c in flt.children if c.tag == "category"}
        if "android.intent.action.MAIN" in actions and "android.intent.category.LAUNCHER" in cats:
            has_main_launcher = True
    if not has_main_launcher:
        raise SystemExit("Launcher activity is missing MAIN/LAUNCHER intent-filter.")
    settings_node = activities[EXPECTED_SETTINGS_ACTIVITY]
    if _parse_xml_bool(settings_node.attrs.get("exported")) is not False:
        raise SystemExit("SettingsActivity must be exported=false.")
    if any(c.tag == "intent-filter" for c in settings_node.children):
        raise SystemExit("SettingsActivity must not declare any <intent-filter>.")
    for act_name, act_node in activities.items():
        if act_name != EXPECTED_LAUNCHER_ACTIVITY and _parse_xml_bool(act_node.attrs.get("exported")) is True:
            raise SystemExit(f"Unexpected exported activity in manifest: {act_name}")

    services = {_parse_xml_string(n.attrs.get("name")): n for n in app_node.children if n.tag == "service"}
    if set(services.keys()) != {EXPECTED_SANDBOX_SERVICE}:
        raise SystemExit(f"Unexpected service set in main manifest: {sorted(str(x) for x in services)}")
    sandbox_node = services[EXPECTED_SANDBOX_SERVICE]
    if _parse_xml_bool(sandbox_node.attrs.get("isolatedProcess")) is not True:
        raise SystemExit("SandboxService must set isolatedProcess=true.")
    if _parse_xml_bool(sandbox_node.attrs.get("exported")) is not False:
        raise SystemExit("SandboxService must set exported=false.")

    # 5. Inspect APK archive contents and DEX strings.
    with zipfile.ZipFile(apk_path, "r") as zf:
        infos = {info.filename: info for info in zf.infolist()}
        names = set(infos.keys())
        missing = sorted(REQUIRED_ENTRIES - names)
        if missing:
            raise SystemExit(f"Main APK is missing required entries: {', '.join(missing)}")
        leaked = [n for n in names if n.lower().endswith(FORBIDDEN_APK_SUFFIXES)]
        if leaked:
            raise SystemExit(f"Forbidden key/secret files found inside main APK: {leaked}")
        forbidden_entries = []
        for n in names:
            low = n.lower()
            if low.startswith("lib/") or low.endswith(".so") or low.startswith("miuin/") or "rootfs" in low or "proot" in low:
                forbidden_entries.append(n)
        if forbidden_entries:
            raise SystemExit(f"Main app must not contain PRoot/rootfs/native entries: {forbidden_entries}")
        asset_entries = sorted(n for n in names if n.startswith("assets/"))
        bad_assets = [
            n for n in asset_entries
            if "rootfs" in n.lower() or "proot" in n.lower() or n.lower().endswith((".so", ".gz"))
        ]
        if bad_assets:
            raise SystemExit(f"Unexpected payload in main assets: {bad_assets}")

        portrait_bytes = zf.read("assets/portrait.html")
        if expected_portrait_bytes is not None and portrait_bytes != expected_portrait_bytes:
            raise SystemExit("APK assets/portrait.html bytes do not match staged portrait source.")

        dex_entries = sorted(n for n in names if re.fullmatch(r"classes\d*\.dex", n))
        dex_blob = b"".join(zf.read(n) for n in dex_entries)
        for needle in FORBIDDEN_DEX_STRINGS:
            if needle in dex_blob:
                raise SystemExit(f"Main DEX contains forbidden class/string: {needle!r}")
        for needle in REQUIRED_DEX_STRINGS:
            if needle not in dex_blob:
                raise SystemExit(f"Main DEX is missing expected class: {needle!r}")

    print(
        f"Verified main APK: pkg={EXPECTED_PACKAGE}, ver={expected_version_name}({expected_version_code}), "
        f"v2=true, v3=true, cert_sha256={cert_sha[:16]}..., zipalign=ok, "
        f"permissions={sorted(found_perms)}, no-native/no-proot/no-rootfs=ok, "
        f"dex={len(dex_entries)}, assets={len(asset_entries)}, "
        f"portrait_sha256_prefix={hashlib.sha256(portrait_bytes).hexdigest()[:16]}"
    )


def parse_args(argv: list[str]) -> argparse.Namespace:
    script_dir = Path(__file__).resolve().parent
    default_sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    default_jdk = os.environ.get("JAVA_HOME")
    parser = argparse.ArgumentParser(description="Build and verify Miuin 0.9.0-preview07 main app APK.")
    parser.add_argument("--sdk", type=Path, default=Path(default_sdk) if default_sdk else None)
    parser.add_argument("--android-jar", type=Path, default=None)
    parser.add_argument("--build-tools", type=Path, default=None)
    parser.add_argument("--jdk", type=Path, default=Path(default_jdk) if default_jdk else None)
    parser.add_argument("--project-dir", type=Path, default=script_dir)
    parser.add_argument("--src-dir", type=Path, default=None)
    parser.add_argument("--extra-src", type=Path, action="append", default=[])
    parser.add_argument("--assets-dir", type=Path, default=None)
    parser.add_argument("--libs-dir", type=Path, default=None)
    parser.add_argument("--res-dir", type=Path, default=None)
    parser.add_argument("--manifest", type=Path, default=None)
    parser.add_argument("--r-package", default=DEFAULT_R_PACKAGE)
    parser.add_argument("--build-dir", type=Path, default=None)
    parser.add_argument("--out", type=Path, default=None)
    parser.add_argument("--portrait", type=Path, default=None)
    parser.add_argument("--keystore", type=Path, default=None)
    parser.add_argument("--store-pass-file", type=Path, default=None)
    parser.add_argument("--key-pass-file", type=Path, default=None)
    parser.add_argument("--key-alias", default=os.environ.get("MIUIN_KEY_ALIAS", "miuin-preview03"))
    parser.add_argument("--create-keystore", action="store_true")
    parser.add_argument("--version-code", type=int, default=DEFAULT_VERSION_CODE)
    parser.add_argument("--version-name", default=DEFAULT_VERSION_NAME)
    parser.add_argument("--min-sdk", type=int, default=DEFAULT_MIN_SDK)
    parser.add_argument("--no-verify", action="store_true")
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
    gen_dir = build_dir / "gen"
    classes_dir = build_dir / "classes"
    dex_dir = build_dir / "dex"
    staged_assets_dir = build_dir / "staged-assets"
    for d in (gen_dir, classes_dir, dex_dir):
        if d.exists():
            shutil.rmtree(d)
        d.mkdir(parents=True, exist_ok=True)

    stage_assets(assets_dir, staged_assets_dir, portrait_override)
    staged_portrait = staged_assets_dir / "portrait.html"
    expected_portrait_bytes = staged_portrait.read_bytes() if staged_portrait.is_file() else None

    print("Compiling and linking resources with aapt2...")
    aapt2 = build_tools / exe_name("aapt2")
    resources_zip = build_dir / "resources.zip"
    if resources_zip.exists():
        resources_zip.unlink()
    run_cmd([aapt2, "compile", "--dir", res_dir, "-o", resources_zip], cwd=project_dir, capture=True, label="aapt2-compile")

    unsigned_apk = build_dir / "unsigned.apk"
    if unsigned_apk.exists():
        unsigned_apk.unlink()
    link_cmd: list[str | Path] = [
        aapt2, "link", "-o", unsigned_apk, "-I", android_jar,
        "--manifest", manifest_path, "-A", staged_assets_dir,
        "--min-sdk-version", str(args.min_sdk),
        "--target-sdk-version", str(DEFAULT_TARGET_SDK),
        "--version-code", str(args.version_code),
        "--version-name", args.version_name,
        "--java", gen_dir, "--custom-package", args.r_package,
    ]
    if args.r_package != EXPECTED_PACKAGE:
        link_cmd.extend(["--extra-packages", EXPECTED_PACKAGE])
    link_cmd.append(resources_zip)
    run_cmd(link_cmd, cwd=project_dir, capture=True, label="aapt2-link")

    src_dirs = [src_dir] + [p.resolve() for p in args.extra_src]
    java_sources = collect_java_sources(src_dirs, optional_dirs=[gen_dir])
    lib_jars = collect_lib_jars(libs_dir)
    classpath = os.pathsep.join([str(android_jar)] + [str(j) for j in lib_jars])
    print(f"Compiling {len(java_sources)} Java source(s) with {len(lib_jars)} local jar(s)...")
    run_cmd(
        [javac, "-encoding", "UTF-8", "--release", "8", "-classpath", classpath, "-d", classes_dir, *java_sources],
        cwd=project_dir,
        capture=True,
        label="javac",
    )

    classes_jar = build_dir / "classes.jar"
    with zipfile.ZipFile(classes_jar, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for cls in sorted(classes_dir.rglob("*.class")):
            zf.write(cls, cls.relative_to(classes_dir).as_posix())

    print("Running d8...")
    d8_jar = build_tools / "lib" / "d8.jar"
    run_cmd(
        [java, "-cp", d8_jar, "com.android.tools.r8.D8", "--lib", android_jar,
         "--min-api", str(args.min_sdk), "--output", dex_dir, classes_jar, *lib_jars],
        cwd=project_dir,
        capture=True,
        label="d8",
    )

    merged_res = package_apk_payloads(apk_path=unsigned_apk, dex_dir=dex_dir, lib_jars=lib_jars)
    if merged_res:
        print(f"Merged {len(merged_res)} jar resource(s) into APK.")

    aligned_apk = build_dir / "aligned.apk"
    zipalign = build_tools / exe_name("zipalign")
    run_cmd([zipalign, "-f", "4", unsigned_apk, aligned_apk], cwd=project_dir, capture=True, label="zipalign")

    if args.keystore is None:
        raise SystemExit("--keystore is required (use the shared preview03 local test keystore).")
    keystore_path = args.keystore.resolve()
    if args.store_pass_file is None:
        raise SystemExit("--store-pass-file is required.")
    store_pass_file = args.store_pass_file.resolve()
    key_pass_file = args.key_pass_file.resolve() if args.key_pass_file else None
    ensure_keystore(
        keytool=keytool, keystore_path=keystore_path, store_pass_file=store_pass_file,
        alias=args.key_alias, allow_create=args.create_keystore, cwd=project_dir,
    )

    out_apk = args.out.resolve() if args.out is not None else (build_dir / f"miuin-{args.version_name}.apk")
    out_apk.parent.mkdir(parents=True, exist_ok=True)
    apksigner_jar = build_tools / "lib" / "apksigner.jar"
    print("Signing main APK (APK Signature Scheme v2 + v3)...")
    sign_cmd: list[str | Path] = [
        java, "-jar", apksigner_jar, "sign",
        "--ks", keystore_path, "--ks-key-alias", args.key_alias,
        "--ks-pass", f"file:{store_pass_file}",
    ]
    if key_pass_file is not None and key_pass_file != store_pass_file:
        sign_cmd.extend(["--key-pass", f"file:{key_pass_file}"])
    sign_cmd.extend([
        "--min-sdk-version", str(args.min_sdk),
        "--v1-signing-enabled", "true", "--v2-signing-enabled", "true",
        "--v3-signing-enabled", "true", "--v4-signing-enabled", "false",
        "--out", out_apk, aligned_apk,
    ])
    run_cmd(sign_cmd, cwd=project_dir, capture=True, label="apksigner-sign")

    if not args.no_verify:
        verify_apk(
            apk_path=out_apk, java=java, build_tools=build_tools, min_sdk=args.min_sdk,
            expected_portrait_bytes=expected_portrait_bytes, cwd=project_dir,
            expected_version_code=args.version_code, expected_version_name=args.version_name,
        )
    print(f"Built main APK: {out_apk}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
