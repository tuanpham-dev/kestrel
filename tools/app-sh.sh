#!/usr/bin/env bash
# Runs a shell command as the Kestrel app's user (debug builds only, through `run-as`), with
# KESTREL_LIB (nativeLibraryDir) and KESTREL_FILES (files dir) set. The SELinux domain is
# run-as's, not the app's: use this for files and processes, not for policy tests.
#   tools/app-sh.sh 'command'
set -euo pipefail
A=${ANDROID_HOME:-$HOME/Android/sdk}/platform-tools/adb
PKG=${KESTREL_PKG:-app.kestrel.linux}
LIB=$($A shell dumpsys package "$PKG" | awk '/legacyNativeLibraryDir=/ {sub(/.*legacyNativeLibraryDir=/, ""); print; exit}' | tr -d '\r')/arm64
FILES=/data/user/0/$PKG/files
# the script travels base64-encoded so no quoting survives two shells
B64=$(printf 'export KESTREL_LIB=%s KESTREL_FILES=%s\nmkdir -p %s; cd %s\n%s\n' "$LIB" "$FILES" "$FILES" "$FILES" "$1" | base64 -w0)
$A shell "echo $B64 | base64 -d | run-as $PKG sh"
