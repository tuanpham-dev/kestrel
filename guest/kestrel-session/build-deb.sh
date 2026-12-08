#!/usr/bin/env bash
# Builds kestrel-session_<version>_arm64.deb into build/out/: the guest side of a Kestrel session.
#   /usr/sbin/kestrel-init                 session supervisor (runtime/init)
#   /etc/kestrel/services/*                default services (guest/session/services)
#   /etc/kestrel/desktop-user              "kestrel"
#   /etc/gdb/gdbinit.d/kestrel.gdb         gdb settings for the runtime
#   /usr/bin/strace                        the output filter; Debian's strace diverted to strace.real
#   /etc/kestrel/environment               session environment (Mesa, Firefox settings)
#   /etc/apt/preferences.d/99kestrel       pins the Kestrel archive above Debian
#   /etc/xdg/xfce4/xfconf/.../*.xml        XFCE defaults for Kestrel (wallpaper)
#   /usr/libexec/kestrel/kestrel-launchd   starts apps the Android side asks for
#   /usr/share/pipewire/pipewire.conf.d/   audio to and from Android (FIFOs in /run/kestrel)
#   /etc/chromium.d/                       Chromium on Wayland with text-input v3
#   kestrel-notifyd, kestrel-open           notifications and web/mail links to Android
#   kestrel-im + GNOME Shell extension      Android's keyboard in nested KDE Plasma and GNOME
set -euo pipefail
cd "$(dirname "$0")/../.."
VERSION=${VERSION:-0.5.1}
make -s -C runtime guest
S=build/kestrel-session; rm -rf "$S"
install -D -m 755 runtime/out/kestrel-init "$S/usr/sbin/kestrel-init"
install -D -m 644 runtime/out/libkestrel-root.so "$S/usr/lib/aarch64-linux-gnu/kestrel/libkestrel-root.so"
install -d "$S/etc/kestrel/services"
install -m 644 guest/session/services/* "$S/etc/kestrel/services/"
echo kestrel > "$S/etc/kestrel/desktop-user"
install -D -m 644 guest/session/gdbinit "$S/etc/gdb/gdbinit.d/kestrel.gdb"
install -D -m 755 guest/session/strace "$S/usr/bin/strace"
install -D -m 755 guest/session/bin/kestrel-launchd "$S/usr/libexec/kestrel/kestrel-launchd"
install -D -m 755 guest/session/bin/kestrel-desktopd "$S/usr/libexec/kestrel/kestrel-desktopd"
install -D -m 755 guest/session/bin/kestrel-icon-cache "$S/usr/libexec/kestrel/kestrel-icon-cache"
install -D -m 755 guest/session/bin/kestrel-postponed "$S/usr/libexec/kestrel/kestrel-postponed"
install -D -m 755 guest/session/bin/kestrel-shortcuts "$S/usr/libexec/kestrel/kestrel-shortcuts"
install -D -m 755 guest/session/bin/kestrel-switcher "$S/usr/libexec/kestrel/kestrel-switcher"
install -D -m 755 guest/session/bin/kestrel-desktop-bg "$S/usr/libexec/kestrel/kestrel-desktop-bg"
# the window switcher's options in XFCE's Settings
install -D -m 755 guest/apps/kestrel-window-switcher "$S/usr/libexec/kestrel/kestrel-window-switcher"
sed 's#^Exec=/opt/kestrel/tools/libexec/#Exec=/usr/libexec/kestrel/#' guest/apps/app.kestrel.WindowSwitcher.desktop > "$S/ws.desktop"
install -D -m 644 "$S/ws.desktop" "$S/usr/share/applications/app.kestrel.WindowSwitcher.desktop"; rm "$S/ws.desktop"
install -D -m 644 guest/apps/app.kestrel.WindowSwitcher.svg "$S/usr/share/icons/hicolor/scalable/apps/app.kestrel.WindowSwitcher.svg"
# the X input method (built in the guest: tools/build-xim.sh)
install -D -m 755 runtime/out/kestrel-xim "$S/usr/libexec/kestrel/kestrel-xim"
# the input method of nested Wayland desktops (KWin; built on the host: tools/build-im.sh)
install -D -m 755 runtime/out/kestrel-im "$S/usr/libexec/kestrel/kestrel-im"
install -D -m 644 guest/im/kestrel-im.desktop "$S/usr/share/kestrel/kestrel-im.desktop"
# GNOME Shell's side of it (the Shell asks for an on-screen keyboard: kestrel-im tell)
install -D -m 644 -t "$S/usr/share/gnome-shell/extensions/kestrel-keyboard@kestrel" guest/gnome/kestrel-keyboard@kestrel/*
# the VA-API driver (hardware video decoding through Android; built in the guest:
# tools/build-va.sh) and the players' defaults that use it
install -D -m 644 runtime/out/kestrel_drv_video.so "$S/usr/lib/aarch64-linux-gnu/dri/kestrel_drv_video.so"
install -D -m 644 guest/va-driver/kestrel-direct.lua "$S/etc/mpv/scripts/kestrel-direct.lua"
# root mode's service manager: docker-systemctl-replacement from Debian's "systemctl"
# package (EUPL-1.2; that package conflicts with systemd, so the script alone, run through
# Kestrel's systemctl/journalctl wrappers), with the units Kestrel runs itself or that cannot
# work here added to its ignore list
install -D -m 644 build/third_party/systemctl/systemctl.py "$S/usr/libexec/kestrel/systemctl.py"
# Kestrel fixes: templated units (postgresql@17-main) kept their instance name (%i);
# RuntimeDirectory= and friends are made (sshd needs /run/sshd)
patch -s --no-backup-if-mismatch -r - "$S/usr/libexec/kestrel/systemctl.py" guest/units/systemctl-kestrel.patch
# (in root mode they would act on Android's own network, firewall and clock, or take the screen)
sed -i 's/^    igno_always = \[ "network\*", "dbus", "systemd-\*" \]$/    igno_always = [ "network*", "Network*", "dbus", "systemd-*", "getty*", "serial-getty*", "console-*", "udisks2", "upower", "bluetooth", "ModemManager", "avahi-daemon", "wpa_supplicant", "rtkit-daemon", "accounts-daemon", "gdm*", "sddm", "lightdm", "ufw", "nftables", "netfilter-persistent", "iptables", "firewalld", "chrony*", "ntp*", "ntpsec*", "connman*", "iwd", "dhcpcd", "isc-dhcp*" ]/' "$S/usr/libexec/kestrel/systemctl.py"
grep -q '"getty\*"' "$S/usr/libexec/kestrel/systemctl.py" || { echo "systemctl.py: ignore list not patched" >&2; exit 1; }
install -D -m 755 guest/units/kestrel-units "$S/usr/libexec/kestrel/kestrel-units"
# (shipped where systemd's were: diverted to *.real in preinst, so no moment without them)
install -D -m 755 guest/units/systemctl "$S/usr/bin/systemctl"
install -D -m 755 guest/units/journalctl "$S/usr/bin/journalctl"
# the root-mode preload's old name (a session started before an upgrade still preloads it)
ln -s libkestrel-root.so "$S/usr/lib/aarch64-linux-gnu/kestrel/libkestrel-drm.so"
install -D -m 755 guest/session/bin/kestrel-plasma "$S/usr/libexec/kestrel/kestrel-plasma"
install -D -m 755 guest/session/bin/kestrel-gnome "$S/usr/libexec/kestrel/kestrel-gnome"
install -D -m 755 guest/session/bin/kestrel-gnome-modes "$S/usr/libexec/kestrel/kestrel-gnome-modes"
# the touch shell (its GTK 4 layer-shell libraries come with the "touch" desktop)
install -D -m 755 guest/shell/kestrel-shell "$S/usr/libexec/kestrel/kestrel-shell"
install -D -m 644 guest/session/chromium/kestrel-wayland "$S/etc/chromium.d/kestrel-wayland"
install -D -m 755 guest/notifyd/kestrel-notifyd "$S/usr/libexec/kestrel/kestrel-notifyd"
install -D -m 644 guest/notifyd/org.freedesktop.Notifications.service "$S/usr/share/dbus-1/services/org.kestrel.Notifications.service"
install -D -m 755 guest/open/kestrel-open "$S/usr/bin/kestrel-open"
install -D -m 644 guest/open/kestrel-open.desktop "$S/usr/share/applications/kestrel-open.desktop"
install -D -m 644 guest/open/mimeapps.list "$S/etc/xdg/mimeapps.list"
install -D -m 644 guest/portal/xfce-portals.conf "$S/etc/xdg-desktop-portal/xfce-portals.conf"
install -D -m 644 guest/portal/xdpw-config "$S/etc/xdg/xdg-desktop-portal-wlr/config"
install -D -m 644 guest/portal/kestrel.portal "$S/usr/share/xdg-desktop-portal/portals/kestrel.portal"
install -D -m 644 guest/portal/org.freedesktop.impl.portal.desktop.kestrel.service "$S/usr/share/dbus-1/services/org.freedesktop.impl.portal.desktop.kestrel.service"
install -D -m 644 guest/session/pipewire/kestrel-android.conf "$S/usr/share/pipewire/pipewire.conf.d/kestrel-android.conf"
install -D -m 644 guest/session/environment "$S/etc/kestrel/environment"
install -D -m 440 guest/session/sudoers-kestrel "$S/etc/sudoers.d/kestrel"
# Kestrel's apt source: a flat repository in the image repository's releases (tools/publish-apt.sh)
install -D -m 644 guest/session/apt/kestrel.sources "$S/etc/apt/sources.list.d/kestrel.sources"
install -D -m 644 repo/keys/kestrel-archive.asc "$S/usr/share/keyrings/kestrel-archive.asc"
install -D -m 644 guest/session/themes/Greybird-dark/gtk-4.0/gtk.css "$S/usr/share/kestrel/data/themes/Greybird-dark/gtk-4.0/gtk.css"
install -D -m 644 guest/session/environment.software "$S/etc/kestrel/environment.software"
for e in guest/session/environment.*; do [ "$e" = guest/session/environment.software ] || install -D -m 644 "$e" "$S/etc/kestrel/${e##*/}"; done
install -D -m 644 repo/pin/99kestrel "$S/etc/apt/preferences.d/99kestrel"
install -D -m 644 guest/session/xfce/xfce4-desktop.xml "$S/etc/xdg/xfce4/xfconf/xfce-perchannel-xml/xfce4-desktop.xml"
install -d "$S/DEBIAN"
cat > "$S/DEBIAN/control" <<EOF
Package: kestrel-session
Version: $VERSION
Architecture: arm64
Maintainer: Kestrel <archive@kestrel.invalid>
Depends: libc6, libva2, dbus-daemon, dbus-user-session, libxcb-imdkit1, libxkbcommon-x11-0, python3, systemd, libglib2.0-bin, dconf-gsettings-backend
Recommends: pipewire, pipewire-pulse, wireplumber, xfce4-panel, xfdesktop4, xfce4-settings, xdg-desktop-portal-wlr
Section: admin
Priority: optional
Description: Kestrel session supervisor and guest settings
 kestrel-init starts the session's services (D-Bus, PipeWire) without systemd,
 plus the gdb and strace settings for Kestrel's system-call runtime.
EOF
cat > "$S/DEBIAN/preinst" <<'EOF'
#!/bin/sh
set -e
# Debian's strace (now or when installed later) goes to /usr/bin/strace.real; ours is /usr/bin/strace.
if [ "$1" = install ] || [ "$1" = upgrade ]; then
  # the package ships desktop-user as "kestrel"; a set-up system's name survives the unpack (postinst puts it back)
  if [ -e /etc/kestrel/account-done ] && [ -s /etc/kestrel/desktop-user ]; then
    cp -p /etc/kestrel/desktop-user /etc/kestrel/desktop-user.keep
  fi
  dpkg-divert --package kestrel-session --rename --divert /usr/bin/strace.real --add /usr/bin/strace >/dev/null
  # systemd's systemctl and journalctl go to *.real; Kestrel's wrappers take their place
  for c in systemctl journalctl; do
    dpkg-divert --package kestrel-session --rename --divert /usr/bin/$c.real --add /usr/bin/$c >/dev/null
  done
fi
EOF
cat > "$S/DEBIAN/postinst" <<'EOF'
#!/bin/sh
set -e
if [ "$1" = configure ]; then
  if [ -e /etc/kestrel/desktop-user.keep ]; then mv -f /etc/kestrel/desktop-user.keep /etc/kestrel/desktop-user; fi
  # The desktop user: uid/gid 70000, outside every range Android uses (in root mode the ids are real).
  # Found by id, not by name: kestrel-account may have renamed it. With /etc/kestrel/account-done
  # the account is set up: this script touches neither sudo rules nor group membership then.
  # (Without the marker, a never-set-up system keeps today's behaviour: it keeps the password-less
  # rule of /etc/sudoers.d/kestrel. dpkg does write that file on every install, as a plain file
  # because a conffile prompt would stop an upgrade of a system where kestrel-account replaced it;
  # on a set-up system zz-kestrel-account sorts after it and decides.)
  # Root mode renumbers the account to the app's uid, so uid 70000 may not exist: then the account is the
  # user /etc/kestrel/desktop-user names, else kestrel (as the app resolves it), found by name.
  u=$(head -n 1 /etc/kestrel/desktop-user 2>/dev/null || true); [ -n "$u" ] || u=kestrel
  if ! getent passwd 70000 >/dev/null && ! getent passwd "$u" >/dev/null; then
    g=$(getent group 70000 | cut -d: -f1 || true)
    if [ -z "$g" ]; then
      g=$u
      getent group "$g" >/dev/null || groupadd -g 70000 "$g"
    fi
    if [ -e /etc/kestrel/account-done ]; then
      useradd -m -u 70000 -g "$g" -s /bin/bash "$u"
    else
      useradd -m -u 70000 -g "$g" -s /bin/bash -G audio,video,plugdev "$u" 2>/dev/null || useradd -m -u 70000 -g "$g" -s /bin/bash "$u"
    fi
  fi
fi
# GTK 3's input method list: the image build's query missed im-wayland, so GTK apps never used
# Android's keyboard. Regenerated here, on every install and upgrade.
q=/usr/lib/aarch64-linux-gnu/libgtk-3-0t64/gtk-query-immodules-3.0
[ -x "$q" ] && "$q" --update-cache || true
EOF
cat > "$S/DEBIAN/postrm" <<'EOF'
#!/bin/sh
set -e
if [ "$1" = remove ] || [ "$1" = purge ]; then
  dpkg-divert --package kestrel-session --rename --remove /usr/bin/strace >/dev/null || true
  for c in systemctl journalctl; do
    dpkg-divert --package kestrel-session --rename --remove /usr/bin/$c >/dev/null || true
  done
  # root mode's preload line (its library goes with this package)
  [ -f /etc/ld.so.preload ] && sed -i '\|/kestrel/libkestrel-root.so$|d' /etc/ld.so.preload && [ ! -s /etc/ld.so.preload ] && rm -f /etc/ld.so.preload
fi
if [ "$1" = abort-install ]; then
  for c in systemctl journalctl; do dpkg-divert --package kestrel-session --rename --remove /usr/bin/$c >/dev/null || true; done
fi
EOF
chmod 755 "$S/DEBIAN/preinst" "$S/DEBIAN/postinst" "$S/DEBIAN/postrm"
mkdir -p build/out
dpkg-deb --root-owner-group --build "$S" "build/out/kestrel-session_${VERSION}_arm64.deb" >/dev/null
echo "built build/out/kestrel-session_${VERSION}_arm64.deb"
