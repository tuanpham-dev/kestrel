#!/usr/bin/env bash
# Collect a device record over adb into DIR/<model>-<date>.md (DIR defaults to build/device-info).
# Usage: tools/device-info.sh [-s SERIAL] [DIR]
set -u
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/sdk}"
ADB=("$ANDROID_HOME/platform-tools/adb")
if [ "${1:-}" = "-s" ]; then ADB+=(-s "$2"); shift 2; fi
# a DIR given on the command line is relative to where the script was started
dir="$(realpath -m "${1:-$(dirname "$0")/../build/device-info}")"
cd "$(dirname "$0")/.."

sh_() { "${ADB[@]}" shell "$@" 2>/dev/null | tr -d '\r'; }
prop() { sh_ getprop "$1"; }
val() { local v; v="$("$@")"; [ -n "$v" ] && printf '%s' "$v" || printf 'not readable'; }

model="$(prop ro.product.model)"
[ -z "$model" ] && { echo "no device" >&2; exit 1; }
date="$(date +%F)"
mkdir -p "$dir"
out="$dir/${model}-${date}.md"

# root?
su_ok="no"
if sh_ 'su -c id' | grep -q 'uid=0'; then su_ok="yes"; fi
root() { [ "$su_ok" = yes ] && sh_ "su -c '$1'"; }

refresh="$(sh_ dumpsys display | grep -oE 'refreshRate=[0-9.]+' | sort -u | tr '\n' ' ')"
gpu="$(sh_ dumpsys SurfaceFlinger | grep -m1 -E 'GLES:' )"
kgsl_model="$(sh_ cat /sys/class/kgsl/kgsl-3d0/gpu_model)"
[ -z "$kgsl_model" ] && kgsl_model="$(root 'cat /sys/class/kgsl/kgsl-3d0/gpu_model')"
child="$(sh_ settings get global settings_enable_monitor_phantom_procs)"
child_cfg="$(sh_ /system/bin/device_config get activity_manager max_phantom_processes)"
autoblock="$(sh_ settings get secure auto_blocker_enabled)"
memlim="$(sh_ am memory-limiter status 2>&1 | head -20)"

{
  echo "# Device record: $model ($date)"
  echo
  echo "| Field | Value |"
  echo "|---|---|"
  echo "| Model | $model ($(prop ro.product.device)) |"
  echo "| SoC | $(val prop ro.soc.model) |"
  echo "| One UI | $(val prop ro.build.version.oneui) |"
  echo "| Android | $(prop ro.build.version.release) (API $(prop ro.build.version.sdk)) |"
  echo "| Build fingerprint | \`$(prop ro.build.fingerprint)\` |"
  echo "| Security patch | $(prop ro.build.version.security_patch) |"
  echo "| Kernel | \`$(sh_ uname -r)\` |"
  echo "| GPU | $(val echo "$kgsl_model") |"
  echo "| GLES string | ${gpu:-not readable} |"
  echo "| Refresh rates | ${refresh:-not readable} |"
  echo "| Phantom-process monitor (settings_enable_monitor_phantom_procs) | $(val echo "$child") |"
  echo "| max_phantom_processes | $(val echo "$child_cfg") |"
  echo "| Auto Blocker | $(val echo "$autoblock") |"
  echo "| Root (su) | $su_ok |"
  echo
  echo "## am memory-limiter status"
  echo '```'
  echo "${memlim:-not readable}"
  echo '```'
  if [ "$su_ok" = yes ]; then
    echo
    echo "## Kernel config (selected)"
    echo '```'
    root 'zcat /proc/config.gz' | grep -E '^(CONFIG_(NAMESPACES|USER_NS|PID_NS|NET_NS|IPC_NS|UTS_NS|CGROUPS|CGROUP_[A-Z_]+|MEMCG|DEVTMPFS[A-Z_]*|AUTOFS_FS|FHANDLE|EPOLL|SIGNALFD|TIMERFD|INOTIFY_USER|TMPFS_POSIX_ACL|TMPFS_XATTR|SECCOMP[A-Z_]*|BPF_SYSCALL|OVERLAY_FS|FUSE_FS|DRM|DRM_MSM)=|# CONFIG_(USER_NS|DEVTMPFS|AUTOFS_FS|FHANDLE|CGROUP_BPF) is not set)'
    echo '```'
  fi
  echo
  echo "User xattrs on app data: not measured here (needs an app's own data directory)."
} > "$out"
echo "$out"
