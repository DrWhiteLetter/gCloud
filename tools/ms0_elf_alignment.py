#!/usr/bin/env python3
"""Check PT_LOAD segment alignment in the native libraries shipped in an APK."""
import argparse
import struct
import zipfile


def load_alignments(library):
    if library[:4] != b"\x7fELF" or library[5] != 1:
        raise ValueError("Expected a little-endian ELF file")
    if library[4] == 2:
        offset, = struct.unpack_from("<Q", library, 32)
        entry_size, count = struct.unpack_from("<HH", library, 54)
        alignment_offset, alignment_type = 48, "<Q"
    elif library[4] == 1:
        offset, = struct.unpack_from("<I", library, 28)
        entry_size, count = struct.unpack_from("<HH", library, 42)
        alignment_offset, alignment_type = 28, "<I"
    else:
        raise ValueError("Unknown ELF class")
    for index in range(count):
        entry = offset + index * entry_size
        segment_type, = struct.unpack_from("<I", library, entry)
        if segment_type == 1:
            alignment, = struct.unpack_from(alignment_type, library, entry + alignment_offset)
            yield alignment


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk")
    args = parser.parse_args()
    passed = True
    with zipfile.ZipFile(args.apk) as archive:
        for path in archive.namelist():
            if path.startswith("lib/") and path.endswith(".so"):
                alignments = list(load_alignments(archive.read(path)))
                print(path, alignments)
                # The 16 KiB runtime check applies to the shipped 64-bit ABIs.
                if path.split("/")[1] in ("arm64-v8a", "x86_64"):
                    passed &= bool(alignments) and all(value >= 16384 for value in alignments)
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
