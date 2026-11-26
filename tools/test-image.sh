#!/usr/bin/env bash
# Unpacks a Kestrel image (rootfs/out/NAME) on the connected device into files/NAME-test, the way
# the app's installer does (zstd, then kestrel-untar under the trap runtime), without touching
# the installed system, then runs a few commands in it through the app's own runtime. For testing
# a new image (Arch Linux ARM, say) on a device that keeps its system. Debug builds only.
#   tools/test-image.sh rootfs/out/archlinuxarm-xfce-20261114 ['commands']
#   tools/test-image.sh --remove NAME      deletes files/NAME-test again
set -euo pipefail
cd "$(dirname "$0")/.."
A=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb
if [ "${1:-}" = --remove ]; then
    T=$2-test
    [[ $T =~ ^[a-z0-9.-]+-test$ ]] || { echo "bad name" >&2; exit 2; }
    # the files are the app's own (normal mode): plain removal
    tools/app-sh.sh "chmod -R u+rwX \$KESTREL_FILES/$T 2>/dev/null; rm -rf \$KESTREL_FILES/$T \$KESTREL_FILES/state-$T; echo removed"
    exit
fi
IMG=$1; NAME=$(basename "$IMG"); T=$NAME-test
CMDS=${2:-'cat /etc/os-release | head -3; uname -m; id kestrel; ls /usr/sbin/kestrel-init; command -v pacman apt-get; echo shell ok'}
[ -f "$IMG/manifest.json" ] || { echo "no image at $IMG" >&2; exit 1; }
cat "$IMG"/chunk-*.part > "build/$NAME.tar.zst"
$A push "build/$NAME.tar.zst" /data/local/tmp/kestrel-image.tar.zst >/dev/null
rm -f "build/$NAME.tar.zst"
tools/app-sh.sh "rm -rf \$KESTREL_FILES/$T \$KESTREL_FILES/state-$T; mkdir -p \$KESTREL_FILES/$T/proc \$KESTREL_FILES/$T/dev \$KESTREL_FILES/$T/sys \$KESTREL_FILES/$T/run \$KESTREL_FILES/$T/tmp \$KESTREL_FILES/state-$T
\$KESTREL_LIB/libzstd_cli.so -dc -q /data/local/tmp/kestrel-image.tar.zst | \$KESTREL_LIB/libkestrel_run.so --backend trap --rootfs \$KESTREL_FILES/$T --state \$KESTREL_FILES/state-$T --bind \$KESTREL_LIB/libkestrel_untar.so:/.kestrel-untar -- /.kestrel-untar | tail -1"
$A shell rm -f /data/local/tmp/kestrel-image.tar.zst
KESTREL_GUEST=$T tools/guest-run.sh "$CMDS"
