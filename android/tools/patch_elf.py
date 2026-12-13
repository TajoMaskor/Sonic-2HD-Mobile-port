#!/usr/bin/env python3
"""Patch DT_NEEDED/SONAME strings in ELF shared libraries built on the
Termux host so they reference the plain system library names used inside an
Android APK (libGLESv2.so instead of the host's versioned libGLESv2.so.2,
libSDL2.so instead of libSDL2.so.11) and drop the host RUNPATH.

Replacements only ever shorten strings (zero padded), so offsets stay valid.
"""
import sys

REPLACEMENTS = [
    (b"libGLESv1_CM.so.1", b"libGLESv1_CM.so"),
    (b"libGLESv2.so.2", b"libGLESv2.so"),
    (b"libSDL2.so.11", b"libSDL2.so"),
    (b"libmonosgen-2.0.so.1", b"libmonosgen-2.0.so"),
]


def patch(path: str) -> None:
    with open(path, "r+b") as fh:
        data = bytearray(fh.read())
        total = 0
        for old, new in REPLACEMENTS:
            if len(new) > len(old):
                raise SystemExit(f"replacement longer than original: {old}")
            start = 0
            while True:
                idx = data.find(old, start)
                if idx < 0:
                    break
                # Only patch when the full NUL-terminated string matches.
                if idx + len(old) < len(data) and data[idx + len(old)] == 0:
                    data[idx:idx + len(old)] = new + b"\x00" * (len(old) - len(new))
                    total += 1
                start = idx + len(old)
        # Neutralise any RUNPATH/RPATH pointing into the Termux prefix:
        # zero the string contents (keeps the dynamic entry valid, empty path).
        marker = b"/data/data/com.termux/files/usr"
        idx = data.find(marker)
        while idx >= 0:
            end = idx
            while end < len(data) and data[end] != 0:
                end += 1
            for i in range(idx, end):
                data[i] = 0
            total += 1
            idx = data.find(marker, end)
        fh.seek(0)
        fh.write(data)
    print(f"patched {total} string(s) in {path}")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit("usage: patch_elf.py <elf> [<elf> ...]")
    for p in sys.argv[1:]:
        patch(p)
