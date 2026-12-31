#!/usr/bin/env bash
# Builds Kestrel's guest tools bundle: the guest-side files the app mounts read-only at
# /opt/kestrel/tools in every system, so one app update updates every distribution.
#
#   build/guest-tools/                 the layout (mirrors guest/kestrel-session/build-deb.sh)
#     sbin/kestrel-init                session supervisor
#     lib/libkestrel-root.so           root mode's preload; lib/dri/kestrel_drv_video.so, Flatpak apps' VA-API driver;
#                                      kestrel-gtk-theme.py, the theme's look for Kestrel's GTK 4 windows
#     libexec/                         kestrel-launchd, kestrel-desktopd, kestrel-shell, kestrel-plasma, kestrel-gnome,
#                                      kestrel-gnome-modes (follows a rotation in the Shell run nested), kestrel-icon-cache, kestrel-postponed (the shorter install, kestrel-desktopd's speed_setup), kestrel-shortcuts,
#                                      kestrel-switcher (the window switcher's helper), kestrel-desktop-bg (the XFCE desktop's start: xfdesktop on Wayland or on X11),
#                                      kestrel-im, kestrel-xim, kestrel-notifyd, kestrel-nested-recv, kestrel-venus-selftest (kestrel-init's check of a Venus session before the desktop), kestrel-bwrap, kestrel-bwrap.py and kestrel-bwrap-cap (Flatpak's bwrap and its root-mode trampoline),
#                                      kestrel-install-apps (the Install apps window, guest/apps), kestrel-window-switcher (its options)
#     bin/                             every program of guest/tools/bin (kestrel-app, kestrel-browser, kestrel-account), kestrel-open,
#                                      kestrel-windows-offer (opens Windows programs and packages, offers Windows apps where it is missing)
#     x11/bin/                         xfce4-keyboard-settings, xfce4-mouse-settings: the system's dialogs on Kestrel's X display
#     handlers/applications/           the link handler's launcher (kestrel-open.desktop), the Windows file handler's
#                                      (kestrel-windows-offer.desktop) and the Install apps entry
#     services/                        default services; services/OVERRIDABLE names the ones a system may replace
#     etc/                             environment, environment.*, desktop-user
#     share/                           desktop-sets.tsv (kestrel-desktopd's package lists), apps-builtin/ (Kestrel's app list: one
#                                      definition per app, hooks, flags.sh, vendor signing keys, SERIAL, RECIPES), apps (a link to
#                                      /opt/kestrel/catalog/current: the catalog the app chose; a guest path, so it is dangling on
#                                      the PC), catalog-engine (the engine level, from guest/tools/CATALOG_ENGINE),
#                                      GNOME extension, kestrel-im.desktop, themes, PipeWire's Android audio config
#     VERSION, MANIFEST                the version; sha256 of every other file (of a link: of its target text)
#   app/src/main/assets/guest-tools.tar.zst   the bundle (reproducible tar, zstd)
#   app/src/main/assets/guest-tools.id        the first 16 hex digits of sha256(MANIFEST): the bundle's name
#   (the Google Play variant, KESTREL_PLAY=1, writes both to app/build-play/generated/guest-assets/ and stages its layout in
#   app/build-play/generated/guest-tools-staging/: the standard build's files are never touched, and the Play variant is
#   never made with the full edition)
#
# The full edition (tools/edition.sh) adds the files of private/guest/overlay on top of this layout (libexec/hooks/NAME
# are what kestrel-launchd runs on "!hook NAME").
#
# Binaries are the same on every distribution (they run on Debian, Fedora, Arch and Ubuntu), so
# there is no libexec/<family>/. Asset files are replaced only when their content changes.
set -euo pipefail
cd "$(dirname "$0")/.."
# the catalog's content must match the hash recorded with its serial (tools/catalog.sh bump after an edit)
tools/catalog.sh check
make -s -C runtime guest
# the two input-method helpers, built on this computer against guest/sysroot.lock's packages, when missing or older
# than their sources (the scripts, the C file, the lock)
for h in im xim; do
  if [ ! -x "runtime/out/kestrel-$h" ] || [ -n "$(find "guest/$h/kestrel-$h.c" "tools/build-$h.sh" guest/sysroot.lock -newer "runtime/out/kestrel-$h")" ]; then
    "tools/build-$h.sh"
  fi
done
# the Flatpak apps' VA-API driver, built on this computer from the pinned libva headers, when missing or older
# than its source (the script, the C file, the lock)
if [ ! -f runtime/out/bundle/kestrel_drv_video.so ] || [ -n "$(find guest/va-driver/kestrel_drv_video.c tools/build-va-bundle.sh guest/sysroot.lock -newer runtime/out/bundle/kestrel_drv_video.so)" ]; then
  tools/build-va-bundle.sh
fi
# every guest binary built on this computer runs on Debian 13's glibc (2.41) or newer: a builder with a newer cross glibc
# could otherwise make binaries that need symbols the oldest supported systems lack
GLIBC_MAX=2.41
for f in runtime/out/kestrel-init runtime/out/libkestrel-root.so runtime/out/kestrel-bwrap-cap runtime/out/kestrel-venus-selftest runtime/out/kestrel-im runtime/out/kestrel-xim; do
  need=$(aarch64-linux-gnu-readelf -V --wide "$f" | grep -o 'GLIBC_[0-9][0-9.]*' | sed 's/GLIBC_//' | sort -uV | tail -1)
  if [ -n "$need" ] && [ "$(printf '%s\n%s\n' "$need" "$GLIBC_MAX" | sort -V | tail -1)" != "$GLIBC_MAX" ]; then
    echo "guest tools: $f needs glibc $need, newer than Debian 13's $GLIBC_MAX (build it with an older cross glibc)" >&2; exit 1
  fi
done
# the Flatpak bundle's driver and root mode's preload must also load on a 22.08 runtime's glibc (2.35)
GLIBC235_MAX=2.35
for f in runtime/out/bundle/kestrel_drv_video.so runtime/out/libkestrel-root.so; do
  need=$(aarch64-linux-gnu-readelf -V --wide "$f" | grep -o 'GLIBC_[0-9][0-9.]*' | sed 's/GLIBC_//' | sort -uV | tail -1)
  if [ -n "$need" ] && [ "$(printf '%s\n%s\n' "$need" "$GLIBC235_MAX" | sort -V | tail -1)" != "$GLIBC235_MAX" ]; then
    echo "guest tools: $f needs glibc $need, newer than a 22.08 runtime's $GLIBC235_MAX" >&2; exit 1
  fi
done
VARIANT=$(tools/variant.sh)
if [ "$VARIANT" = play ]; then
  [ "$(tools/edition.sh)" = public ] || { echo "guest tools: the Google Play variant is never made with the full edition (KESTREL_PRIVATE=0)" >&2; exit 1; }
  B=app/build-play/generated/guest-tools-staging
  A=app/build-play/generated/guest-assets
else
  B=build/guest-tools
  A=app/src/main/assets
fi
rm -rf "$B"
VERSION=$(tr -d ' \n' < guest/tools/VERSION)
install -D -m 755 runtime/out/kestrel-init "$B/sbin/kestrel-init"
install -D -m 755 runtime/out/libkestrel-root.so "$B/lib/libkestrel-root.so"
install -D -m 644 runtime/out/bundle/kestrel_drv_video.so "$B/lib/dri/kestrel_drv_video.so"
# GNOME's devkit viewer without its 480x480 minimum size (kestrel-gnome preloads it)
aarch64-linux-gnu-gcc -O2 -Wall -Werror -shared -fPIC -o "$B/lib/libkestrel-devkit-min.so" guest/gnome/kestrel-devkit-min.c -ldl
for f in kestrel-launchd kestrel-desktopd kestrel-plasma kestrel-gnome kestrel-gnome-modes kestrel-icon-cache kestrel-postponed kestrel-bwrap kestrel-shortcuts kestrel-switcher kestrel-desktop-bg; do install -D -m 755 "guest/session/bin/$f" "$B/libexec/$f"; done
install -D -m 644 guest/session/bin/kestrel-bwrap.py "$B/libexec/kestrel-bwrap.py"   # run by kestrel-bwrap (python3 -I)
install -D -m 755 runtime/out/kestrel-venus-selftest "$B/libexec/kestrel-venus-selftest"   # kestrel-init runs it in a Venus session before the desktop
install -D -m 755 runtime/out/kestrel-bwrap-cap "$B/libexec/kestrel-bwrap-cap"   # root-mode trampoline: the root stage caps it per session
install -D -m 755 guest/shell/kestrel-shell "$B/libexec/kestrel-shell"
install -D -m 755 runtime/out/kestrel-im "$B/libexec/kestrel-im"
install -D -m 755 runtime/out/kestrel-xim "$B/libexec/kestrel-xim"
install -D -m 755 guest/notifyd/kestrel-notifyd "$B/libexec/kestrel-notifyd"
# touch gestures inside KDE Plasma: the receiver, and the KWin script kestrel-plasma installs for the person
install -D -m 755 guest/kwin/kestrel-helper/kestrel-nested-recv "$B/libexec/kestrel-nested-recv"
install -D -m 644 guest/kwin/kestrel-helper/metadata.json "$B/share/kwin/scripts/kestrel-helper/metadata.json"
install -D -m 644 guest/kwin/kestrel-helper/contents/code/main.js "$B/share/kwin/scripts/kestrel-helper/contents/code/main.js"
install -D -m 755 guest/open/kestrel-open "$B/bin/kestrel-open"
install -D -m 755 guest/open/kestrel-windows-offer "$B/bin/kestrel-windows-offer"
# XFCE's X11-only settings dialogs, started on Kestrel's X display (x11/bin is first in the session's PATH)
for f in xfce4-keyboard-settings xfce4-mouse-settings; do install -D -m 755 guest/session/bin/kestrel-x11-settings "$B/x11/bin/$f"; done
if [ -d guest/tools/bin ]; then for f in guest/tools/bin/*; do install -D -m 755 "$f" "$B/bin/${f##*/}"; done; fi
install -d "$B/services"
install -m 644 guest/session/services/* "$B/services/"
# what a system's own /etc/kestrel/services entry of the same name replaces: the desktop background (a person's own
# 51-xfdesktop; the old Fedora image's swaybg-only copy is removed at the start by kestrel-desktop-bg --repair); any
# other name there is added
printf '%s\n' 51-xfdesktop > "$B/services/OVERRIDABLE"
for e in guest/session/environment guest/session/environment.*; do install -D -m 644 "$e" "$B/etc/${e##*/}"; done
echo kestrel > "$B/etc/desktop-user"
# KWin's InputMethod entry: the same file, with Exec in the bundle (the deb's path is not there on Fedora or Arch)
mkdir -p "$B/share"
sed 's#^Exec=/usr/libexec/kestrel/#Exec=/opt/kestrel/tools/libexec/#' guest/im/kestrel-im.desktop > "$B/share/kestrel-im.desktop"
chmod 644 "$B/share/kestrel-im.desktop"
install -D -m 644 -t "$B/share/gnome-shell/extensions/kestrel-keyboard@kestrel" guest/gnome/kestrel-keyboard@kestrel/*
# Kestrel's link handler for every distribution: the same desktop file id as the deb's, so
# where a system has its own copy (the deb's, an image's) this one shadows it, so the Exec and the icon are the
# current ones: its folder is first in XDG_DATA_DIRS and alone there (the rest of share/ must not shadow a
# distribution's data, themes among them). The default (etc/xdg/mimeapps.list) is last in XDG_CONFIG_DIRS, so
# a system's or user's own default still wins. The folder also holds the Install apps entry (app.kestrel.InstallApps.desktop):
# the phone's Linux apps list reads only a system's own folders, so the entry shows in the desktop's menu and not there
sed 's#^Exec=/usr/bin/kestrel-open#Exec=/opt/kestrel/tools/bin/kestrel-open#' guest/open/kestrel-open.desktop > "$B/handlers.tmp"
install -D -m 644 "$B/handlers.tmp" "$B/handlers/applications/kestrel-open.desktop"; rm "$B/handlers.tmp"
# Windows programs (.exe, .msi) and packages (.msix and the other store formats; shared-mime-info 2.4 and later knows them all,
# and every supported distribution has it) open with kestrel-windows-offer: the default of etc/xdg/mimeapps.list, before and after
# Windows apps is installed (it then hands the file to Windows apps' own launcher)
install -D -m 644 guest/open/kestrel-windows-offer.desktop "$B/handlers/applications/kestrel-windows-offer.desktop"
# its windows' own entry (hidden): a task list finds a window's icon by the window's app id, app.kestrel.WindowsOffer
install -D -m 644 guest/open/app.kestrel.WindowsOffer.desktop "$B/handlers/applications/app.kestrel.WindowsOffer.desktop"
# .exe files as Kestrel's own type, no executable one (guest/open/kestrel-windows-mime.xml says why): its own MIME folder,
# first in the session's data folders, with the database update-mime-database builds from it
install -D -m 644 guest/open/kestrel-windows-mime.xml "$B/handlers/mime/packages/kestrel-windows-mime.xml"
update-mime-database "$B/handlers/mime" 2>/dev/null || { echo "guest tools: update-mime-database is needed (shared-mime-info)" >&2; exit 1; }
install -D -m 644 guest/tools/share/apps/icons/windows-apps.png "$B/handlers/icons/hicolor/128x128/apps/app.kestrel.WindowsOffer.png"
install -D -m 755 guest/apps/kestrel-install-apps "$B/libexec/kestrel-install-apps"
# the desktop theme's look for Kestrel's GTK 4 windows (Install apps, the Windows file handler; Windows apps' bundle carries a
# copy): a module, read by path
install -D -m 644 guest/tools/lib/kestrel-gtk-theme.py "$B/lib/kestrel-gtk-theme.py"
install -D -m 644 guest/apps/app.kestrel.InstallApps.desktop "$B/handlers/applications/app.kestrel.InstallApps.desktop"
install -D -m 644 guest/apps/app.kestrel.InstallApps.svg "$B/handlers/icons/hicolor/scalable/apps/app.kestrel.InstallApps.svg"
# XFCE's Settings entry for the window switcher's options (kestrel-window-switcher)
install -D -m 755 guest/apps/kestrel-window-switcher "$B/libexec/kestrel-window-switcher"
install -D -m 644 guest/apps/app.kestrel.WindowSwitcher.desktop "$B/handlers/applications/app.kestrel.WindowSwitcher.desktop"
install -D -m 644 guest/apps/app.kestrel.WindowSwitcher.svg "$B/handlers/icons/hicolor/scalable/apps/app.kestrel.WindowSwitcher.svg"
install -D -m 644 guest/open/mimeapps.list "$B/etc/xdg/mimeapps.list"
install -D -m 644 guest/session/share/desktop-sets.tsv "$B/share/desktop-sets.tsv"
# Kestrel's built-in app list (data 644, the tree kept: keys/ is in it): sourced and read, never run from here. share/apps is the
# link everything reads through (the files Kestrel wrote into systems name /opt/kestrel/tools/share/apps/flags.sh): it names
# the catalog the app chose, in the folder the app binds read-only at /opt/kestrel/catalog. Both folders are bound with
# --bind-ro-guest, so the runtime resolves this absolute link as a guest path
(cd guest/tools/share && find apps -type f | LC_ALL=C sort | while IFS= read -r f; do install -D -m 644 "$f" "$OLDPWD/$B/share/apps-builtin/${f#apps/}"; done)
ln -s /opt/kestrel/catalog/current "$B/share/apps"
install -D -m 644 guest/tools/CATALOG_ENGINE "$B/share/catalog-engine"
install -D -m 644 guest/session/pipewire/kestrel-android.conf "$B/share/pipewire/kestrel-android.conf"
install -D -m 644 guest/session/pipewire/client-no-rt.conf "$B/share/pipewire/client-no-rt.conf"
install -D -m 644 guest/session/themes/Greybird-dark/gtk-4.0/gtk.css "$B/share/themes/Greybird-dark/gtk-4.0/gtk.css"
# the full edition's own guest files (the app's gradle build hands its edition over as KESTREL_PRIVATE)
EDITION=$(tools/edition.sh)
echo "guest tools: $EDITION edition (KESTREL_PRIVATE=${KESTREL_PRIVATE-unset})"
if [ "$EDITION" = full ] && [ -d private/guest/overlay ]; then cp -a private/guest/overlay/. "$B"/; fi
# the Google Play variant (tools/variant.sh): the Windows bundle comes with the app as a pack, so the built-in catalog names it
# as pack:windows instead of the https address (the tracked file keeps its address), with the content hash recorded
# again for that content (the serial stays); share/play is the marker kestrel-app accepts a pack address by
echo "guest tools: $VARIANT variant (KESTREL_PLAY=${KESTREL_PLAY-unset})"
if [ "$VARIANT" = play ]; then
  sed -i 's#^bundle-url\t.*#bundle-url\tpack:windows#' "$B/share/apps-builtin/windows-apps.app"
  grep -q '^bundle-url	pack:windows$' "$B/share/apps-builtin/windows-apps.app" || { echo "guest tools: the Windows entry's bundle-url was not rewritten" >&2; exit 1; }
  tools/catalog.sh rehash --dir "$B/share/apps-builtin" >/dev/null
  tools/catalog.sh check --play --dir "$B/share/apps-builtin" >/dev/null
  install -D -m 644 /dev/null "$B/share/play"
  if grep -rl 'kestrel-images' "$B" >/dev/null 2>&1; then echo "guest tools: the Play archive still names the image server: $(grep -rl 'kestrel-images' "$B" | head -3 | tr '\n' ' ')" >&2; exit 1; fi
fi
echo "$VERSION" > "$B/VERSION"
# a link's line is the sha256 of its target text (GuestBundle.hashOf); sha256sum would follow it, and fail on a dangling one
(cd "$B" && find . \( -type f -o -type l \) ! -name MANIFEST | LC_ALL=C sort | while IFS= read -r f; do
    if [ -L "$f" ]; then printf '%s  %s\n' "$(printf %s "$(readlink "$f")" | sha256sum | cut -d' ' -f1)" "$f"; else sha256sum "$f"; fi
done > MANIFEST)
ID=$(sha256sum "$B/MANIFEST" | cut -c1-16)
mkdir -p "$A"
T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT
tar -C "$B" --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner --mode=u+rw,go+r-w -cf - . | zstd -q -19 -T0 -o "$T/guest-tools.tar.zst"
echo "$ID" > "$T/guest-tools.id"
for f in guest-tools.tar.zst guest-tools.id; do cmp -s "$T/$f" "$A/$f" || cp "$T/$f" "$A/$f"; done
echo "guest tools $VERSION ($ID): $(du -h "$A/guest-tools.tar.zst" | cut -f1), $(wc -l < "$B/MANIFEST") files"
