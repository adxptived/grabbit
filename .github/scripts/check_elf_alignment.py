#!/usr/bin/env python3
"""P-22: check 16 KB ELF alignment of 64-bit native libraries inside an APK.

Android 15+ devices with 16 KB memory pages cannot load a .so whose PT_LOAD segments
are aligned to 4 KB. youtubedl-android ships python/ffmpeg/aria2c as zip payloads named
`lib*.zip.so`, so the script also opens those nested archives and checks every .so inside.
32-bit ABIs (`armeabi-v7a`, `x86`) are skipped: 16 KB pages only exist on 64-bit devices.

`youtubedl-android` 0.18.1 still bundles five 4 KB-aligned ffmpeg/webp libraries. They are
tolerated by exact name in `--strict` mode so the gate catches any *new* unaligned library.
Delete the matching entries from KNOWN_4K_UPSTREAM once the dependency ships a 16 KB build.
"""
from __future__ import annotations

import io
import struct
import sys
import zipfile

PT_LOAD = 1
PAGE_16K = 16 * 1024
ELF_MAGIC = b"\x7fELF"
ZIP_MAGIC = b"PK\x03\x04"

# 16 KB pages are a 64-bit concern; the 32-bit split stays on 4 KB pages.
SKIP_ABI_DIRS = ("lib/armeabi-v7a/", "lib/x86/")

# Upstream payload from io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1.
KNOWN_UPSTREAM_ARCHIVE = "libffmpeg.zip.so"
KNOWN_4K_UPSTREAM = frozenset(
    {
        "libsharpyuv.so",
        "libwebpdecoder.so",
        "libwebp.so",
        "libwebpdemux.so",
        "libwebpmux.so",
    }
)


def program_headers(data: bytes):
    """[(p_type, p_align), ...] or None when the blob is not ELF."""
    if len(data) < 0x40 or data[:4] != ELF_MAGIC:
        return None
    is64 = data[4] == 2
    if is64:
        phoff = struct.unpack_from("<Q", data, 0x20)[0]
        phentsize = struct.unpack_from("<H", data, 0x36)[0]
        phnum = struct.unpack_from("<H", data, 0x38)[0]
        fmt = "<IIQQQQQQ"
    else:
        phoff = struct.unpack_from("<I", data, 0x1C)[0]
        phentsize = struct.unpack_from("<H", data, 0x2A)[0]
        phnum = struct.unpack_from("<H", data, 0x2C)[0]
        fmt = "<IIIIIIII"
    size = struct.calcsize(fmt)
    out = []
    for i in range(phnum):
        off = phoff + i * phentsize
        if off + size > len(data):
            break
        fields = struct.unpack_from(fmt, data, off)
        # p_align is the last field in both ELF32 and ELF64 program headers
        out.append((fields[0], fields[7]))
    return out


def is_known_upstream(name: str) -> bool:
    """Five webp/sharpyuv libraries inside the ffmpeg zip payload are 4 KB aligned upstream."""
    outer, sep, inner = name.partition("!/")
    if not sep or not outer.endswith("/" + KNOWN_UPSTREAM_ARCHIVE):
        return False
    return inner.rsplit("/", 1)[-1] in KNOWN_4K_UPSTREAM


class Report:
    def __init__(self) -> None:
        self.checked = 0
        self.bad: list[tuple[str, int]] = []

    def elf(self, name: str, data: bytes) -> bool:
        headers = program_headers(data)
        if headers is None:
            return False
        self.checked += 1
        loads = [align for p_type, align in headers if p_type == PT_LOAD]
        if loads and min(loads) < PAGE_16K:
            self.bad.append((name, min(loads)))
        return True

    def entry(self, name: str, data: bytes) -> None:
        if self.elf(name, data):
            return
        if data[:4] != ZIP_MAGIC:
            print(f"::warning::{name}: not ELF or ZIP, skipped")
            return
        try:
            with zipfile.ZipFile(io.BytesIO(data)) as inner:
                for item in inner.namelist():
                    if item.endswith(".so"):
                        self.elf(f"{name}!/{item}", inner.read(item))
        except (OSError, zipfile.BadZipFile) as e:
            print(f"::warning::{name}: nested archive unreadable ({e})")


def main() -> int:
    strict = "--strict" in sys.argv[1:]
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if len(args) != 1:
        print("usage: check_elf_alignment.py <apk> [--strict]", file=sys.stderr)
        return 2
    report = Report()
    try:
        with zipfile.ZipFile(args[0]) as z:
            for name in z.namelist():
                if not name.startswith("lib/") or not name.endswith(".so"):
                    continue
                if name.startswith(SKIP_ABI_DIRS):
                    continue
                report.entry(name, z.read(name))
    except (OSError, zipfile.BadZipFile) as e:
        print(f"::error::cannot read APK: {e}")
        return 1

    if report.checked == 0:
        print("::notice::no 64-bit native libraries in this split, nothing to check")
        return 0

    known = [(name, align) for name, align in report.bad if is_known_upstream(name)]
    unknown = [(name, align) for name, align in report.bad if not is_known_upstream(name)]

    for name, align in known:
        print(f"::notice::16 KB: {name} is 4 KB aligned (known youtubedl-android payload, waiting for upstream)")
    for name, align in unknown:
        print(f"::warning::16 KB: {name} (PT_LOAD align {align})")

    if unknown:
        print(
            f"::warning::{len(unknown)} of {report.checked} libraries are 4 KB aligned. "
            "Android 15+ with 16 KB pages needs a rebuild."
        )
        return 1 if strict else 0
    if known:
        print(
            f"::notice::16 KB: {len(known)} known upstream libraries are still 4 KB aligned; "
            f"no new unaligned libraries among {report.checked} checked"
        )
        return 0
    print(f"16 KB: all {report.checked} libraries are aligned")
    return 0


if __name__ == "__main__":
    sys.exit(main())
