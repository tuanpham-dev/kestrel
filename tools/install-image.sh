#!/usr/bin/env bash
# Development installer (the app has its own): verifies an image's manifest signature and
# chunk hashes on this computer, pushes the chunks to the device and unpacks them inside the
# Kestrel app (through run-as, debug build) into files/<target>.
#   tools/install-image.sh rootfs/out/<name> [target-dir-name]
# KESTREL_PKG names another debuggable package to install into.
set -euo pipefail
cd "$(dirname "$0")/.."
IMG=$1; TARGET=${2:-guest}
SH=tools/app-sh.sh
A=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb
openssl pkeyutl -verify -rawin -pubin -inkey rootfs/keys/image-signing.pub -in "$IMG/manifest.json" -sigfile "$IMG/manifest.sig"
python3 -I - "$IMG" <<'EOF'
import hashlib, json, os, sys
d = sys.argv[1]; m = json.load(open(os.path.join(d, "manifest.json")))
for c in m["chunks"]:
    h = hashlib.sha256(open(os.path.join(d, c["file"]), "rb").read()).hexdigest()
    assert h == c["sha256"] and os.path.getsize(os.path.join(d, c["file"])) == c["size"], c["file"]
print(f"{len(m['chunks'])} chunks verified")
EOF
$A shell rm -rf /data/local/tmp/kestrel-img; $A shell mkdir -p /data/local/tmp/kestrel-img
$A push "$IMG"/chunk-*.part /data/local/tmp/kestrel-img/ | tail -1
time $SH "rm -rf \$KESTREL_FILES/$TARGET && mkdir -p \$KESTREL_FILES/$TARGET && cat /data/local/tmp/kestrel-img/chunk-*.part | \$KESTREL_LIB/libzstd_cli.so -d -q | toybox tar -x -C \$KESTREL_FILES/$TARGET 2>&1 | grep -v 'chown\|Cannot change ownership' | head -5; du -sh \$KESTREL_FILES/$TARGET"
$A shell rm -rf /data/local/tmp/kestrel-img
