#!/usr/bin/env python3
"""Writes the installer's menu of images for the images in rootfs/out.

    tools/image-index.py rootfs/out > rootfs/out/index.json            # served by tools/serve.sh
    tools/image-index.py rootfs/out --v2 > rootfs/out/index-2.json     # the images without a desktop
    tools/image-index.py rootfs/out --url 'https://github.com/OWNER/REPO/releases/download/{name}/'
    tools/image-index.py rootfs/out --play [--v2]       # the Google Play images instead (manifest "play": true)

index.json lists the newest XFCE image of each distribution (manifest "desktop": "xfce"), Debian
first: released apps read it and keep working, so it never lists an image without a desktop.
index-2.json (--v2) lists the newest image without a desktop (manifest "desktop": "none") of each
distribution; only the app build that installs desktops itself reads it. Each entry names the
image's directory under the source, or with --url an absolute address ({name} is the image's name).
Images built with rootfs/build.sh --play (manifest "play": true, no Kestrel apt source) are left out of
every list unless --play is given, which lists those images and no others.
The list is not signed: it is only a menu; every image's manifest is checked against Kestrel's key.
"""
import json, os, sys

LABELS = [("debian-13", "Debian 13"), ("ubuntu-26.04", "Ubuntu 26.04 LTS"), ("fedora-", "Fedora {}"), ("archlinuxarm", "Arch Linux ARM")]
ORDER = ["debian", "ubuntu", "fedora", "archlinux"]

# Sizes of the optional desktops, in MB, per distribution family (the distro name's
# prefix). "download" is what the package manager fetches for the desktop set on top of an XFCE
# image; "installed" is the space it takes on disk.
#  - Fedora and Arch download: measured, MiB taken as MB.
#    Fedora's Touch set (gtk4, gtk4-layer-shell, python3-gobject) is already in the image: 0.
#  - Debian and Ubuntu download: the estimates the app showed before (SettingsActivity: Touch 5,
#    KDE Plasma 900, GNOME 700); Ubuntu uses Debian's.
#  - installed: not measured (no installed size was recorded). Estimated as 3 x download, the
#    usual expansion of compressed packages (zstd, xz, deb's xz) into files; Fedora's Touch is 0.
DESKTOPS = {
    "debian":    {"plasma": (900, 2700), "gnome": (700, 2100), "touch": (5, 15)},
    "ubuntu":    {"plasma": (900, 2700), "gnome": (700, 2100), "touch": (5, 15)},
    "fedora":    {"plasma": (285, 855),  "gnome": (158, 474),  "touch": (0, 0)},
    "archlinux": {"plasma": (275, 825),  "gnome": (197, 591),  "touch": (14, 42)},
}


# index-2.json: the size of each desktop with each app set, in MB, per distribution family, as
# `kestrel-desktopd size TARGET` measured them (dry runs on the no-desktop images; 16 Nov 2026, Debian kept, and
# Ubuntu, Fedora and Arch again on 17 Nov 2026 after Minimal gained Firefox on every distribution):
# "download" is what the package manager fetches for the desktop AND its apps (the whole install,
# also the Touch shell's libraries the image lacks), "installed" the space it takes on disk. Full is the
# whole install with the Full apps, so Full minus Minimal is what "Add the Full apps" downloads.
# desktop -> (minimal download, minimal installed, full download, full installed)
#  - apt (Debian, Ubuntu): download from `apt-get --print-uris`, installed from the packages' Installed-Size.
#  - dnf (Fedora): both from dnf's own totals, which round to three digits ("1 GiB"): installed sizes of
#    1 GiB and over are good to about 5 %.
#  - pacman (Arch Linux ARM): download from `pacman -Sup`, installed from `pacman -Si`. The install is a full
#    upgrade (-Su), so what the image's packages are behind the repository by is in the numbers too.
#  - Every set includes the Touch shell's libraries the image lacks (Arch only), so the numbers are the
#    whole install.
DESKTOP_SETS = {
    "debian":    {"xfce": (191, 798, 255, 1087), "plasma": (358, 1429, 400, 1592), "gnome": (242, 994, 260, 1094)},
    "ubuntu":    {"xfce": (144, 614, 268, 1037), "plasma": (382, 1404, 437, 1624), "gnome": (237, 783, 254, 855)},
    "fedora":    {"xfce": (156, 522, 201, 662),  "plasma": (418, 1074, 470, 1074), "gnome": (282, 1041, 301, 1074)},
    "archlinux": {"xfce": (176, 838, 249, 1158), "plasma": (444, 2007, 601, 2545), "gnome": (352, 1734, 382, 1922)},
}
# the Touch shell on top of an image without a desktop: its libraries are in the Debian, Ubuntu and
# Fedora images already (download, installed in MB)
TOUCH_V2 = {"debian": (0, 0), "ubuntu": (0, 0), "fedora": (0, 0), "archlinux": (74, 381)}


def desktop_sets(distro):
    for family, sets in DESKTOP_SETS.items():
        if distro.startswith(family):
            return {k: {"minimal": {"download": a, "installed": b}, "full": {"download": c, "installed": d}}
                    for k, (a, b, c, d) in sets.items()}
    return {}


def desktops(distro):
    for family, sizes in DESKTOPS.items():
        if distro.startswith(family):
            return {k: {"download": d, "installed": i} for k, (d, i) in sizes.items()}
    return {}


def label(distro):
    for prefix, text in LABELS:
        if distro.startswith(prefix):
            return text.format(distro[len(prefix):]) if "{}" in text else text
    return distro


def main():
    out = sys.argv[1]
    v2 = "--v2" in sys.argv
    play = "--play" in sys.argv
    url = sys.argv[sys.argv.index("--url") + 1] if "--url" in sys.argv else None
    newest = {}
    for d in sorted(os.listdir(out)):
        p = os.path.join(out, d)
        if os.path.islink(p) or not os.path.isfile(os.path.join(p, "manifest.json")):
            continue
        m = json.load(open(os.path.join(p, "manifest.json")))
        if bool(m.get("play")) != play:
            continue
        # an image without a desktop belongs to index-2.json only
        if (m.get("desktop") == "none") != v2:
            continue
        key = m["distro"]
        if key not in newest or m["created"] > newest[key][1]["created"]:
            newest[key] = (d, m)
    rank = lambda k: next((i for i, o in enumerate(ORDER) if k.startswith(o)), len(ORDER))
    entries = []
    for key in sorted(newest, key=lambda k: (rank(k), k)):
        d, m = newest[key]
        e = {"distro": key, "label": label(key), "name": m["name"], "size": m["size"], "unpacked_size": m["unpacked_size"],
             "desktops": desktops(key)}
        if v2:
            # the Touch shell stays under "desktops"; plasma and gnome (and xfce) are in the sets
            e["desktops"] = {}
            for family, (dl, inst) in TOUCH_V2.items():
                if key.startswith(family):
                    e["desktops"] = {"touch": {"download": dl, "installed": inst}}
            e["desktopSets"] = desktop_sets(key)
        if url:
            e["url"] = url.format(name=m["name"])
        else:
            e["dir"] = d
        entries.append(e)
    json.dump(entries, sys.stdout, indent=1)
    sys.stdout.write("\n")


main()
