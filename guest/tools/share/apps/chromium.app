# Chromium: one definition read by kestrel-app and by the Kestrel app
name	Chromium
line	Web browser
letter	C
icon	icons/chromium.png
category	internet
pkgs.debian	chromium
pkgs.ubuntu	chromium
pkgs.fedora	chromium
pkgs.arch	chromium
installed.debian	/usr/bin/chromium
installed.ubuntu	/usr/bin/chromium
installed.fedora	/usr/share/applications/chromium-browser.desktop
installed.arch	/usr/bin/chromium
patched.debian	/var/lib/kestrel/apps/chromium.patched /etc/chromium.d/kestrel-wayland
patched.ubuntu	/var/lib/kestrel/apps/chromium.patched /etc/chromium.d/kestrel-wayland
patched.fedora	/var/lib/kestrel/apps/chromium.patched
patched.arch	/var/lib/kestrel/apps/chromium.patched
launchers.debian	chromium
launchers.ubuntu	chromium
launchers.fedora	chromium-browser
launchers.arch	chromium
repo.ubuntu	debian
patch.debian	options-file /etc/chromium.d/kestrel-apps
patch.ubuntu	options-file /etc/chromium.d/kestrel-apps
patch.fedora	options-file /etc/chromium/chromium.conf
patch.arch	options-file /etc/chromium-flags.conf
# approx.*: whole megabytes of download, added to a selection's size while the source is not set up. Measured on the tablet on 18 Nov 2026
# (kestrel-desktopd size app:ID after __repo-setup, on Debian 13, Ubuntu 26.04 and Fedora 45; arm64).
approx.ubuntu	117
