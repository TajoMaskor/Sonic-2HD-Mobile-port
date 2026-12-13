#!/usr/bin/env python3
"""Minimal zipalign replacement (the `zipalign` binary is not present on
every host): rewrite a zip so every entry's data offset is aligned.

usage: zipalign.py [-p] <align> <in.apk> <out.apk>

With -p (like `zipalign -p`) uncompressed shared libraries
(lib/**/*.so) are page-aligned to 16 KiB instead of <align>, as required
to let Android mmap them on devices with 16 KiB memory pages.

Alignment padding is stored in the standard Android alignment extra
field (id 0xd935), which the package manager ignores but real zipalign
also emits, so the result matches `zipalign`/`apksigner` expectations.
"""
import os
import struct
import sys
import zipfile
import zlib

# Extra-field id used by Android's zipalign for alignment padding.
ALIGNMENT_EXTRA_ID = 0xD935
PAGE_ALIGN = 16384


def align_up(value: int, align: int) -> int:
    return (value + align - 1) // align * align


def entry_alignment(name: str, compress_type: int, align: int, page_align: bool) -> int:
    if page_align and compress_type == zipfile.ZIP_STORED and \
            name.startswith("lib/") and name.endswith(".so"):
        return PAGE_ALIGN
    return align


def alignment_extra(prefix_len: int, align: int) -> bytes:
    """Extra field that pads `prefix_len` (offset + 30 + name) to `align`."""
    pad = (-prefix_len) % align
    if pad == 0:
        return b""
    # 4 bytes header + 2 bytes alignment value must fit into the padding.
    while pad < 6:
        pad += align
    size = pad - 4  # extra data: alignment (2) + filler
    return (struct.pack("<HH", ALIGNMENT_EXTRA_ID, size) +
            struct.pack("<H", align) + b"\x00" * (size - 2))


def main() -> None:
    args = sys.argv[1:]
    page_align = False
    if args and args[0] == "-p":
        page_align = True
        args = args[1:]
    if len(args) != 3:
        raise SystemExit("usage: zipalign.py [-p] <align> <in.apk> <out.apk>")
    align = int(args[0])
    src, dst = args[1], args[2]

    with zipfile.ZipFile(src, "r") as zin:
        entries = [(info, zin.read(info.filename)) for info in zin.infolist()]

    out = bytearray()
    centrals = []
    for info, data in entries:
        name_b = info.filename.encode("utf-8")
        dt = info.date_time
        dos_time = (dt[3] << 11) | (dt[4] << 5) | (dt[5] // 2)
        dos_date = ((dt[0] - 1980) << 9) | (dt[1] << 5) | dt[2]
        crc = zlib.crc32(data) & 0xFFFFFFFF
        ctype = info.compress_type
        if ctype == zipfile.ZIP_DEFLATED:
            comp = zlib.compress(data, 9)[2:-4]  # raw deflate
        elif ctype == zipfile.ZIP_STORED:
            comp = data
        else:
            raise SystemExit(f"unsupported compress_type {ctype} for {info.filename}")

        offset = len(out)
        entry_align = entry_alignment(info.filename, ctype, align, page_align)
        extra = alignment_extra(offset + 30 + len(name_b), entry_align)
        local_offset = offset
        out += struct.pack("<IHHHHHIIIHH", 0x04034B50, 20, 0x0800, ctype, dos_time, dos_date,
                           crc, len(comp), len(data), len(name_b), len(extra))
        out += name_b + extra + comp

        centrals.append(struct.pack(
            "<IHHHHHHIIIHHHHHII",
            0x02014B50,
            (info.create_system << 8) | 20, 20, 0x0800, ctype, dos_time, dos_date,
            crc, len(comp), len(data), len(name_b), len(extra), 0, 0, info.internal_attr,
            info.external_attr, local_offset) + name_b + extra)

    cd_offset = len(out)
    for c in centrals:
        out += c
    cd_size = len(out) - cd_offset
    out += struct.pack("<IHHHHIIH", 0x06054B50, 0, 0, len(centrals), len(centrals),
                       cd_size, cd_offset, 0)
    with open(dst, "wb") as fh:
        fh.write(out)
    print(f"aligned {len(entries)} entries -> {dst} ({os.path.getsize(dst)} bytes)")


if __name__ == "__main__":
    main()
