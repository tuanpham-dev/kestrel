#!/bin/sh
# Builds the Windows apps bundle: ARM64 Wine with its ARM64EC and i386 parts, FEX's ARM64EC module (x64 programs),
# Box64's Wine module (x86 programs), DXVK and VKD3D-Proton, all from the sources pinned in windows/pins.sh. Applies every patch
# in windows/patches/wine/ in order.
#
# Runs on an arm64 Debian 13 system with Wine's build dependencies, or inside the builder root of
# windows/build-in-root.sh:
#   windows/build.sh WORK OUT
# WORK keeps downloads, sources and object files, so running the same command again resumes. OUT gets
# kestrel-windows_<version>_arm64.tar.zst, which the installer unpacks to /opt/kestrel-windows:
#   wine/       Wine's bin, lib and share, with the two emulator modules in lib/wine/aarch64-windows
#   dxvk/       DXVK's and VKD3D-Proton's DLLs: x32 (i686) and x64 (the kind DXVK_X64_KIND names; with "both" also arm64x)
#   template/   a ready Windows folder, made by windows/template.sh with the staged Wine, without the files that
#               are identical to a file under wine/: template/.copies lists those (path in the folder, TAB, path
#               under wine/), and the launcher copies them from wine/ when it sets up a user's folder
#   bin/        Kestrel's helpers: the programs of guest/windows/ (kestrel-wine, the launcher, and the others)
#   share/licenses/<component>/   licence texts
#   share/      the other files of guest/windows/: desktop entries, menu, folder entry, icon,
#               kestrel-settings.reg (the registry settings the launcher keeps every Windows folder at), and
#               kestrel-gtk-theme.py (the desktop theme's look, from guest/tools/lib; bin/kestrel-wine-theme makes
#               Kestrel's Windows theme from it)
#   VERSION     <Wine version>-k<Kestrel's revision>: what Install apps compares
#   WINE_BUILD  a hash of everything that makes Wine and the template; a user's folder is brought up to date
#               (wineboot -u) only when it differs from the one the folder was made or updated with
# LLVM_MINGW_HOST picks the llvm-mingw build that runs on this machine (default: uname -m); JOBS the parallel jobs.
#
#   windows/build.sh --helpers-only OLD.tar.zst OUT
# repacks OLD with the helpers of guest/windows/ as they are now and the revision of windows/pins.sh (which must be
# above OLD's), keeping every other member exactly as OLD stores it (WINE_BUILD too): a release of the helpers alone
# needs no Wine build and costs users no update of their Windows folders. Runs anywhere (no builder root).
set -eu

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(dirname "$HERE")
. "$HERE/pins.sh"

# stage_helpers DIR: guest/windows/ into DIR/bin (programs: files without an extension, mode 755) and DIR/share
# (desktop entries, menu, folder entry, icon, registry file), and guest/tools/lib/kestrel-gtk-theme.py into DIR/share;
# anything else stops the build
stage_helpers() {
    mkdir -p "$1/bin" "$1/share"
    for f in "$REPO"/guest/windows/*; do
        [ -f "$f" ] || continue
        n=${f##*/}
        case $n in
            *.desktop|*.menu|*.directory|*.svg|*.reg|*.list) cp "$f" "$1/share/$n"; chmod 644 "$1/share/$n" ;;
            *.*) echo "guest/windows/$n: not a helper the bundle knows how to place" >&2; exit 1 ;;
            *) cp "$f" "$1/bin/$n"; chmod 755 "$1/bin/$n" ;;
        esac
    done
    # the desktop theme's look, shared with the guest tools' windows: the bundle carries its own copy, so its windows and
    # its title bars do not depend on the tools of the APK that installed it
    cp "$REPO/guest/tools/lib/kestrel-gtk-theme.py" "$1/share/kestrel-gtk-theme.py"
    chmod 644 "$1/share/kestrel-gtk-theme.py"
}
# pack DIR FILE: the bundle's tar, the same way every time
pack() {
    rm -f "$2" "$2.part"
    # shellcheck disable=SC2046
    (cd "$1" && tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -cf - $(ls)) | zstd -19 -T0 -q -o "$2.part"
    mv "$2.part" "$2"
}

if [ "${1:-}" = --helpers-only ]; then
    [ $# = 3 ] || { echo "usage: $0 --helpers-only OLD.tar.zst OUT" >&2; exit 2; }
    OLD=$(cd "$(dirname "$2")" && pwd)/$(basename "$2")
    OUT=$(mkdir -p "$3" && cd "$3" && pwd)
    export LC_ALL=C TZ=UTC
    umask 022
    TMP=$(mktemp -d)
    trap 'rm -rf "$TMP"' EXIT
    mkdir "$TMP/b"
    tar --zstd -xpf "$OLD" -C "$TMP/b"
    old_version=$(cat "$TMP/b/VERSION")
    old_rev=${old_version##*-k}
    case $old_rev in ""|*[!0-9]*) echo "$OLD: no revision in VERSION ($old_version)" >&2; exit 1 ;; esac
    [ "$KESTREL_REVISION" -gt "$old_rev" ] || {
        echo "windows/pins.sh: KESTREL_REVISION $KESTREL_REVISION is not above the old bundle's $old_rev" >&2; exit 1; }
    [ "${old_version%-k*}" = "$WINE_VERSION" ] || { echo "$OLD is Wine ${old_version%-k*}, the pins name $WINE_VERSION" >&2; exit 1; }
    VERSION=$WINE_VERSION-k$KESTREL_REVISION
    BUNDLE=kestrel-windows_${VERSION}_arm64.tar.zst
    # the old helpers out (bin/, and share/ but its licences), the current ones in
    rm -rf "$TMP/b/bin"
    find "$TMP/b/share" -mindepth 1 -maxdepth 1 ! -name licenses -exec rm -rf {} +
    stage_helpers "$TMP/b"
    echo "$VERSION" > "$TMP/b/VERSION"
    pack "$TMP/b" "$OUT/$BUNDLE"
    echo "bundle: $OUT/$BUNDLE (helpers of guest/windows/ on $old_version)"
    echo "size: $(stat -c %s "$OUT/$BUNDLE")"
    echo "unpacked: $(du -sb "$TMP/b" | cut -f1)"
    echo "wine build: $(cat "$TMP/b/WINE_BUILD")"
    echo "sha256: $(sha256sum "$OUT/$BUNDLE" | cut -d' ' -f1)"
    exit 0
fi

[ $# = 2 ] || { echo "usage: $0 WORK OUT | --helpers-only OLD.tar.zst OUT" >&2; exit 2; }
WORK=$(mkdir -p "$1" && cd "$1" && pwd)
OUT=$(mkdir -p "$2" && cd "$2" && pwd)
JOBS=${JOBS:-$(nproc)}
DL=$WORK/dl
PREFIX=/opt/kestrel-windows
VERSION=$WINE_VERSION-k$KESTREL_REVISION
BUNDLE=kestrel-windows_${VERSION}_arm64.tar.zst
umask 022
export LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=0
export CC=gcc CXX=g++
mkdir -p "$DL"

step() { echo "== $* ($(date -u +%H:%M:%S))"; }

# fetch URL SHA256 FILE: downloads FILE once; its sha256 is checked on every run.
fetch() {
    if [ ! -f "$3" ] || ! echo "$2  $3" | sha256sum -c --status -; then
        rm -f "$3"
        curl -fL --retry 3 --proto '=https' --proto-redir '=https' -o "$3.part" "$1"
        mv "$3.part" "$3"
    fi
    echo "$2  $3" | sha256sum -c --quiet -
}

# at_commit DIR URL COMMIT: DIR is a clone of URL checked out at COMMIT (for a source pinned without a tag).
at_commit() {
    [ "$(git -C "$1" rev-parse -q --verify HEAD 2>/dev/null || true)" = "$3" ] && return 0
    rm -rf "$1"
    git init -q "$1"
    git -C "$1" fetch -q --depth 1 "$2" "$3"
    git -C "$1" -c advice.detachedHead=false checkout -q FETCH_HEAD
    [ "$(git -C "$1" rev-parse HEAD)" = "$3" ] || { echo "$2: not at the pinned $3" >&2; exit 1; }
}

# licences COMPONENT DIR: the licence files at the top of DIR into share/licenses/COMPONENT.
licences() {
    for f in "$2"/LICENSE* "$2"/LICENCE* "$2"/COPYING* "$2"/COPYRIGHT* "$2"/AUTHORS; do
        [ -f "$f" ] || continue
        mkdir -p "$STAGE/share/licenses/$1"
        cp "$f" "$STAGE/share/licenses/$1/"
    done
}

# submodule_paths DIR: the paths of DIR's submodules that are checked out.
submodule_paths() {
    git -C "$1" config -f .gitmodules --get-regexp '\.path$' 2>/dev/null | while read -r _ p; do
        [ -e "$1/$p/.git" ] && echo "$p"
    done
}

step "llvm-mingw $LLVM_MINGW_VERSION"
case ${LLVM_MINGW_HOST:-$(uname -m)} in
    x86_64) LM=$LLVM_MINGW_X86_64 LM_SHA256=$LLVM_MINGW_X86_64_SHA256 ;;
    aarch64|arm64) LM=$LLVM_MINGW_AARCH64 LM_SHA256=$LLVM_MINGW_AARCH64_SHA256 ;;
    *) echo "no llvm-mingw build for ${LLVM_MINGW_HOST:-$(uname -m)}" >&2; exit 1 ;;
esac
fetch "$LLVM_MINGW_BASE/$LM.tar.xz" "$LM_SHA256" "$DL/$LM.tar.xz"
if [ ! -f "$WORK/$LM/.kestrel-unpacked" ]; then
    rm -rf "$WORK/$LM"
    tar -xJf "$DL/$LM.tar.xz" -C "$WORK"
    touch "$WORK/$LM/.kestrel-unpacked"
fi
# After the system's tools, so plain cc, ld and ar stay the system's.
PATH=$PATH:$WORK/$LM/bin
export PATH
STRIP=$WORK/$LM/bin/llvm-strip

step "Wine $WINE_VERSION sources"
fetch "$WINE_URL" "$WINE_SHA256" "$DL/wine-$WINE_VERSION.tar.xz"
WINE_SRC=$WORK/wine-$WINE_VERSION
WINE_BUILD=$WORK/wine-build
PATCHES_ID=$( (cat "$HERE"/patches/wine/*.patch 2>/dev/null || true) | sha256sum | cut -c1-16)
if [ "$(cat "$WINE_SRC/.kestrel-patches" 2>/dev/null || true)" != "$PATCHES_ID" ]; then
    rm -rf "$WINE_SRC" "$WINE_BUILD"
    tar -xJf "$DL/wine-$WINE_VERSION.tar.xz" -C "$WORK"
    for p in "$HERE"/patches/wine/*.patch; do
        [ -e "$p" ] || continue
        echo "applying $(basename "$p")"
        patch -d "$WINE_SRC" -p1 --fuzz=0 --no-backup-if-mismatch < "$p"
    done
    echo "$PATCHES_ID" > "$WINE_SRC/.kestrel-patches"
fi

step "Wine $WINE_VERSION build"
# Release flags: no debug information, no tests; build paths mapped away.
WINE_CONF="--prefix=$PREFIX/wine --enable-archs=arm64ec,aarch64,i386 --with-mingw=clang --disable-tests
 --with-wayland --with-vulkan --with-pulse --with-x --without-oss"
WINE_FLAGS="-O2 -ffile-prefix-map=$WORK/="
mkdir -p "$WINE_BUILD"
if [ ! -f "$WINE_BUILD/Makefile" ] || [ "$(cat "$WINE_BUILD/.kestrel-conf" 2>/dev/null || true)" != "$WINE_CONF $WINE_FLAGS" ]; then
    # shellcheck disable=SC2086
    (cd "$WINE_BUILD" && "$WINE_SRC/configure" $WINE_CONF CFLAGS="$WINE_FLAGS" CROSSCFLAGS="$WINE_FLAGS")
    echo "$WINE_CONF $WINE_FLAGS" > "$WINE_BUILD/.kestrel-conf"
fi
make -C "$WINE_BUILD" -j"$JOBS"

step "FEX ${FEX_COMMIT%"${FEX_COMMIT#????????????}"} (libarm64ecfex.dll)"
FEX_SRC=$WORK/fex
at_commit "$FEX_SRC" "$FEX_URL" "$FEX_COMMIT"
# Every submodule but the prebuilt test binaries.
git -C "$FEX_SRC" submodule update --init --recursive --depth 1 -- \
    $(git -C "$FEX_SRC" config -f .gitmodules --get-regexp '\.path$' | while read -r _ p; do
        case $p in *-bins) ;; *) echo "$p" ;; esac
    done)
if [ ! -f "$WORK/fex-build/build.ninja" ]; then
    cmake -S "$FEX_SRC" -B "$WORK/fex-build" -G Ninja \
        -DCMAKE_TOOLCHAIN_FILE="$FEX_SRC/Data/CMake/toolchain_mingw.cmake" -DMINGW_TRIPLE=arm64ec-w64-mingw32 \
        -DCMAKE_BUILD_TYPE=Release -DENABLE_LTO=False -DENABLE_ASSERTIONS=False -DENABLE_JEMALLOC_GLIBC_ALLOC=False \
        -DENABLE_CCACHE=False -DBUILD_TESTING=False -DBUILD_FEXCONFIG=False -DTUNE_CPU=none \
        -DCMAKE_C_FLAGS="-ffile-prefix-map=$WORK/=" -DCMAKE_CXX_FLAGS="-ffile-prefix-map=$WORK/="
fi
ninja -C "$WORK/fex-build" -j "$JOBS" arm64ecfex

step "Box64 $BOX64_VERSION (wowbox64.dll)"
bash "$REPO/tools/clone-pinned.sh" "$WORK/box64" "$BOX64_URL" "$BOX64_TAG" "$BOX64_COMMIT"
if [ ! -f "$WORK/box64-build/build.ninja" ]; then
    cmake -S "$WORK/box64" -B "$WORK/box64-build" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_COMPILER=gcc \
        -DARM_DYNAREC=ON -DWOW64=ON
fi
ninja -C "$WORK/box64-build" -j "$JOBS" wowbox64
WOWBOX64=$WORK/box64-build/wowbox64-prefix/src/wowbox64-build/wowbox64.dll

step "DXVK $DXVK_VERSION"
bash "$REPO/tools/clone-pinned.sh" "$WORK/dxvk" "$DXVK_URL" "$DXVK_TAG" "$DXVK_COMMIT"
git -C "$WORK/dxvk" submodule update --init --recursive --depth 1
case $DXVK_X64_KIND in
    both) DXVK_KINDS="win32:x32 win64:x64 arm64x:arm64x" ;;
    x86_64) DXVK_KINDS="win32:x32 win64:x64" ;;
    arm64x) DXVK_KINDS="win32:x32 arm64x:x64" ;;
    *) echo "DXVK_X64_KIND is both, x86_64 or arm64x, not $DXVK_X64_KIND" >&2; exit 1 ;;
esac
for k in $DXVK_KINDS; do
    kind=${k%:*} dir=${k#*:}
    if [ ! -f "$WORK/dxvk-build-$kind-$dir/build.ninja" ]; then
        meson setup --cross-file "$WORK/dxvk/build-$kind.txt" --buildtype release --strip -Db_ndebug=if-release \
            -Dbuild_id=false --prefix=/ --bindir="$dir" --libdir="$dir" "$WORK/dxvk-build-$kind-$dir" "$WORK/dxvk"
    fi
    ninja -C "$WORK/dxvk-build-$kind-$dir" -j "$JOBS"
done

step "VKD3D-Proton $VKD3D_VERSION"
bash "$REPO/tools/clone-pinned.sh" "$WORK/vkd3d" "$VKD3D_URL" "$VKD3D_TAG" "$VKD3D_COMMIT"
git -C "$WORK/vkd3d" submodule update --init --recursive --depth 1
VKD3D_KINDS="win32:x32 arm64x:x64"
for k in $VKD3D_KINDS; do
    kind=${k%:*} dir=${k#*:}
    if [ ! -f "$WORK/vkd3d-build-$kind/build.ninja" ]; then
        meson setup --cross-file "$WORK/vkd3d/build-$kind.txt" --buildtype release --strip \
            "$WORK/vkd3d-build-$kind" "$WORK/vkd3d"
    fi
    ninja -C "$WORK/vkd3d-build-$kind" -j "$JOBS"
done

step "staging"
STAGE=$WORK/stage
rm -rf "$STAGE" "$WORK/stage-wine"
mkdir -p "$STAGE"
make -C "$WINE_BUILD" install-lib DESTDIR="$WORK/stage-wine" > /dev/null
mv "$WORK/stage-wine$PREFIX/wine" "$STAGE/wine"
rm -rf "$WORK/stage-wine"
cp "$WORK/fex-build/Bin/libarm64ecfex.dll" "$WOWBOX64" "$STAGE/wine/lib/wine/aarch64-windows/"
for k in $DXVK_KINDS; do
    kind=${k%:*} dir=${k#*:}
    DESTDIR=$STAGE/dxvk meson install -C "$WORK/dxvk-build-$kind-$dir" --no-rebuild --skip-subprojects --quiet
    find "$STAGE/dxvk/$dir" -type f ! -name '*.dll' -delete
done
# d3d12.dll and d3d12core.dll, beside DXVK's
for k in $VKD3D_KINDS; do
    kind=${k%:*} dir=${k#*:}
    cp "$WORK/vkd3d-build-$kind/libs/d3d12/d3d12.dll" "$WORK/vkd3d-build-$kind/libs/d3d12core/d3d12core.dll" "$STAGE/dxvk/$dir/"
done
# Run-time only: no headers, import or static libraries.
rm -rf "$STAGE/wine/include"
find "$STAGE" -name '*.a' -delete
# Every ELF and PE file stripped, before the template is made, so the copies Wine puts there are stripped too.
python3 -I - "$STAGE" <<'EOF' | xargs -0 -r "$STRIP" --strip-all
import os, struct, sys
for top, dirs, files in os.walk(sys.argv[1]):
    dirs.sort()
    for name in sorted(files):
        path = os.path.join(top, name)
        if os.path.islink(path):
            continue
        with open(path, 'rb') as f:
            head = f.read(64)
            ok = head[:4] == b'\x7fELF'
            if not ok and head[:2] == b'MZ' and len(head) == 64:
                f.seek(struct.unpack_from('<I', head, 60)[0])
                ok = f.read(4) == b'PE\0\0'
        if ok:
            sys.stdout.write(path + '\0')
EOF

licences wine "$WINE_SRC"
licences fex "$FEX_SRC"
for p in $(submodule_paths "$FEX_SRC"); do licences "fex/$p" "$FEX_SRC/$p"; done
licences box64 "$WORK/box64"
licences dxvk "$WORK/dxvk"
for p in $(submodule_paths "$WORK/dxvk"); do licences "dxvk/$p" "$WORK/dxvk/$p"; done
licences vkd3d-proton "$WORK/vkd3d"
for p in $(submodule_paths "$WORK/vkd3d"); do licences "vkd3d-proton/$p" "$WORK/vkd3d/$p"; done
licences llvm-mingw "$WORK/$LM"
# (FEX's, DXVK's and VKD3D-Proton's modules link the mingw-w64 run-time statically: its notices go with them; the same file for every target)
cp "$WORK/$LM/aarch64-w64-mingw32/share/mingw32/COPYING.MinGW-w64-runtime.txt" "$STAGE/share/licenses/llvm-mingw/"
echo "$VERSION" > "$STAGE/VERSION"
# The pins (but not Kestrel's revision), the patches and the template recipe: what makes Wine and the template.
( grep -E '^[A-Z0-9_]+=' "$HERE/pins.sh" | grep -v '^KESTREL_REVISION='
  cat "$HERE"/patches/wine/*.patch 2>/dev/null || true
  cat "$HERE/template.sh" ) | sha256sum | cut -c1-16 > "$STAGE/WINE_BUILD"
stage_helpers "$STAGE"

step "template"
sh "$HERE/template.sh" "$STAGE/wine" "$STAGE/template"
# Stored once: a template file with the size and sha256 of a file under wine/ (the first in sorted path order) is
# left out and listed in template/.copies instead. Links and every other file stay.
python3 -I - "$STAGE" <<'PY'
import hashlib, os, sys
stage = sys.argv[1]
def files(top):
    out = []
    for d, dirs, names in os.walk(top):
        for n in names:
            p = os.path.join(d, n)
            if not os.path.islink(p) and os.path.isfile(p):
                out.append(os.path.relpath(p, top))
    return sorted(out)
def digest(p):
    h = hashlib.sha256()
    with open(p, 'rb') as f:
        for b in iter(lambda: f.read(1 << 20), b''):
            h.update(b)
    return h.hexdigest()
wine, tmpl = os.path.join(stage, 'wine'), os.path.join(stage, 'template')
tfiles = files(tmpl)
sizes = {os.path.getsize(os.path.join(tmpl, p)) for p in tfiles}
known = {}
for p in files(wine):
    full = os.path.join(wine, p)
    size = os.path.getsize(full)
    if size in sizes:
        known.setdefault((size, digest(full)), p)
lines, saved = [], 0
for p in tfiles:
    full = os.path.join(tmpl, p)
    size = os.path.getsize(full)
    src = known.get((size, digest(full)))
    if src is None:
        continue
    if any(c in p + src for c in '\t\n'):
        sys.exit('template: a name with a tab or line break: ' + p)
    os.unlink(full)
    lines.append(p + '\t' + src + '\n')
    saved += size
with open(os.path.join(tmpl, '.copies'), 'w') as f:
    f.writelines(lines)
print('template: %d of %d files listed in .copies (%d bytes)' % (len(lines), len(tfiles), saved))
PY
# Real files only: the launcher copies, and no link of any kind into wine/ may reach a user's folder.
if [ -n "$(find "$STAGE" -type f -links +1 | head -n 1)" ]; then
    echo "hard links in the staged tree:" >&2; find "$STAGE" -type f -links +1 >&2; exit 1
fi

step "packing $BUNDLE"
pack "$STAGE" "$OUT/$BUNDLE"
echo "bundle: $OUT/$BUNDLE"
echo "size: $(stat -c %s "$OUT/$BUNDLE")"
echo "unpacked: $(du -sb "$STAGE" | cut -f1)"
echo "wine build: $(cat "$STAGE/WINE_BUILD")"
echo "sha256: $(sha256sum "$OUT/$BUNDLE" | cut -d' ' -f1)"
