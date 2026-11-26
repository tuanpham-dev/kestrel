#!/usr/bin/env bash
# Import check for the app's native libraries (Android 12 = API 31). Usage: check-native-imports.sh [dir of .so files]
# (default app/src/main/jniLibs/arm64-v8a). Each library is resolved on its own: every DT_NEEDED must be a
# library of the NDK's API 31 stubs or of the same directory, and every undefined non-weak dynamic symbol must be
# defined by one of those NEEDED libraries. Weak ones are listed, not failed. Called by app/build-native.sh and by
# the app's gradle build (task checkNativeImports, before preBuild), so a stale or hand-copied library cannot slip in.
set -euo pipefail
cd "$(dirname "$0")/.."
NDK=${ANDROID_NDK_HOME:-$HOME/Android/sdk/ndk/30.0.16248370}
DIR=${1:-app/src/main/jniLibs/arm64-v8a}
LLVM=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
SYS=$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/31
[ -x "$LLVM/llvm-readelf" ] && [ -d "$SYS" ] || { echo "check-native-imports: no NDK at $NDK" >&2; exit 2; }
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
fail() { echo "check-native-imports: $*" >&2; exit 2; }

is_elf() { [ "$(head -c4 "$1" | tail -c3)" = ELF ]; }   # libc++.so in the stubs is a linker script

# "ndx bind name" per dynamic symbol. Ndx and the name are the last two columns (a [VARIANT_PCS] field before
# them shifts the middle ones), bind is column 5. A readelf failure stops the script.
dynsyms() {
  local out; out=$("$LLVM/llvm-readelf" --dyn-syms --wide "$1") || fail "llvm-readelf --dyn-syms failed on $1"
  awk 'NR>3 && $1 ~ /:$/ && NF >= 8 {n=$NF; sub(/@.*/, "", n); print $(NF-1), $5, n}' <<<"$out"
}
needed() {
  local out; out=$("$LLVM/llvm-readelf" -d --wide "$1") || fail "llvm-readelf -d failed on $1"
  sed -n 's/.*(NEEDED).*\[\(.*\)\]/\1/p' <<<"$out"
}
# the names a library defines, cached per file
defs_of() {
  local f=$1 c="$TMP/defs.$(basename "$1").$(dirname "$1" | tr / _)"
  [ -f "$c" ] || { dynsyms "$f" | awk '$1 != "UND" && $3 != "" {print $3}' | sort -u > "$c.tmp"; mv "$c.tmp" "$c"; }
  echo "$c"
}

bad=0; n=0
for f in "$DIR"/*.so; do
  [ -e "$f" ] || fail "no .so in $DIR"
  is_elf "$f" || continue
  n=$((n+1)); b=$(basename "$f")
  : > "$TMP/defs"
  libs=$(needed "$f")   # an assignment, so a readelf failure stops the script
  for lib in $libs; do
    if [ -f "$SYS/$lib" ] && is_elf "$SYS/$lib"; then d=$(defs_of "$SYS/$lib"); cat "$d" >> "$TMP/defs"
    elif [ -f "$DIR/$lib" ]; then d=$(defs_of "$DIR/$lib"); cat "$d" >> "$TMP/defs"
    else echo "missing at API 31: $b: needs $lib, which is neither an API 31 system library nor in $DIR" >&2; bad=1; fi
  done
  sort -u "$TMP/defs" -o "$TMP/defs"
  syms=$(dynsyms "$f")   # not a process substitution: its failure would be silent
  while read -r ndx bind name; do
    [ "$ndx" = UND ] && [ -n "$name" ] || continue
    grep -qxF -- "$name" "$TMP/defs" && continue
    if [ "$bind" = WEAK ]; then echo "weak import not in the NEEDED libraries (not an error): $b: $name"
    else echo "missing at API 31: $b: $name (not defined by its NEEDED libraries)" >&2; bad=1; fi
  done <<<"$syms"
done
[ "$n" -gt 0 ] || fail "no ELF library in $DIR"
[ "$bad" = 0 ] || { echo "import check failed: a library needs something Android 12 does not have" >&2; exit 1; }
echo "all imports exist at API 31 ($n libraries)"
