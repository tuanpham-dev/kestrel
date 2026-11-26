# Google Chrome: one definition read by kestrel-app and by the Kestrel app
name	Google Chrome
line	Web browser · from Google's repository
source	Google
letter	G
icon	icons/google-chrome.png
category	internet
pkgs.debian	google-chrome-stable
pkgs.ubuntu	google-chrome-stable
pkgs.fedora	google-chrome-stable
installed	/opt/google/chrome/chrome
patched	/var/lib/kestrel/apps/google-chrome.patched
launchers	google-chrome
cmds	google-chrome-stable google-chrome
repo.debian	google
repo.ubuntu	google
repo.fedora	google
patch.debian	wrapper
patch.ubuntu	wrapper
patch.fedora	wrapper
# approx.*: whole megabytes of download, added to a selection's size while the source is not set up. Measured on the tablet on 18 Nov 2026
# (kestrel-desktopd size app:ID after __repo-setup, on Debian 13, Ubuntu 26.04 and Fedora 45; arm64).
approx.debian	142
approx.ubuntu	142
approx.fedora	148
