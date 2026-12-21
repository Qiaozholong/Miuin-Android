#!/usr/bin/env python3
"""Pinned upstream sources for the Miuin offline ARM64 Ubuntu 24.04.3 + Python 3.12 rootfs.

All Ubuntu 24.04 (noble) arm64/all .deb digests below were verified against the
GPG-signed `http://ports.ubuntu.com/ubuntu-ports/dists/noble/InRelease` index
using Ubuntu Archive Automatic Signing Key (2018)
`F6ECB3762474EDA9D21B7022871920D1991BC93C` (from `/usr/share/keyrings/ubuntu-archive-keyring.gpg`).
"""

from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class PinnedFile:
    name: str
    version: str
    url: str
    size: int
    sha256: str
    pool_path: str = ""


UBUNTU_BASE = PinnedFile(
    name="ubuntu-base-24.04.3-base-arm64.tar.gz",
    version="24.04.3",
    url="https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz",
    size=29_865_086,
    sha256="7b2dced6dd56ad5e4a813fa25c8de307b655fdabc6ea9213175a92c48dabb048",
)

UBUNTU_PORTS_BASE = "http://ports.ubuntu.com/ubuntu-ports"
UBUNTU_SUITE = "noble"
UBUNTU_SIGNING_KEY_FPR = "F6ECB3762474EDA9D21B7022871920D1991BC93C"
UBUNTU_PACKAGES_XZ_REL = "main/binary-arm64/Packages.xz"
UBUNTU_PACKAGES_XZ_SIZE = 1_376_632
UBUNTU_PACKAGES_XZ_SHA256 = (
    "4a1901e6124fb0a111f5dffc8f5c14474f449e2ecfa71f2eaf0b29917edb53f9"
)


def _deb(name: str, version: str, pool_path: str, size: int, sha256: str) -> PinnedFile:
    return PinnedFile(
        name=name,
        version=version,
        url=f"{UBUNTU_PORTS_BASE}/{pool_path}",
        size=size,
        sha256=sha256,
        pool_path=pool_path,
    )


# Full transitive dependency closure of `python3` (3.12.3) on top of
# Ubuntu Base 24.04.3 arm64 (which already provides libc6, zlib1g, libbz2-1.0,
# libffi8, liblzma5, libncursesw6, libtinfo6, libssl3t64, libcrypt1, libdb5.3t64).
PYTHON3_DEBS: tuple[PinnedFile, ...] = (
    _deb(
        name="libexpat1",
        version="2.6.1-2build1",
        pool_path="pool/main/e/expat/libexpat1_2.6.1-2build1_arm64.deb",
        size=76_070,
        sha256="f6cea0cbe617519480ab3501166eab7092a9a75332cb186c30eee8107da381b9",
    ),
    _deb(
        name="libpython3-stdlib",
        version="3.12.3-0ubuntu1",
        pool_path="pool/main/p/python3-defaults/libpython3-stdlib_3.12.3-0ubuntu1_arm64.deb",
        size=9_896,
        sha256="f6fb3faf5bba564776a040f2911233dc56caccb7627c81cebae3bc919f5d5d0a",
    ),
    _deb(
        name="libpython3.12-minimal",
        version="3.12.3-1",
        pool_path="pool/main/p/python3.12/libpython3.12-minimal_3.12.3-1_arm64.deb",
        size=828_606,
        sha256="905e0dfd142df77fe170c6a4b19512cc627d95ee1df98a7d919936a3aad265f6",
    ),
    _deb(
        name="libpython3.12-stdlib",
        version="3.12.3-1",
        pool_path="pool/main/p/python3.12/libpython3.12-stdlib_3.12.3-1_arm64.deb",
        size=2_036_086,
        sha256="f5669a5361bcb028bbbcf88d5811f83298278ae8247eff249164a5e0333c9a7e",
    ),
    _deb(
        name="libreadline8t64",
        version="8.2-4build1",
        pool_path="pool/main/r/readline/libreadline8t64_8.2-4build1_arm64.deb",
        size=153_046,
        sha256="7f46b2f3ca588cd2f05d2cfb6844017309760b4201105cdfda4b339f9e6c69da",
    ),
    _deb(
        name="libsqlite3-0",
        version="3.45.1-1ubuntu2",
        pool_path="pool/main/s/sqlite3/libsqlite3-0_3.45.1-1ubuntu2_arm64.deb",
        size=703_114,
        sha256="b71c08ea650c212b2c8fa5bbcef9957e5e85c8f5c484a85cfb8961a8271bf376",
    ),
    _deb(
        name="media-types",
        version="10.1.0",
        pool_path="pool/main/m/media-types/media-types_10.1.0_all.deb",
        size=27_474,
        sha256="31bfb7eec55ab6d34a50ba995150e1498d4cb897714085d8025e330d3b529747",
    ),
    _deb(
        name="netbase",
        version="6.4",
        pool_path="pool/main/n/netbase/netbase_6.4_all.deb",
        size=13_112,
        sha256="8cdbc9c3dca01e660759bf9d840f72e45ac72faf5d19ca1faecacaf6a60c1a87",
    ),
    _deb(
        name="python3",
        version="3.12.3-0ubuntu1",
        pool_path="pool/main/p/python3-defaults/python3_3.12.3-0ubuntu1_arm64.deb",
        size=24_100,
        sha256="6ee6fcd0dae8beaa3090704c21864cf44121646444d14127cf675131ced5d6cb",
    ),
    _deb(
        name="python3-minimal",
        version="3.12.3-0ubuntu1",
        pool_path="pool/main/p/python3-defaults/python3-minimal_3.12.3-0ubuntu1_arm64.deb",
        size=27_214,
        sha256="7aed0e332aeb4de38ae918a35c8853e9ac1c85e50f16790395bb50a7cee29c7b",
    ),
    _deb(
        name="python3.12",
        version="3.12.3-1",
        pool_path="pool/main/p/python3.12/python3.12_3.12.3-1_arm64.deb",
        size=650_732,
        sha256="c73fb14a5bdbdc9a026d62d4bee3aeec0f1d5df0c40abd6cc136403b1b24df9a",
    ),
    _deb(
        name="python3.12-minimal",
        version="3.12.3-1",
        pool_path="pool/main/p/python3.12/python3.12-minimal_3.12.3-1_arm64.deb",
        size=2_251_184,
        sha256="c5ce70a0cc04dbe9e7e6a1bdf21c0989f7d7c69ef2fd53ff98a6d3ac00d02d5f",
    ),
    _deb(
        name="readline-common",
        version="8.2-4build1",
        pool_path="pool/main/r/readline/readline-common_8.2-4build1_all.deb",
        size=56_484,
        sha256="879bfd7f8a9bc4c0f7cdc777cdd8bc6de5f8c4a2ac80c060322a1b22f13504bb",
    ),
    _deb(
        name="tzdata",
        version="2024a-2ubuntu1",
        pool_path="pool/main/t/tzdata/tzdata_2024a-2ubuntu1_all.deb",
        size=273_318,
        sha256="f5bca0c788a4fc465c435f7e8a54b2594e9cbf1a22abb263a59e393f1cb666e1",
    ),
)
