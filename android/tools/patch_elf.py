#!/usr/bin/env python3
"""Patch DT_NEEDED/SONAME strings in host-built ELF shared libraries so they
reference the plain system library names used inside an Android APK
(libGLESv2.so instead of a host's versioned libGLESv2.so.2, libSDL2.so
instead of libSDL2.so.11), and neutralise DT_RUNPATH/DT_RPATH entries so no
build-host library path leaks into the APK.

Host-agnostic: works for libraries built with a local Android-target clang
or with the NDK toolchain on a standard Linux CI runner. Replacements only
ever shorten strings (zero padded), so offsets stay valid.
"""
import struct
import sys

REPLACEMENTS = [
    (b"libGLESv1_CM.so.1", b"libGLESv1_CM.so"),
    (b"libGLESv2.so.2", b"libGLESv2.so"),
    (b"libSDL2.so.11", b"libSDL2.so"),
    (b"libmonosgen-2.0.so.1", b"libmonosgen-2.0.so"),
]

DT_NULL = 0
DT_RPATH = 15
DT_RUNPATH = 29
DT_STRTAB = 5
PT_DYNAMIC = 2
PT_LOAD = 1


def neutralise_runpath(data: bytearray) -> int:
    """Zero the strings referenced by DT_RUNPATH/DT_RPATH (ELF64, LE)."""
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        return 0  # not a 64-bit little-endian ELF — nothing to do
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize = struct.unpack_from("<H", data, 54)[0]
    e_phnum = struct.unpack_from("<H", data, 56)[0]
    loads = []  # (vaddr, offset, filesz)
    dyn = None  # (offset, filesz)
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, _p_flags, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz = struct.unpack_from("<IIQQQQQ", data, off)
        if p_type == PT_LOAD:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == PT_DYNAMIC:
            dyn = (p_offset, p_filesz)
    if dyn is None:
        return 0

    def vaddr_to_offset(vaddr: int):
        for va, off, sz in loads:
            if va <= vaddr < va + sz:
                return off + (vaddr - va)
        return None

    entries = []
    strtab_vaddr = None
    dyn_off, dyn_sz = dyn
    for pos in range(dyn_off, dyn_off + dyn_sz, 16):
        d_tag, d_val = struct.unpack_from("<qQ", data, pos)
        if d_tag == DT_NULL:
            break
        entries.append((d_tag, d_val))
        if d_tag == DT_STRTAB:
            strtab_vaddr = d_val
    if strtab_vaddr is None:
        return 0
    strtab_off = vaddr_to_offset(strtab_vaddr)
    if strtab_off is None:
        return 0
    count = 0
    for d_tag, d_val in entries:
        if d_tag in (DT_RPATH, DT_RUNPATH):
            start = strtab_off + d_val
            end = start
            while end < len(data) and data[end] != 0:
                end += 1
            if end > start:
                for j in range(start, end):
                    data[j] = 0
                count += 1
    return count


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
        total += neutralise_runpath(data)
        fh.seek(0)
        fh.write(data)
    print(f"patched {total} string(s) in {path}")


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit("usage: patch_elf.py <elf> [<elf> ...]")
    for p in sys.argv[1:]:
        patch(p)
