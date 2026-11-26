#!/usr/bin/env bash
# Moves Kestrel's Mesa to another upstream release.
#
#   mesa/rebase.sh NEW_VERSION [--build]
#
# 1. Downloads mesa-NEW_VERSION.tar.xz from archive.mesa3d.org and checks its SHA-256 against
#    the one in upstream's release notes (docs/relnotes/NEW_VERSION.rst); MESA_UNVERIFIED=1 skips
#    that when the notes are not published yet.
# 2. Applies mesa/patches/*.patch in order to the new source (a git tree, one commit per patch).
#    A patch that applies only with fuzz is refreshed from the result (its header kept); one that
#    does not apply stops the script, leaving build/mesa-rebase/ for a manual rebase.
# 3. On success: writes the refreshed patches into mesa/patches/ and the new version, checksum
#    and KESTREL_REVISION=1 into mesa/version.sh (re-running for the version already in use keeps
#    its revision).
# 4. With --build: builds the package (mesa/build-in-root.sh → build/out/).
set -euo pipefail
cd "$(dirname "$0")/.."
NEW=${1:?usage: mesa/rebase.sh NEW_VERSION [--build]}
BUILD=${2:-}
[[ $NEW =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "not a Mesa release number: $NEW" >&2; exit 2; }
. mesa/version.sh
echo "rebasing from $MESA_VERSION to $NEW"

W=build/mesa-rebase
mkdir -p "$W"
T=$W/mesa-$NEW.tar.xz
if [ ! -f "$T" ]; then
    curl -fL --retry 3 -o "$T.part" "https://archive.mesa3d.org/mesa-$NEW.tar.xz"
    mv "$T.part" "$T"
fi
SHA=$(sha256sum "$T" | cut -c1-64)
echo "mesa-$NEW.tar.xz sha256 $SHA"
# upstream publishes the checksum in the release notes
NOTES=$(curl -fsSL --retry 3 "https://gitlab.freedesktop.org/mesa/mesa/-/raw/main/docs/relnotes/$NEW.rst" 2>/dev/null || true)
UP=$(printf '%s\n' "$NOTES" | sed -n "s/^ *SHA256: *\([0-9a-f]\{64\}\) *mesa-$NEW\.tar\.xz.*/\1/p" | head -1)
if [ -n "$UP" ]; then
    [ "$UP" = "$SHA" ] || { echo "checksum mismatch: upstream's release notes say $UP" >&2; rm -f "$T"; exit 1; }
    echo "  matches upstream's release notes"
elif [ "${MESA_UNVERIFIED:-}" = 1 ]; then
    echo "  WARNING: not checked against upstream (no release notes found; MESA_UNVERIFIED=1)" >&2
else
    echo "no upstream checksum found for $NEW (release notes not published?); MESA_UNVERIFIED=1 to go on" >&2; exit 1
fi

SRC=$W/mesa-$NEW
rm -rf "$SRC" "$W/patches"
tar -xJf "$T" -C "$W"
mkdir -p "$W/patches"
git -C "$SRC" init -q
git -C "$SRC" -c user.name=rebase -c user.email=rebase@localhost add -A
git -C "$SRC" -c user.name=rebase -c user.email=rebase@localhost commit -q -m "mesa $NEW"

failed=()
for p in mesa/patches/*.patch; do
    name=$(basename "$p")
    # --forward --batch: never asks (a patch upstream already merged would prompt "Assume -R?")
    P=(patch -d "$SRC" -p1 --forward --batch --silent --no-backup-if-mismatch)
    if "${P[@]}" --fuzz=0 --dry-run < "$p" >/dev/null 2>&1; then
        "${P[@]}" --fuzz=0 < "$p"
        cp "$p" "$W/patches/$name"
        echo "  $name: applies"
    elif "${P[@]}" --fuzz=3 --dry-run < "$p" >/dev/null 2>&1; then
        "${P[@]}" --fuzz=3 < "$p"
        find "$SRC" -name '*.orig' -delete
        # the original header (From/Subject/description), then the diff against the new source
        awk '/^(diff --git|--- )/ {exit} {print}' "$p" > "$W/patches/$name"
        # from the index, so files the patch creates are included
        git -C "$SRC" add -A
        git -C "$SRC" diff --cached >> "$W/patches/$name"
        echo "  $name: refreshed (applied with fuzz)"
    else
        failed+=("$name")
        if patch -d "$SRC" -p1 -R --batch --dry-run --silent < "$p" >/dev/null 2>&1; then
            echo "  $name: ALREADY IN UPSTREAM (applies in reverse) — drop it from mesa/patches/ and its README entry" >&2
        else
            echo "  $name: DOES NOT APPLY — rebase it by hand in $SRC" >&2
        fi
        continue
    fi
    git -C "$SRC" -c user.name=rebase -c user.email=rebase@localhost add -A
    git -C "$SRC" -c user.name=rebase -c user.email=rebase@localhost commit -q -m "$name"
done
cp mesa/patches/README.md "$W/patches/" 2>/dev/null || true

if [ ${#failed[@]} -gt 0 ]; then
    echo "stopped: ${failed[*]} need a manual rebase (the others are in $W/patches)" >&2
    exit 1
fi

cp "$W"/patches/*.patch mesa/patches/
# the same release again (patches refreshed by hand): the revision stays, so packages keep
# upgrading in order
REV=1
[ "$NEW" = "$MESA_VERSION" ] && REV=$KESTREL_REVISION
cat > mesa/version.sh <<EOF
# Mesa release Kestrel builds from, and Kestrel's revision of it.
# Rebased to $NEW with mesa/rebase.sh (from $MESA_VERSION).
# Bump KESTREL_REVISION when patches or options change without a new Mesa release.
MESA_VERSION=$NEW
MESA_SHA256=$SHA
KESTREL_REVISION=$REV
EOF
echo "mesa/version.sh and mesa/patches/ updated for $NEW"

if [ "$BUILD" = --build ]; then
    mesa/build-in-root.sh
    echo "built: $(ls build/out/kestrel-mesa_${NEW}-k${REV}_arm64.deb)"
fi
echo "next: install on a device and check it: vulkaninfo, eglinfo and dEQP (Turnip, Vulkan 1.3, OpenGL 4.6 through Zink),"
echo "      vkcube fullscreen for 10 minutes and the alternating-colour frame test for 10 minutes; then repo/build.sh"
