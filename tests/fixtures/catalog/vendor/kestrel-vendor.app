# test entry: GitHub CLI from its own repository, a vendor the APK has never used (tests/fixtures/catalog/vendor)
# Key: https://cli.github.com/packages/githubcli-archive-keyring.{gpg,asc}, current signing key
# 7F38 BBB5 9D06 4DBC B3D8 4D72 5612 B364 6231 3325 (checked 2026-11-19). Download: Debian 13.1 MiB with git there, 25.8 MB without.
name	GitHub CLI
line	Command line tool · from GitHub's repository
source	GitHub
letter	G
icon	icons/vlc.png
category	internet
pkgs.debian	gh
pkgs.ubuntu	gh
pkgs.fedora	gh
installed	/usr/bin/gh
patched	/var/lib/kestrel/apps/kestrel-vendor.patched
launchers	gh
cmds	gh
repo.debian	github
repo.ubuntu	github
repo.fedora	github
patch.debian	wrapper
patch.ubuntu	wrapper
patch.fedora	wrapper
approx.debian	26
approx.ubuntu	26
approx.fedora	33
