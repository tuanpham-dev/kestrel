#!/usr/bin/env bash
# Builds guest/va-driver/kestrel_drv_video.c into runtime/out/kestrel_drv_video.so inside the
# device's guest (its gcc and libva-dev; the host has no arm64 libva). Root mode session running.
# kestrel-session's build-deb.sh packages the result.
set -euo pipefail
cd "$(dirname "$0")/.."
A=${ADB:-$HOME/Android/sdk/platform-tools/adb}
F=/data/data/app.kestrel.linux/files
$A push guest/va-driver/kestrel_drv_video.c /data/local/tmp/kestrel_drv_video.c >/dev/null
$A shell su -c "'cp /data/local/tmp/kestrel_drv_video.c $F/guest/tmp/ && rm /data/local/tmp/kestrel_drv_video.c'"
tools/guest-root.sh 'dpkg -s libva-dev >/dev/null 2>&1 || DEBIAN_FRONTEND=noninteractive apt-get install -y -q libva-dev >/dev/null; cd /tmp && gcc -O2 -Wall -Wextra -Werror -fPIC -shared -fvisibility=hidden -o kestrel_drv_video.so kestrel_drv_video.c -lpthread && rm kestrel_drv_video.c'
$A shell su -c "'cp $F/guest/tmp/kestrel_drv_video.so /data/local/tmp/ && chmod 644 /data/local/tmp/kestrel_drv_video.so && rm $F/guest/tmp/kestrel_drv_video.so'"
mkdir -p runtime/out
$A pull /data/local/tmp/kestrel_drv_video.so runtime/out/kestrel_drv_video.so >/dev/null
$A shell rm -f /data/local/tmp/kestrel_drv_video.so
echo "built runtime/out/kestrel_drv_video.so"
