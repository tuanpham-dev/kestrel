#!/system/bin/sh
# Root-mode feasibility on a rooted device. Run as root (su). Prints one line per check.
# Usage (from host): adb push tests/runtime/root-probe.sh /data/local/tmp/ && adb shell su -c 'sh /data/local/tmp/root-probe.sh <rootfs>'
ROOTFS="$1"
y() { echo "YES  $1"; }
n() { echo "NO   $1${2:+: $2}"; }
chk() { name="$1"; shift; if out=$("$@" 2>&1); then y "$name"; else n "$name" "$(echo "$out" | tail -1)"; fi; }

cfg() { zcat /proc/config.gz 2>/dev/null | grep -q "^$1=y"; }
for c in CONFIG_NAMESPACES CONFIG_PID_NS CONFIG_IPC_NS CONFIG_UTS_NS CONFIG_NET_NS CONFIG_USER_NS \
         CONFIG_CGROUPS CONFIG_MEMCG CONFIG_CGROUP_BPF CONFIG_DEVTMPFS CONFIG_FHANDLE CONFIG_AUTOFS_FS \
         CONFIG_TMPFS_POSIX_ACL CONFIG_TMPFS_XATTR CONFIG_SECCOMP_FILTER CONFIG_BPF_SYSCALL CONFIG_OVERLAY_FS; do
  if cfg $c; then y "$c"; else n "$c"; fi
done
grep -q cgroup2 /proc/filesystems && y "cgroup2 filesystem" || n "cgroup2 filesystem"
mount | grep -q 'type cgroup2' && y "cgroup2 mounted ($(mount | grep 'type cgroup2' | awk '{print $3}' | head -1))" || n "cgroup2 mounted"

if [ -n "$ROOTFS" ] && [ -x "$ROOTFS/bin/sh" ]; then
  chk "unshare mount+pid+uts+ipc then chroot" unshare --mount --pid --uts --ipc --fork chroot "$ROOTFS" /bin/sh -c 'echo inside; hostname kestrel-test'
  chk "private remount with suid inside a mount namespace" unshare --mount sh -c "mount --make-rprivate / && mount -o remount,suid \$(df $ROOTFS | tail -1 | awk '{print \$6}') && mount | grep \" \$(df $ROOTFS | tail -1 | awk '{print \$6}') \" | grep -vq nosuid"
fi

# DRM / display for the Linux-only option (read-only checks; nothing is modified)
ls /dev/dri/ 2>/dev/null | tr '\n' ' ' | grep -q card && y "DRM card node(s): $(ls /dev/dri | tr '\n' ' ')" || n "DRM card node"
for f in /sys/class/drm/card*/device/driver; do [ -e "$f" ] && echo "INFO $f -> $(readlink $f)"; done
echo "INFO kernel $(uname -r)"
echo "INFO SELinux $(getenforce)"
