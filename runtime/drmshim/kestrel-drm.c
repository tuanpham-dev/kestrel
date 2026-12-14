// libkestrel-drm.so: root mode's stand-in for the trap runtime's DRM_IOCTL_VERSION answer
// The guest's render node is the KGSL device (or, for video only, the dma-heap device), which knows no DRM ioctl; KWin, Mesa's
// loader and Chromium ask it for a version. KGSL answers as "kgsl" (Mesa's loader then uses
// zink; Turnip's msm probe skips any name but "msm"), as Burrow does in the trap backend.
// Preloaded in root mode only (/etc/kestrel/environment.root).
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stdarg.h>
#include <string.h>
#include <sys/stat.h>

#define DRM_IOCTL_VERSION 0xc0406400ul

struct drm_version {
    int major, minor, patchlevel;
    size_t name_length; char *name;
    size_t date_length; char *date;
    size_t desc_length; char *desc;
};

// 1 for the KGSL node, 2 for the dma-heap device that stands as the video entry's render node
// (kestrel-run's va_bindings: Venus and software sessions, which have no KGSL node), else 0
static int node_kind(int fd) {
    static dev_t kgsl, heap;
    static int known;
    struct stat a, b;
    if (!known) {
        if (stat("/dev/kgsl-3d0", &b) == 0) kgsl = b.st_rdev;
        if (stat("/dev/dma_heap/system", &b) == 0) heap = b.st_rdev;
        known = 1;
    }
    if ((!kgsl && !heap) || fstat(fd, &a) || !S_ISCHR(a.st_mode)) return 0;
    return kgsl && a.st_rdev == kgsl ? 1 : heap && a.st_rdev == heap ? 2 : 0;
}

int ioctl(int fd, unsigned long request, ...) {
    static int (*real)(int, unsigned long, ...);
    if (!real) real = (int (*)(int, unsigned long, ...))dlsym(RTLD_NEXT, "ioctl");
    va_list ap;
    va_start(ap, request);
    void *arg = va_arg(ap, void *);
    va_end(ap);
    int r = real(fd, request, arg);
    if (r != -1 || request != DRM_IOCTL_VERSION || (errno != ENOTTY && errno != EINVAL) || !arg) return r;
    int kind = node_kind(fd);
    if (!kind) return r;
    struct drm_version *v = arg;
    static const char *const kgsl[] = { "kgsl", "20260101", "Qualcomm KGSL (Kestrel root mode)" };
    static const char *const heap[] = { "kestrel-va", "20260101", "Kestrel video entry (root mode)" };
    const char *const *strings = kind == 2 ? heap : kgsl;
    size_t *lengths[] = { &v->name_length, &v->date_length, &v->desc_length };
    char *buffers[] = { v->name, v->date, v->desc };
    v->major = 1, v->minor = 0, v->patchlevel = 0;
    for (int i = 0; i < 3; i++) {
        size_t length = strlen(strings[i]);
        if (buffers[i]) memcpy(buffers[i], strings[i], *lengths[i] < length ? *lengths[i] : length);
        *lengths[i] = length;
    }
    errno = 0;
    return 0;
}
