#!/usr/bin/env bash
# Host toolchain check for Kestrel. Prints each tool's version; exits non-zero if any is missing.
#   tools/doctor.sh            what building the app needs (app/build-native.sh, gradle assembleDebug)
#   tools/doctor.sh --device   also what the device tests and the image builds need (a connected device, mmdebstrap, qemu)
set -u
DEVICE=0
case "${1:-}" in --device) DEVICE=1 ;; '') ;; *) echo "usage: $0 [--device]" >&2; exit 2 ;; esac

# The locations come from the environment, as the build reads them (README, Build from source): JAVA_HOME (else java on
# PATH), ANDROID_HOME, ANDROID_NDK_HOME (else the newest NDK 30 under $ANDROID_HOME/ndk); gradle from PATH.
ANDROID_HOME="${ANDROID_HOME:-}"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
NDK_DIR="${ANDROID_NDK_HOME:-$(ls -d "${ANDROID_HOME:-/nonexistent}"/ndk/30.* 2>/dev/null | sort -V | tail -1)}"
missing=0

check() { # name, command that prints a version
  local name="$1"; shift
  local out
  # the command's own exit status counts (a missing program prints an error line, which is not a version)
  if out="$("$@" 2>&1)" && out="${out%%$'\n'*}" && [ -n "$out" ]; then
    printf '%-26s %s\n' "$name" "$out"
  else
    printf '%-26s MISSING\n' "$name"; missing=1
  fi
}

check "jdk 21 (JAVA_HOME)"       bash -c "'$JAVA' -version 2>&1 | head -1 | grep -E '\"21[.\"]'"
check "ANDROID_HOME"             bash -c "test -n '$ANDROID_HOME' && test -d '$ANDROID_HOME' && echo '$ANDROID_HOME'"
check "adb"                      "$ANDROID_HOME/platform-tools/adb" version
check "sdkmanager"               bash -c "JAVA_HOME='${JAVA_HOME:-}' '$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager' --version"
# the build's NDK is r30 (app/build.gradle.kts ndkVersion); ANDROID_NDK_HOME points the native build at it
check "ndk 30 (ANDROID_NDK_HOME)" bash -c "test -n '$NDK_DIR' && grep -E '^Pkg.Revision *= *30\.' '$NDK_DIR/source.properties'"
check "gradle (9.9)"             bash -c "gradle --version 2>/dev/null | grep -E '^Gradle 9\.9'"
check "rustc"                    rustc --version
check "cargo-ndk"                cargo ndk --version
check "rust aarch64-linux-android"     bash -c "rustup target list --installed | grep -x aarch64-linux-android"
check "rust aarch64-unknown-linux-gnu" bash -c "rustup target list --installed | grep -x aarch64-unknown-linux-gnu"
check "aarch64-linux-gnu-gcc"    aarch64-linux-gnu-gcc --version
check "cmake"                    cmake --version
check "meson"                    meson --version
check "ninja"                    ninja --version
# libxkbcommon's parser (tools/build-xkbcommon.sh) needs bison 3.6 or newer
check "bison (>= 3.6)"           bash -c "v=\$(bison --version | head -1 | grep -o '[0-9][0-9.]*\$'); [ \"\$(printf '%s\\n3.6\\n' \"\$v\" | sort -V | head -1)\" = 3.6 ] && echo \"bison \$v\""
check "wayland-scanner"          wayland-scanner --version
check "dpkg-deb"                 dpkg-deb --version
check "curl"                     curl --version
check "git"                      git --version
check "make"                     make --version
check "zstd"                     zstd --version

if [ $DEVICE = 1 ]; then
  check "mmdebstrap"             mmdebstrap --version
  check "qemu-aarch64-static"    qemu-aarch64-static --version
  check "arm64 binfmt"           bash -c "test -e /proc/sys/fs/binfmt_misc/qemu-aarch64 && echo registered"
  devices="$("$ANDROID_HOME/platform-tools/adb" devices 2>/dev/null | awk 'NR>1 && $2=="device"{print $1}')"
  if [ -n "$devices" ]; then
    printf '%-26s %s\n' "adb devices" "$(echo $devices)"
  else
    printf '%-26s NONE CONNECTED\n' "adb devices"; missing=1
  fi
fi

exit $missing
