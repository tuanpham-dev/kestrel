#!/usr/bin/env bash
# Prepares build/third_party/smithay: Smithay at the pinned revision with Kestrel's patches
# (compositor/patches/smithay-*.patch) applied. Cargo uses it through [patch] in Cargo.toml.
#   0001: XWaylandClientData::new, so the compositor can start Xwayland inside the guest
#   0002: text-input hooks (surrounding text, cursor rectangle) for the compositor as input method
#   0003: tablet tool set_grab locked its mutex twice (deadlock on every pen tip down)
#   0004: linux-dmabuf advertised at version 5 (GTK 4.18 crashes on version 6 feedback)
#   0005: text-input cursor rectangles 0 wide (a caret, as GTK sends it) are kept
#   0006: an Xwayland client made with XWaylandClientData::new has no child: its disconnect does not panic (it aborted the app when Xwayland exited at once)
#   0007: the XWM flushes its connection after announcing a selection and after asking an X11 owner for its targets (xclip's primary was never asked; a paste raced the new owner)
#   0008: wl_output.done sent twice per output change to clients with xdg-output 3 (libxfce4windowing before 4.20.6 applied only every second change: xfdesktop's background kept an old size)
#   0009: xdg-toplevel-icon: a buffer destroyed before its icon is no protocol error (Wine 11 frees an old icon's buffer first, which disconnected it)
set -euo pipefail
cd "$(dirname "$0")/.."
REV=9ff2c5a410e91c592e19d6fb126c299308dce119
S=build/third_party/smithay
STAMP=$S/.kestrel-patched
want=$(cat compositor/patches/smithay-*.patch | sha256sum | cut -c1-16)
[ -f "$STAMP" ] && [ "$(cat "$STAMP")" = "$want" ] && exit 0
rm -rf "$S"; mkdir -p build/third_party
git clone -q https://github.com/Smithay/smithay.git "$S"
git -C "$S" checkout -q "$REV"
for p in compositor/patches/smithay-*.patch; do git -C "$S" apply --whitespace=nowarn "$PWD/$p"; done
echo "$want" > "$STAMP"
echo "smithay prepared at $S"
