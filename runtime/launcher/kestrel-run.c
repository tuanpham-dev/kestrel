// kestrel-run: starts a guest program in a Kestrel Linux root filesystem.
//
//   kestrel-run --backend trap|root --rootfs DIR --state DIR [options] -- PROGRAM [ARG]...
//
// Options:
//   --bind HOST[:GUEST]   extra binding (repeatable)
//   --bind-ro HOST[:GUEST] binding the guest cannot write (repeatable): writes, creates, renames and unlinks
//                         below it fail with EROFS; a missing target directory in the rootfs is created
//   --bind-list HOST:GUEST  GUEST's listing alone comes from HOST; the paths below it stay (trap backend)
//   --bind-ro-guest HOST[:GUEST]  the same, and the symlinks below it are guest paths, as in the rootfs
//                         (repeatable): for Kestrel's tools and catalog, whose links name each other.
//                         With --bind-ro the host kernel resolves them (the trap backend; root mode
//                         is the same either way)
//   --run DIR             host directory bound at /run/kestrel, the session's XDG_RUNTIME_DIR (Wayland, allocator, PipeWire, D-Bus sockets)
//   --gpu                 present the KGSL GPU as a DRM render node (/dev/dri/renderD128) for Mesa
//   --stats FILE          Burrow trap statistics file
//   --dns PORT            send guest DNS (127.0.0.53) to 127.0.0.1:PORT
//   --workdir DIR         guest working directory
//   --pads DIR            root mode: the app's game controllers (pads.c); the trap backend has them as bindings
//
// --state is a writable host directory owned by the app, outside the rootfs and not in the cache
// directory (Android may clear that): shm, the fake render node tree, the path cache counter.
// trap backend: execs Burrow (libburrow.so, next to this binary in the app's native library
// directory) with the standard bindings. root backend (rooted devices with Magisk): see
// root.c, included below; the same binary is the root stage that su runs and the converter
// between the two backends' file ownership.
// Ships as libkestrel_run.so so Android lets the app execute it.
#define _GNU_SOURCE
#include <errno.h>
#include <stdarg.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>

#define MAXARGS 256

static const char *argv_out[MAXARGS];
static int nout;

static void add(const char *s) {
    if (nout >= MAXARGS - 1) { fprintf(stderr, "kestrel-run: too many arguments\n"); exit(2); }
    argv_out[nout++] = s;
}

static char *fmt(const char *f, ...) {
    char *s;
    va_list ap;
    va_start(ap, f);
    if (vasprintf(&s, f, ap) < 0) { perror("kestrel-run"); exit(1); }
    va_end(ap);
    return s;
}

static int mkdirs(const char *path) {
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof tmp, "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p != '/') continue;
        *p = 0;
        if (mkdir(tmp, 0700) && errno != EEXIST) return -1;
        *p = '/';
    }
    return mkdir(tmp, 0700) && errno != EEXIST ? -1 : 0;
}

static int write_file(const char *path, const char *content) {
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    ssize_t n = write(fd, content, strlen(content));
    close(fd);
    return n == (ssize_t)strlen(content) ? 0 : -1;
}

// The fake DRM render node tree DroidNux uses (container/.../Burrow.kt): the KGSL device bound
// as renderD128 and renderD<minor>, and /sys/dev/char/<maj>:<min> describing it. Burrow answers
// DRM_IOCTL_VERSION on it; Mesa's loader then finds a render node for Zink and GBM.
static void gpu_bindings(const char *state) {
    struct stat st;
    if (stat("/dev/kgsl-3d0", &st)) { fprintf(stderr, "kestrel-run: no /dev/kgsl-3d0, GPU not bound\n"); return; }
    unsigned maj = major(st.st_rdev), min = minor(st.st_rdev);
    char *dri = fmt("%s/gpu-node/dri", state);
    char *sysd = fmt("%s/gpu-node/sys/%u:%u/device", state, maj, min);
    char *drm = fmt("%s/drm/renderD128", sysd);
    if (mkdirs(dri) || mkdirs(drm)) { perror("kestrel-run: gpu-node"); exit(1); }
    write_file(fmt("%s/renderD128", dri), "");
    write_file(fmt("%s/renderD%u", dri, min), "");
    write_file(fmt("%s/dev", drm), fmt("%u:%u\n", maj, min));
    write_file(fmt("%s/uevent", sysd),
               "DRIVER=kgsl-3d0\nMODALIAS=platform:kgsl-3d0\nOF_FULLNAME=/soc/qcom,kgsl-3d0\n"
               "OF_COMPATIBLE_0=qcom,kgsl-3d0\nOF_COMPATIBLE_N=1\n");
    unlink(fmt("%s/subsystem", sysd)); symlink("/sys/bus/platform", fmt("%s/subsystem", sysd));
    unlink(fmt("%s/driver", sysd)); symlink("/sys/bus/platform/drivers/msm_drm", fmt("%s/driver", sysd));
    add("-b"); add(fmt("%s:/dev/dri", dri));
    add("-b"); add("/dev/kgsl-3d0:/dev/dri/renderD128");
    add("-b"); add(fmt("/dev/kgsl-3d0:/dev/dri/renderD%u", min));
    add("-b"); add(fmt("%s/gpu-node/sys:/sys/dev/char", state));
}

// The video entry node of Venus sessions (--va; never software or root mode in this beta): the host's
// dma-heap device stands as /dev/dri/renderD128, with a /sys/dev/char entry that makes it a DRM render
// node to libdrm and libva. Burrow (the trap) and libkestrel-root (root mode) answer DRM_IOCTL_VERSION
// on it as "kestrel-va", and Burrow opens it read-only (an app may not open the heap read-write);
// nothing else about it is a GPU. libva then initializes Kestrel's VA driver, which needs no node
// beyond that. Same tree shape as gpu_bindings(), under state/va-node.
static void va_bindings(const char *state) {
    struct stat st;
    if (stat("/dev/dma_heap/system", &st) || !S_ISCHR(st.st_mode)) { fprintf(stderr, "kestrel-run: no /dev/dma_heap/system, video entry node not bound\n"); return; }
    unsigned maj = major(st.st_rdev), min = minor(st.st_rdev);
    char *dri = fmt("%s/va-node/dri", state);
    char *sysd = fmt("%s/va-node/sys/%u:%u/device", state, maj, min);
    char *drm = fmt("%s/drm/renderD128", sysd);
    if (mkdirs(dri) || mkdirs(drm)) { fprintf(stderr, "kestrel-run: video entry node not bound (%s)\n", strerror(errno)); return; }
    write_file(fmt("%s/renderD128", dri), "");
    write_file(fmt("%s/renderD%u", dri, min), ""); // libdrm types a node by the name renderD<minor>
    write_file(fmt("%s/dev", drm), fmt("%u:%u\n", maj, min));
    write_file(fmt("%s/uevent", sysd), "DRIVER=kestrel-va\n");
    add("-b"); add(fmt("%s:/dev/dri", dri));
    add("-b"); add("/dev/dma_heap/system:/dev/dri/renderD128");
    add("-b"); add(fmt("/dev/dma_heap/system:/dev/dri/renderD%u", min));
    add("-b"); add(fmt("%s/va-node/sys:/sys/dev/char", state));
}

// Makes the directory @guest (a guest path) inside @rootfs when it is missing, never through a symlink.
static void make_target(const char *rootfs, const char *guest) {
    char path[PATH_MAX];
    int n = snprintf(path, sizeof path, "%s", rootfs);
    for (const char *p = guest; *p && n < (int)sizeof path - 1; ) {
        while (*p == '/') p++;
        if (!*p) break;
        path[n++] = '/';
        while (*p && *p != '/' && n < (int)sizeof path - 1) path[n++] = *p++;
        path[n] = 0;
        struct stat st;
        if (lstat(path, &st) == 0) {
            if (S_ISLNK(st.st_mode) || !S_ISDIR(st.st_mode)) return;
        } else if (mkdir(path, 0755) && errno != EEXIST) {
            fprintf(stderr, "kestrel-run: %s: %s\n", path, strerror(errno));
            return;
        }
    }
}

#include "root.c"

static void usage(void) {
    fprintf(stderr, "usage: kestrel-run --backend trap|root --rootfs DIR --state DIR [--bind H[:G]]... [--bind-ro H[:G]]... [--bind-list H:G]... [--bind-ro-guest H[:G]]... [--run DIR] "
                    "[--gpu] [--va] [--stats FILE] [--dns PORT] [--workdir DIR] [--pads DIR] -- PROGRAM [ARG]...\n");
    exit(2);
}

int main(int argc, char **argv) {
    if (argc > 1 && !strcmp(argv[1], "--root-stage")) return root_stage(argc, argv);
    if (argc > 1 && !strcmp(argv[1], "--convert")) return convert_main(argc, argv);
    if (argc > 1 && !strcmp(argv[1], "--kill-guest")) return kill_guest_main(argc, argv);
    const char *backend = NULL, *rootfs = NULL, *state = NULL, *run = NULL, *stats = NULL, *dns = NULL, *workdir = NULL;
    const char *binds[64], *robinds[64], *wbinds[64], *lists[8]; int nbinds = 0, nro = 0, nw = 0, nlist = 0, gpu = 0, va = 0, i;
    for (i = 1; i < argc; i++) {
        const char *a = argv[i];
        if (!strcmp(a, "--")) { i++; break; }
        if (!strcmp(a, "--gpu")) { gpu = 1; continue; }
        if (!strcmp(a, "--va")) { va = 1; continue; }
        if (i + 1 >= argc) usage();
        if (!strcmp(a, "--backend")) backend = argv[++i];
        else if (!strcmp(a, "--rootfs")) rootfs = argv[++i];
        else if (!strcmp(a, "--state")) state = argv[++i];
        else if (!strcmp(a, "--run")) run = argv[++i];
        else if (!strcmp(a, "--stats")) stats = argv[++i];
        else if (!strcmp(a, "--dns")) dns = argv[++i];
        else if (!strcmp(a, "--workdir")) workdir = argv[++i];
        else if (!strcmp(a, "--pads")) ++i; // root mode's; here they are bindings
        else if (!strcmp(a, "--bind")) {
            if (nbinds >= 64) { fprintf(stderr, "kestrel-run: more than 64 --bind\n"); return 2; }
            binds[nbinds++] = argv[++i];
        }
        else if (!strcmp(a, "--bind-ro")) {
            if (nro >= 64) { fprintf(stderr, "kestrel-run: more than 64 --bind-ro\n"); return 2; }
            robinds[nro++] = argv[++i];
        }
        else if (!strcmp(a, "--bind-list")) {
            if (nlist >= 8) { fprintf(stderr, "kestrel-run: more than 8 --bind-list\n"); return 2; }
            lists[nlist++] = argv[++i];
        }
        else if (!strcmp(a, "--bind-ro-guest")) {
            if (nw >= 64) { fprintf(stderr, "kestrel-run: more than 64 --bind-ro-guest\n"); return 2; }
            wbinds[nw++] = argv[++i];
        }
        else usage();
    }
    if (!backend || !rootfs || !state || i >= argc) usage();
    if (!strcmp(backend, "root")) return root_launch(argc, argv);
    if (strcmp(backend, "trap")) usage();

    // Burrow lives next to this binary in the native library directory.
    char self[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", self, sizeof self - 1);
    if (n < 0) { perror("kestrel-run: /proc/self/exe"); return 1; }
    self[n] = 0;
    char *slash = strrchr(self, '/');
    *slash = 0;
    char *burrow = fmt("%s/libburrow.so", self);

    char *shm = fmt("%s/shm", state);
    if (mkdirs(shm)) { perror("kestrel-run: shm"); return 1; }

    add(burrow);
    add("-r"); add(rootfs);
    add("-g"); add(fmt("%s/pathgen", state)); /* path cache counter, out of the guest's reach */
    add("-b"); add("/dev");
    add("-b"); add(fmt("%s:/dev/shm", shm));   // Android has no /dev/shm; Firefox aborts without it
    add("-b"); add("/proc");
    add("-b"); add("/sys");
    // -L: its links are guest paths, so a relative one that climbs out of a bind mount of a folder
    // inside it resolves as the guest sees it (Flatpak's xdg-run/wayland-0 -> ../../flatpak/wayland-0)
    if (run) { add("-L"); add(fmt("%s:/run/kestrel", run)); }
    if (gpu) gpu_bindings(state);
    else if (va) va_bindings(state);
    for (int b = 0; b < nbinds; b++) { add("-b"); add(binds[b]); }
    for (int b = 0; b < nro; b++) {
        // the mount point: the guest lists it in its directory, and Burrow's binding needs no more
        const char *g = strchr(robinds[b], ':');
        if (g) make_target(rootfs, g + 1);
        add("-B"); add(robinds[b]);
    }
    for (int b = 0; b < nw; b++) {
        const char *g = strchr(wbinds[b], ':');
        if (g) make_target(rootfs, g + 1);
        add("-W"); add(wbinds[b]);
    }
    for (int b = 0; b < nlist; b++) { add("-D"); add(lists[b]); }
    if (stats) { add("-s"); add(stats); }
    if (dns) { add("-d"); add(dns); }
    if (workdir) { add("-w"); add(workdir); }
    add("--");
    for (; i < argc; i++) add(argv[i]);
    argv_out[nout] = NULL;
    execv(burrow, (char *const *)argv_out);
    fprintf(stderr, "kestrel-run: exec %s: %s\n", burrow, strerror(errno));
    return 1;
}
