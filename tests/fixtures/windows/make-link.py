#!/usr/bin/python3
# Writes a small Windows shortcut (.lnk) for the tests of tools/test-windows-menu.sh, in the published Shell Link layout:
#   make-link.py OUT TARGET [--args A] [--workdir W] [--icon I] [--relative R] [--ansi] [--no-info] [--id-list] [--cut N]
# --ansi: the link info's 8-bit path only (Windows-1252) and 8-bit strings; otherwise the link info also has the
# UTF-16 path and the strings are UTF-16. --no-info: no link info (only --relative names the target). --id-list: an
# item id list before the link info (the reader must skip it). --cut N: keep only the first N bytes.
import struct
import sys

CLSID = bytes.fromhex("0114020000000000c000000000000046")


def main(argv):
    out, target = argv[0], argv[1]
    opts = {"--args": None, "--workdir": None, "--icon": None, "--relative": None, "--cut": None}
    flags_on = set()
    i = 2
    while i < len(argv):
        a = argv[i]
        if a in opts:
            opts[a] = argv[i + 1]
            i += 2
        else:
            flags_on.add(a)
            i += 1
    ansi = "--ansi" in flags_on
    flags = 0
    body = b""
    if "--id-list" in flags_on:
        flags |= 0x1
        items = struct.pack("<H", 6) + b"\x1f\x50\xaa\xbb" + struct.pack("<H", 0)
        body += struct.pack("<H", len(items)) + items
    if "--no-info" not in flags_on:
        flags |= 0x2
        a_path = target.encode("cp1252", "replace") + b"\0"
        if ansi:
            header = 0x1C
            vol = struct.pack("<IIII", 0x11, 3, 0x12345678, 0x10) + b"\0"
            base_off = header + len(vol)
            suffix_off = base_off + len(a_path)
            data = vol + a_path + b"\0"
            info = struct.pack("<7I", header + len(data), header, 1, header, base_off, 0, suffix_off) + data
        else:
            header = 0x24
            vol = struct.pack("<IIII", 0x11, 3, 0x12345678, 0x10) + b"\0"
            base_off = header + len(vol)
            suffix_off = base_off + len(a_path)
            w_off = suffix_off + 1
            w_path = target.encode("utf-16-le") + b"\0\0"
            w_suffix = w_off + len(w_path)
            data = vol + a_path + b"\0" + w_path + b"\0\0"
            info = struct.pack("<9I", header + len(data), header, 1, header, base_off, 0, suffix_off, w_off, w_suffix) + data
        body += info
    if not ansi:
        flags |= 0x80
    for bit, key in ((0x8, "--relative"), (0x10, "--workdir"), (0x20, "--args"), (0x40, "--icon")):
        v = opts[key]
        if v is None:
            continue
        flags |= bit
        enc = v.encode("cp1252", "replace") if ansi else v.encode("utf-16-le")
        body += struct.pack("<H", len(v)) + enc
    header = struct.pack("<I", 0x4C) + CLSID + struct.pack("<II", flags, 0x20) + b"\0" * 24 + struct.pack("<IIIH", 0, 0, 1, 0) + b"\0" * 10
    assert len(header) == 76
    data = header + body + b"\0\0\0\0"
    if opts["--cut"] is not None:
        data = data[:int(opts["--cut"])]
    with open(out, "wb") as f:
        f.write(data)


if __name__ == "__main__":
    main(sys.argv[1:])
