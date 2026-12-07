#!/usr/bin/env bash
# Serves the Linux images (rootfs/out), the apt source (repo/out), the test catalogs (build/catalog, at /catalog/) and the Windows apps
# bundles they name (build/windows, at /windows/) from this computer on
# port 8090, and makes it reachable from the connected device at http://127.0.0.1:8090 (adb reverse).
#   tools/serve.sh [--rate 100mbit]   (rate limiting needs the device side; not implemented)
set -euo pipefail
cd "$(dirname "$0")/.."
A=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb
mkdir -p build/serve; ln -sfn ../../rootfs/out build/serve/images; ln -sfn ../../repo/out build/serve/apt
# the test catalogs of tools/catalog.sh build --test (the app's debug address override points at /catalog/)
mkdir -p build/catalog; ln -sfn ../catalog build/serve/catalog
# the Windows apps bundles of a test catalog (tools/catalog.sh build --test --bundle-file build/windows/FILE): /windows/FILE
mkdir -p build/windows; ln -sfn ../windows build/serve/windows
# (a checkout without built images serves the rest)
if [ -d rootfs/out ]; then
  # images/current: the newest image (the app's default install source in development)
  newest=$(ls -1d rootfs/out/*/ 2>/dev/null | grep -v '/current/$' | sort | tail -1 || true)
  [ -n "$newest" ] && ln -sfn "$(basename "$newest")" rootfs/out/current
  # the installer's menu: the newest image of each distribution
  python3 -I tools/image-index.py rootfs/out > rootfs/out/index.json.tmp && mv rootfs/out/index.json.tmp rootfs/out/index.json
  python3 -I tools/image-index.py rootfs/out --v2 > rootfs/out/index-2.json.tmp && mv rootfs/out/index-2.json.tmp rootfs/out/index-2.json
fi
$A reverse tcp:8090 tcp:8090 >/dev/null
exec python3 -I -m http.server 8090 --bind 127.0.0.1 --directory build/serve
