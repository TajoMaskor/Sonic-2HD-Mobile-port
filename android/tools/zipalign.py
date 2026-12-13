#!/usr/bin/env python3
"""Minimal zipalign replacement (the `zipalign` binary is not packaged for
Termux/aarch64): rewrite a zip aligning every entry's data offset to the
given boundary (default 4), as required for APK entries."""
import os
import struct
import sys
import zipfile
import zlib


def align_up(value: int, align: int) -> int:
    return (value + align - 1) // align * align


def main() -> None:
    if len(sys.argv) < 3:
        raise SystemExit("usage: zipalign.py <align> <in.apk> <out.apk>")
    align = int(sys.argv[1])
    src, dst = sys.argv[2], sys.argv[3]
    entries = []  # (name, data, compress_type, date_time, external_attr, internal_attr, create_system)
    with zipfile.ZipFile(src, "r") as zin:
        for info in zin.infolist():
            entries.append((info.filename, zin.read(info.filename), info.compress_type,
                            info.date_time, info.external_attr, info.internal_attr, info.create_system))

    out = bytearray()
    centrals = []
    for name, data, ctype, dt, ext_attr, int_attr, create_system in entries:
        name_b = name.encode("utf-8")
        dos_time = (dt[3] << 11) | (dt[4] << 5) | (dt[5] // 2)
        dos_date = ((dt[0] - 1980) << 9) | (dt[1] << 5) | dt[2]
        crc = zlib.crc32(data) & 0xFFFFFFFF
        if ctype == zipfile.ZIP_DEFLATED:
            comp = zlib.compress(data, 9)[2:-4]  # raw deflate
        elif ctype == zipfile.ZIP_STORED:
            comp = data
        else:
            raise SystemExit(f"unsupported compress_type {ctype} for {name}")

        offset = len(out)
        # Local header is 30 bytes + name + extra; pad extra so data aligns.
        base = offset + 30 + len(name_b)
        pad = (-base) % align
        if 0 < pad < 4:
            pad += 4
        extra = struct.pack("<HH", 0xFFFF, pad) + b"\x00" * pad if pad else b""
        if pad and pad < 4:
            extra = struct.pack("<HH", 0xFFFF, pad) + b"\x00" * pad
        local_offset = offset
        out += struct.pack("<IHHHHHIIIHH", 0x04034B50, 20, 0x0800, ctype, dos_time, dos_date,
                           crc, len(comp), len(data), len(name_b), len(extra))
        out += name_b + extra + comp

        centrals.append(struct.pack(
            "<IHHHHHHIIIHHHHHII",
            0x02014B50,
            (create_system << 8) | 20, 20, 0x0800, ctype, dos_time, dos_date,
            crc, len(comp), len(data), len(name_b), len(extra), 0, 0, int_attr,
            ext_attr, local_offset) + name_b + extra)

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
