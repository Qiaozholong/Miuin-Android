#!/usr/bin/env python3
"""Reproducible local APK builder for Miuin Runtime 0.9.0-runtime-preview01.

The Runtime package intentionally declares ZERO uses-permission (no INTERNET, no storage) and
bundles only the verified ARM64 PRoot binaries and rootfs archive outside assets/. It exports a
single signature-permission-guarded Binder service for the same-signature main app.
"""

from __future__ import annotations

import argparse
import hashlib
import importlib.util
import os
import re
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
DEFAULT_VERSION_CODE = 1
DEFAULT_VERSION_NAME = "0.9.0-runtime-preview01"
EXPECTED_PACKAGE = "dev.miuin.runtime"
DEFAULT_R_PACKAGE = "dev.miuin.runtime"
EXPECTED_LABEL = "Miuin Runtime"
EXPECTED_LAUNCHER_ACTIVITY = "dev.miuin.runtime.LinuxActivity"
EXPECTED_SERVICE = "dev.miuin.runtime.RuntimeService"
EXPECTED_CLIENT_PACKAGE = "dev.miuin.app"
EXPECTED_PERMISSION = "dev.miuin.runtime.permission.BIND_RUNTIME"
EXPECTED_ACTION = "dev.miuin.runtime.action.BIND_RUNTIME"
EXPECTED_CERT_SHA256 = "b2a26d00e08ba1f91624e08512b0e57996c181ce5157795bda6081352034c3de"

APK_PROOT_PREFIX = "lib/arm64-v8a"
APK_ROOTFS_ENTRY = "miuin/rootfs.gz"
APK_ROOTFS_SHA256_ENTRY = "miuin/rootfs.sha256"
GZIP_MAGIC = b"\x1f\x8b"
SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")
FORBIDDEN_APK_SUFFIXES = (".p12", ".jks", ".keystore", ".pfx", ".pass", ".pem", ".key")
FORBIDDEN_DEX_STRINGS = (
    b"Ldev/miuin/runtime/RuntimeClient;",
    b"Ldev/miuin/runtime/ModelClient;",
    b"Ldev/miuin/runtime/ModelConfigStore;",
    b"Ldev/miuin/runtime/SettingsActivity;",
    b"Ldev/miuin/runtime/SandboxService;",
    b"AndroidKeyStore",
    b"HttpsURLConnection",
    b"api.openai.com",
)
REQUIRED_DEX_STRINGS = (
    b"Ldev/miuin/runtime/RuntimeService;",
    b"Ldev/miuin/runtime/LinuxActivity;",
    b"Ldev/miuin/runtime/LinuxRunner;",
    b"Ldev/miuin/runtime/LinuxInstaller;",
    b"Ldev/miuin/runtime/SignatureTrust;",
)
_PREPARE_PROOT_MOD: Any = None


def _load_prepare_proot() -> Any:
    global _PREPARE_PROOT_MOD
    if _PREPARE_PROOT_MOD is not None:
        return _PREPARE_PROOT_MOD
    helper_path = Path(__file__).resolve().parent / "tools" / "prepare_proot.py"
    if not helper_path.is_file():
        raise SystemExit(f"Missing required helper script: {helper_path}")
    spec = importlib.util.spec_from_file_location("miuin_rt_prepare_proot", helper_path)
    if spec is None or spec.loader is None:
        raise SystemExit(f"Unable to load helper script: {helper_path}")
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)
    _PREPARE_PROOT_MOD = mod
    return mod


def exe_name(base: str) -> str:
    return f"{base}.exe" if IS_WINDOWS else base


def sha256_stream(fh: Any, *, chunk_size: int = 1024 * 1024) -> tuple[str, int, bytes]:
    digest = hashlib.sha256()
    total = 0
    head = b""
    while True:
        chunk = fh.read(chunk_size)
        if not chunk:
            break
        if len(head) < 4:
            head += chunk[: 4 - len(head)]
        total += len(chunk)
        digest.update(chunk)
    return digest.hexdigest(), total, head


def validate_rootfs_file(rootfs_path: Path) -> tuple[str, int]:
    if not rootfs_path.is_file():
        raise SystemExit(f"Rootfs archive not found: {rootfs_path}")
    with rootfs_path.open("rb") as fh:
        sha_hex, size, head = sha256_stream(fh)
    if size <= 0:
        raise SystemExit(f"Rootfs archive is empty: {rootfs_path}")
    if not head.startswith(GZIP_MAGIC):
        raise SystemExit(f"Rootfs archive does not start with gzip magic (1f 8b): {rootfs_path}")
    return sha_hex, size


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


def run_cmd(args: list[str | Path], *, cwd: Path, capture: bool = False, label: str = "") -> subprocess.CompletedProcess[str]:
    cmd = [str(a) for a in args]
    try:
        return subprocess.run(cmd, cwd=cwd, check=True, text=True, encoding="utf-8", errors="replace", capture_output=capture)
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


def package_apk_payloads(*, apk_path: Path, dex_dir: Path, proot_dir: Path, rootfs_path: Path, rootfs_sha256: str) -> None:
    proot_mod = _load_prepare_proot()
    dex_files = sorted(dex_dir.glob("classes*.dex"))
    if not dex_files:
        raise SystemExit("d8 produced no classes*.dex files.")
    with zipfile.ZipFile(apk_path, "a") as apk_zip:
        existing = set(apk_zip.namelist())
        for dex in dex_files:
            if dex.name in existing:
                raise SystemExit(f"Duplicate APK entry before dex add: {dex.name}")
            apk_zip.write(dex, dex.name, compress_type=zipfile.ZIP_STORED)
            existing.add(dex.name)
        for spec in proot_mod.PROOT_SPECS:
            so_path = proot_dir / spec.filename
            arcname = f"{APK_PROOT_PREFIX}/{spec.filename}"
            if arcname in existing:
                raise SystemExit(f"Duplicate APK entry for native lib: {arcname}")
            apk_zip.write(so_path, arcname, compress_type=zipfile.ZIP_DEFLATED)
            existing.add(arcname)
        if APK_ROOTFS_ENTRY in existing or APK_ROOTFS_SHA256_ENTRY in existing:
            raise SystemExit("Duplicate rootfs entry already present in APK.")
        apk_zip.write(rootfs_path, APK_ROOTFS_ENTRY, compress_type=zipfile.ZIP_STORED)
        existing.add(APK_ROOTFS_ENTRY)
        apk_zip.writestr(APK_ROOTFS_SHA256_ENTRY, rootfs_sha256.encode("ascii"), compress_type=zipfile.ZIP_STORED)
        existing.add(APK_ROOTFS_SHA256_ENTRY)


def ensure_keystore(keytool: Path, keystore_path: Path, store_pass_file: Path, alias: str, allow_create: bool, cwd: Path) -> None:
    if keystore_path.is_file():
        if not store_pass_file.is_file():
            raise SystemExit(f"Keystore exists but password file is missing: {store_pass_file}")
        return
    if not allow_create:
        raise SystemExit(f"Keystore not found: {keystore_path}. Pass --create-keystore for a local test keystore.")
    raise SystemExit("Runtime must be signed with the shared preview03 keystore; provide an existing --keystore.")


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
    cwd: Path,
    *,
    expected_rootfs_sha256: str | None = None,
    expected_version_code: int = DEFAULT_VERSION_CODE,
    expected_version_name: str = DEFAULT_VERSION_NAME,
) -> None:
    proot_mod = _load_prepare_proot()
    apksigner_jar = build_tools / "lib" / "apksigner.jar"
    zipalign = build_tools / exe_name("zipalign")
    aapt2 = build_tools / exe_name("aapt2")

    sig_proc = run_cmd(
        [java, "-jar", apksigner_jar, "verify", "--verbose", "--print-certs", "--min-sdk-version", str(min_sdk), apk_path],
        cwd=cwd, capture=True, label="apksigner-verify",
    )
    sig_out = sig_proc.stdout or ""
    v2_ok = "Verified using v2 scheme (APK Signature Scheme v2): true" in sig_out
    v3_ok = "Verified using v3 scheme (APK Signature Scheme v3): true" in sig_out
    if not (v2_ok and v3_ok):
        raise SystemExit(f"Runtime APK signature verification failed (v2={v2_ok}, v3={v3_ok}):\n{sig_out}")
    digest_match = re.search(r"Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})", sig_out)
    if not digest_match:
        raise SystemExit("Could not read Runtime APK signer certificate SHA-256 digest.")
    cert_sha = digest_match.group(1).lower()
    if cert_sha != EXPECTED_CERT_SHA256:
        raise SystemExit(f"Runtime APK signing certificate mismatch: got {cert_sha}, expected pinned {EXPECTED_CERT_SHA256}")

    run_cmd([zipalign, "-c", "4", apk_path], cwd=cwd, capture=True, label="zipalign-check")

    badging_proc = run_cmd([aapt2, "dump", "badging", apk_path], cwd=cwd, capture=True, label="aapt2-badging")
    badging = badging_proc.stdout or ""
    if f"package: name='{EXPECTED_PACKAGE}'" not in badging:
        raise SystemExit(f"Unexpected package in Runtime APK badging:\n{badging}")
    if f"versionCode='{expected_version_code}'" not in badging:
        raise SystemExit(f"Unexpected versionCode in Runtime APK badging:\n{badging}")
    if f"versionName='{expected_version_name}'" not in badging:
        raise SystemExit(f"Unexpected versionName in Runtime APK badging:\n{badging}")
    if f"minSdkVersion:'{min_sdk}'" not in badging and f"sdkVersion:'{min_sdk}'" not in badging:
        raise SystemExit(f"Unexpected minSdkVersion in Runtime APK badging:\n{badging}")
    if f"targetSdkVersion:'{DEFAULT_TARGET_SDK}'" not in badging:
        raise SystemExit(f"Unexpected targetSdkVersion in Runtime APK badging:\n{badging}")
    if f"application-label:'{EXPECTED_LABEL}'" not in badging:
        raise SystemExit(f"Unexpected application-label in Runtime APK badging:\n{badging}")
    if f"launchable-activity: name='{EXPECTED_LAUNCHER_ACTIVITY}'" not in badging:
        raise SystemExit(f"Unexpected launchable-activity in Runtime APK badging:\n{badging}")
    if "native-code: 'arm64-v8a'" not in badging:
        raise SystemExit(f"Missing arm64-v8a native-code in Runtime APK badging:\n{badging}")
    if "uses-permission:" in badging or "uses-permission-sdk-23:" in badging:
        raise SystemExit(f"Runtime APK must declare zero uses-permission (found in badging):\n{badging}")

    xml_proc = run_cmd(
        [aapt2, "dump", "xmltree", apk_path, "--file", "AndroidManifest.xml"],
        cwd=cwd, capture=True, label="aapt2-xmltree",
    )
    tree = parse_aapt2_xmltree(xml_proc.stdout or "")
    all_nodes = _iter_nodes(tree)
    manifest_nodes = [n for n in tree.children if n.tag == "manifest"]
    if len(manifest_nodes) != 1:
        raise SystemExit("Runtime AndroidManifest.xml does not have a single <manifest> root.")
    manifest_node = manifest_nodes[0]
    if _parse_xml_string(manifest_node.attrs.get("package")) != EXPECTED_PACKAGE:
        raise SystemExit("Runtime AndroidManifest.xml <manifest package> mismatch.")
    perm_nodes = [n for n in all_nodes if n.tag in ("uses-permission", "uses-permission-sdk-23")]
    if perm_nodes:
        raise SystemExit(f"Runtime manifest must declare zero uses-permission (found {len(perm_nodes)}).")
    declared_perms = [n for n in all_nodes if n.tag == "permission"]
    bind_perm = [n for n in declared_perms if _parse_xml_string(n.attrs.get("name")) == EXPECTED_PERMISSION]
    if len(bind_perm) != 1:
        raise SystemExit("Runtime manifest must declare the BIND_RUNTIME permission.")
    pl = (bind_perm[0].attrs.get("protectionLevel") or "").lower()
    pl_num = int(pl, 16) if pl.startswith("0x") else -1
    if pl_num != 2:
        raise SystemExit(f"BIND_RUNTIME must be protectionLevel=signature: {bind_perm[0].attrs.get('protectionLevel')}")

    queries_nodes = [n for n in manifest_node.children if n.tag == "queries"]
    if len(queries_nodes) != 1:
        raise SystemExit("Runtime manifest must declare a <queries> element.")
    query_pkgs = [_parse_xml_string(c.attrs.get("name")) for c in queries_nodes[0].children if c.tag == "package"]
    if EXPECTED_CLIENT_PACKAGE not in query_pkgs:
        raise SystemExit(f"Runtime <queries> must include {EXPECTED_CLIENT_PACKAGE}: {query_pkgs}")

    app_nodes = [n for n in manifest_node.children if n.tag == "application"]
    if len(app_nodes) != 1:
        raise SystemExit("Runtime AndroidManifest.xml does not have a single <application> element.")
    app_node = app_nodes[0]
    if _parse_xml_bool(app_node.attrs.get("extractNativeLibs")) is not True:
        raise SystemExit('Runtime must set android:extractNativeLibs="true".')
    if _parse_xml_bool(app_node.attrs.get("allowBackup")) is not False:
        raise SystemExit('Runtime must set android:allowBackup="false".')
    if _parse_xml_bool(app_node.attrs.get("usesCleartextTraffic")) is not False:
        raise SystemExit('Runtime must set android:usesCleartextTraffic="false".')

    activities = {_parse_xml_string(n.attrs.get("name")): n for n in app_node.children if n.tag == "activity"}
    if set(activities.keys()) != {EXPECTED_LAUNCHER_ACTIVITY}:
        raise SystemExit(f"Runtime must expose only LinuxActivity: {sorted(str(x) for x in activities)}")
    launcher_node = activities[EXPECTED_LAUNCHER_ACTIVITY]
    if _parse_xml_bool(launcher_node.attrs.get("exported")) is not True:
        raise SystemExit("Runtime LinuxActivity must be exported=true (explicit launcher/init entry).")
    has_main_launcher = False
    for flt in [c for c in launcher_node.children if c.tag == "intent-filter"]:
        actions = {_parse_xml_string(c.attrs.get("name")) for c in flt.children if c.tag == "action"}
        cats = {_parse_xml_string(c.attrs.get("name")) for c in flt.children if c.tag == "category"}
        if "android.intent.action.MAIN" in actions and "android.intent.category.LAUNCHER" in cats:
            has_main_launcher = True
    if not has_main_launcher:
        raise SystemExit("Runtime LinuxActivity is missing MAIN/LAUNCHER intent-filter.")

    services = {_parse_xml_string(n.attrs.get("name")): n for n in app_node.children if n.tag == "service"}
    if set(services.keys()) != {EXPECTED_SERVICE}:
        raise SystemExit(f"Runtime must expose only RuntimeService: {sorted(str(x) for x in services)}")
    svc_node = services[EXPECTED_SERVICE]
    if _parse_xml_bool(svc_node.attrs.get("exported")) is not True:
        raise SystemExit("RuntimeService must be exported=true for explicit same-signature binding.")
    if _parse_xml_string(svc_node.attrs.get("permission")) != EXPECTED_PERMISSION:
        raise SystemExit(f"RuntimeService must require {EXPECTED_PERMISSION}: {svc_node.attrs.get('permission')}")
    service_actions = set()
    for flt in [c for c in svc_node.children if c.tag == "intent-filter"]:
        for act in [c for c in flt.children if c.tag == "action"]:
            service_actions.add(_parse_xml_string(act.attrs.get("name")))
    if EXPECTED_ACTION not in service_actions:
        raise SystemExit(f"RuntimeService must declare action {EXPECTED_ACTION}: {service_actions}")

    with zipfile.ZipFile(apk_path, "r") as zf:
        infos = {info.filename: info for info in zf.infolist()}
        names = set(infos.keys())
        required = {
            "AndroidManifest.xml",
            "resources.arsc",
            "classes.dex",
            f"{APK_PROOT_PREFIX}/libproot_exec.so",
            f"{APK_PROOT_PREFIX}/libproot_loader.so",
            APK_ROOTFS_ENTRY,
            APK_ROOTFS_SHA256_ENTRY,
        }
        missing = sorted(required - names)
        if missing:
            raise SystemExit(f"Runtime APK is missing required entries: {', '.join(missing)}")
        leaked = [n for n in names if n.lower().endswith(FORBIDDEN_APK_SUFFIXES)]
        if leaked:
            raise SystemExit(f"Forbidden key/secret files found inside Runtime APK: {leaked}")
        bad_assets = [
            n for n in names
            if n.startswith("assets/")
            and ("rootfs" in n.lower() or "proot" in n.lower() or n.lower().endswith((".so", ".gz")))
        ]
        if bad_assets:
            raise SystemExit(f"Runtime payload must stay outside assets/: {bad_assets}")

        for spec in proot_mod.PROOT_SPECS:
            entry = f"{APK_PROOT_PREFIX}/{spec.filename}"
            try:
                proot_mod.verify_proot_bytes(spec, zf.read(entry))
            except ValueError as exc:
                raise SystemExit(f"Runtime native binary verification failed for {entry}: {exc}") from exc

        rootfs_info = infos[APK_ROOTFS_ENTRY]
        if rootfs_info.compress_type != zipfile.ZIP_STORED:
            raise SystemExit(f"{APK_ROOTFS_ENTRY} must use ZIP_STORED (got {rootfs_info.compress_type}).")
        if rootfs_info.compress_size != rootfs_info.file_size or rootfs_info.file_size <= 0:
            raise SystemExit("Runtime rootfs stored size invalid.")
        with zf.open(APK_ROOTFS_ENTRY, "r") as rfh:
            actual_rootfs_sha, actual_rootfs_size, rootfs_head = sha256_stream(rfh)
        if not rootfs_head.startswith(GZIP_MAGIC):
            raise SystemExit(f"{APK_ROOTFS_ENTRY} inside Runtime APK is missing gzip magic.")
        if expected_rootfs_sha256 is not None and actual_rootfs_sha != expected_rootfs_sha256:
            raise SystemExit(
                f"{APK_ROOTFS_ENTRY} SHA-256 inside APK ({actual_rootfs_sha}) != source ({expected_rootfs_sha256})."
            )
        sha_text = zf.read(APK_ROOTFS_SHA256_ENTRY).decode("ascii")
        if not SHA256_HEX_RE.fullmatch(sha_text):
            raise SystemExit(f"{APK_ROOTFS_SHA256_ENTRY} must be 64-char lowercase hex.")
        if sha_text != actual_rootfs_sha:
            raise SystemExit(f"{APK_ROOTFS_SHA256_ENTRY} does not match {APK_ROOTFS_ENTRY} SHA-256.")

        dex_entries = sorted(n for n in names if re.fullmatch(r"classes\d*\.dex", n))
        dex_blob = b"".join(zf.read(n) for n in dex_entries)
        for needle in FORBIDDEN_DEX_STRINGS:
            if needle in dex_blob:
                raise SystemExit(f"Runtime DEX contains forbidden class/string: {needle!r}")
        for needle in REQUIRED_DEX_STRINGS:
            if needle not in dex_blob:
                raise SystemExit(f"Runtime DEX is missing expected class: {needle!r}")

    print(
        f"Verified Runtime APK: pkg={EXPECTED_PACKAGE}, ver={expected_version_name}({expected_version_code}), "
        f"v2=true, v3=true, cert_sha256={cert_sha[:16]}..., zipalign=ok, permissions=0, "
        f"service={EXPECTED_SERVICE}(signature-permission + action), "
        f"proot=arm64-v8a(verified), rootfs_stored={actual_rootfs_size}B "
        f"(sha256={actual_rootfs_sha[:16]}...), dex={len(dex_entries)}"
    )


def parse_args(argv: list[str]) -> argparse.Namespace:
    script_dir = Path(__file__).resolve().parent
    default_sdk = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    default_jdk = os.environ.get("JAVA_HOME")
    parser = argparse.ArgumentParser(description="Build and verify Miuin Runtime 0.9.0-runtime-preview01 APK.")
    parser.add_argument("--sdk", type=Path, default=Path(default_sdk) if default_sdk else None)
    parser.add_argument("--android-jar", type=Path, default=None)
    parser.add_argument("--build-tools", type=Path, default=None)
    parser.add_argument("--jdk", type=Path, default=Path(default_jdk) if default_jdk else None)
    parser.add_argument("--project-dir", type=Path, default=script_dir)
    parser.add_argument("--src-dir", type=Path, default=None)
    parser.add_argument("--extra-src", type=Path, action="append", default=[])
    parser.add_argument("--libs-dir", type=Path, default=None)
    parser.add_argument("--proot-dir", type=Path, default=None)
    parser.add_argument("--rootfs", type=Path, default=None)
    parser.add_argument("--res-dir", type=Path, default=None)
    parser.add_argument("--manifest", type=Path, default=None)
    parser.add_argument("--r-package", default=DEFAULT_R_PACKAGE)
    parser.add_argument("--build-dir", type=Path, default=None)
    parser.add_argument("--out", type=Path, default=None)
    parser.add_argument("--keystore", type=Path, default=None)
    parser.add_argument("--store-pass-file", type=Path, default=None)
    parser.add_argument("--key-pass-file", type=Path, default=None)
    parser.add_argument("--key-alias", default=os.environ.get("MIUIN_KEY_ALIAS", "miuin-preview03"))
    parser.add_argument("--version-code", type=int, default=DEFAULT_VERSION_CODE)
    parser.add_argument("--version-name", default=DEFAULT_VERSION_NAME)
    parser.add_argument("--min-sdk", type=int, default=DEFAULT_MIN_SDK)
    parser.add_argument("--no-verify", action="store_true")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    project_dir = args.project_dir.resolve()
    src_dir = (args.src_dir or (project_dir / "src")).resolve()
    libs_dir = (args.libs_dir or (project_dir / "libs")).resolve()
    proot_dir = (args.proot_dir or (libs_dir / "arm64-v8a")).resolve()
    rootfs_path = (args.rootfs or (libs_dir / "rootfs.gz")).resolve()
    res_dir = (args.res_dir or (project_dir / "res")).resolve()
    manifest_path = (args.manifest or (project_dir / "AndroidManifest.xml")).resolve()
    build_dir = (args.build_dir or (project_dir / "build")).resolve()

    if not manifest_path.is_file():
        raise SystemExit(f"AndroidManifest.xml not found: {manifest_path}")
    if not res_dir.is_dir():
        raise SystemExit(f"res/ directory not found: {res_dir}")

    proot_mod = _load_prepare_proot()
    try:
        proot_mod.verify_proot_dir(proot_dir)
    except (FileNotFoundError, ValueError) as exc:
        raise SystemExit(f"PRoot ARM64 binary check failed ({proot_dir}): {exc}") from exc
    rootfs_sha256, rootfs_size = validate_rootfs_file(rootfs_path)
    print(f"Verified inputs: PRoot arm64-v8a OK; rootfs={rootfs_size} bytes, sha256={rootfs_sha256}")

    android_jar = resolve_android_jar(args.sdk, args.android_jar)
    build_tools = resolve_build_tools(args.sdk, args.build_tools)
    java = resolve_jdk_tool(args.jdk, "java")
    javac = resolve_jdk_tool(args.jdk, "javac")

    build_dir.mkdir(parents=True, exist_ok=True)
    gen_dir = build_dir / "gen"
    classes_dir = build_dir / "classes"
    dex_dir = build_dir / "dex"
    for d in (gen_dir, classes_dir, dex_dir):
        if d.exists():
            shutil.rmtree(d)
        d.mkdir(parents=True, exist_ok=True)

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
        "--manifest", manifest_path,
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
    classpath = str(android_jar)
    print(f"Compiling {len(java_sources)} Java source(s) (no local jars)...")
    run_cmd(
        [javac, "-encoding", "UTF-8", "--release", "8", "-classpath", classpath, "-d", classes_dir, *java_sources],
        cwd=project_dir, capture=True, label="javac",
    )

    classes_jar = build_dir / "classes.jar"
    with zipfile.ZipFile(classes_jar, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for cls in sorted(classes_dir.rglob("*.class")):
            zf.write(cls, cls.relative_to(classes_dir).as_posix())

    print("Running d8...")
    d8_jar = build_tools / "lib" / "d8.jar"
    run_cmd(
        [java, "-cp", d8_jar, "com.android.tools.r8.D8", "--lib", android_jar,
         "--min-api", str(args.min_sdk), "--output", dex_dir, classes_jar],
        cwd=project_dir, capture=True, label="d8",
    )

    package_apk_payloads(
        apk_path=unsigned_apk, dex_dir=dex_dir, proot_dir=proot_dir,
        rootfs_path=rootfs_path, rootfs_sha256=rootfs_sha256,
    )

    aligned_apk = build_dir / "aligned.apk"
    zipalign = build_tools / exe_name("zipalign")
    run_cmd([zipalign, "-f", "4", unsigned_apk, aligned_apk], cwd=project_dir, capture=True, label="zipalign")

    if args.keystore is None or args.store_pass_file is None:
        raise SystemExit("--keystore and --store-pass-file are required (shared preview03 test keystore).")
    keystore_path = args.keystore.resolve()
    store_pass_file = args.store_pass_file.resolve()
    key_pass_file = args.key_pass_file.resolve() if args.key_pass_file else None
    ensure_keystore(
        keytool=resolve_jdk_tool(args.jdk, "keytool"), keystore_path=keystore_path,
        store_pass_file=store_pass_file, alias=args.key_alias, allow_create=False, cwd=project_dir,
    )

    out_apk = args.out.resolve() if args.out is not None else (build_dir / f"miuin-runtime-{args.version_name}.apk")
    out_apk.parent.mkdir(parents=True, exist_ok=True)
    apksigner_jar = build_tools / "lib" / "apksigner.jar"
    print("Signing Runtime APK (APK Signature Scheme v2 + v3)...")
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
            cwd=project_dir, expected_rootfs_sha256=rootfs_sha256,
            expected_version_code=args.version_code, expected_version_name=args.version_name,
        )
    print(f"Built Runtime APK: {out_apk}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
