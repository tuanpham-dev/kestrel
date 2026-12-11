#!/usr/bin/env python3
"""Writes a Mesa tree's FLATPAK-NEEDS file (the runtime fit check's input).
Usage: flatpak-needs.py <tree-root> <out-file>
For the ELF files of <tree-root> only, sorted and unique lines:
  lib SONAME            each NEEDED not provided by a file of the same tree
  sym NAME              each undefined non-weak dynamic symbol not defined in-tree
  ver SONAME VERSION    each version requirement against an external library
Uses aarch64-linux-gnu-readelf from PATH (the build computer's cross binutils).
tools/build-guest-mesa.sh runs this for both trees before computing MANIFEST.
"""
import os
import re
import subprocess
import sys

READELF = "aarch64-linux-gnu-readelf"


def run(args):
    r = subprocess.run([READELF] + args, capture_output=True, text=True)
    if r.returncode != 0:
        # a truncated or non-ELF file must fail the build, not under-report the needs list
        raise SystemExit(f"flatpak-needs: {READELF} {' '.join(args)} failed: {r.stderr.strip()}")
    return r.stdout


def main():
    tree, out_path = sys.argv[1], sys.argv[2]
    exclude = sys.argv[3] if len(sys.argv) > 3 else None  # subdir of tree to skip (the other tree)
    elfs = []
    seen = set()
    for root, dirs, files in os.walk(tree):
        if exclude:
            dirs[:] = [d for d in dirs if os.path.relpath(os.path.join(root, d), tree) != exclude]
        for fn in files:
            p = os.path.join(root, fn)
            try:
                with open(p, "rb") as f:
                    if f.read(4) != b"\x7fELF":
                        continue
            except OSError as e:
                raise SystemExit(f"flatpak-needs: cannot read {p}: {e}")
            rp = os.path.realpath(p)
            if rp not in seen:
                seen.add(rp)
                elfs.append(p)

    provided = set()
    info = {}
    for p in elfs:
        soname = None
        needed = []
        for line in run(["-d", "-W", p]).splitlines():
            m = re.search(r"\[([^\]]+)\]\s*$", line)
            if not m:
                continue
            if "(SONAME)" in line:
                soname = m.group(1)
            elif "(NEEDED)" in line:
                needed.append(m.group(1))
        if soname:
            provided.add(soname)
        info[p] = {"needed": needed}

    defined = set()
    for p in elfs:
        undef = []
        for line in run(["--dyn-syms", "-W", p]).splitlines():
            # Num: Value Size Type... Bind Vis Ndx Name — anchor from the right: the Type
            # column can be three tokens ("<OS specific>: 10" for IFUNC in glibc 2.38), and
            # a versioned symbol carries a trailing "(N)" version-index token
            t = line.split()
            if t and re.fullmatch(r"\(\d+\)", t[-1]):
                t = t[:-1]
            if len(t) < 7 or not t[0].endswith(":"):
                continue
            name = t[-1].split("@")[0]
            if t[-2] != "UND":
                if name:
                    defined.add(name)
            elif name and t[-4] != "WEAK":
                undef.append(name)
        info[p]["undef"] = undef

    libs, syms, vers = set(), set(), set()
    for p in elfs:
        for n in info[p]["needed"]:
            if n not in provided:
                libs.add(n)
        for s in info[p]["undef"]:
            if s not in defined:
                syms.add(s)
        cur_file = None
        in_verneed = False
        for line in run(["-V", "-W", p]).splitlines():
            if "section" in line and "entries" in line:
                in_verneed = ".gnu.version_r" in line
                cur_file = None
                continue
            if not in_verneed:
                continue
            m = re.search(r"File:\s+(\S+)", line)
            if m:
                cur_file = m.group(1)
                continue
            m = re.search(r"Name:\s+(\S+)", line)
            if m and cur_file:
                vers.add((cur_file, m.group(1)))

    lines = [f"lib {s}" for s in sorted(libs)]
    lines += [f"sym {s}" for s in sorted(syms)]
    lines += [f"ver {soname} {ver}" for soname, ver in sorted(vers) if soname not in provided]
    with open(out_path, "w") as f:
        f.write("\n".join(lines) + ("\n" if lines else ""))


if __name__ == "__main__":
    main()

