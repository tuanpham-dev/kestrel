// Root backend, for rooted devices with Magisk. Included by kestrel-run.c.
//
// kestrel-run --backend root ...   (as the app)
//   Runs this binary again through `su` as `--root-stage` with the same options, in the SELinux
//   domain kestrel_guest at the app's own MLS level (Kestrel's Magisk module adds the domain):
//   the guest's memfds and pipes can then be passed to the app (the compositor), and files it
//   creates keep the app's level. Our stdin to su is a control pipe: SIGTERM/SIGINT/SIGHUP here
//   write 't' (an ordered stop), a second one 'k' (kill now); its end-of-file stops the guest too.
//   (su passes only stdin, stdout and stderr: programs that need more descriptors, such as
//   Xwayland's, stay on the trap backend.)
//
// kestrel-run --root-stage ...     (as root, from su)
//   Private mount and UTS namespaces (the tablet's kernel has no PID, user or IPC namespaces);
//   the rootfs bound onto itself without nosuid; a tmpfs /dev with only the nodes a guest needs;
//   real /proc and a read-only /sys; a fresh tmpfs /run with the session's run directory at
//   /run/kestrel; a DNS relay
//   from 127.0.0.53:53 to the app's DNS proxy; the app's game controllers as uinput devices (pads.c); the guest's time zone from the run directory;
//   then the program, chrooted, in its own cgroup (so the whole guest can be killed: there is no
//   PID namespace to do that), in Android's top-app cpuset, with a seccomp filter refusing
//   kill(-1) (which would reach every Android process). No other system call is trapped.
//
// kestrel-run --kill-guest ROOTFS   (as root)
//   Kills every guest of every root stage (their cgroups, then any process still rooted in
//   ROOTFS): before a session starts, after a stop that timed out, before a conversion.
//
// kestrel-run --convert to-root|to-app ROOTFS UID GID [DESKTOP_UID]   (as root)
//   File ownership between the backends. The trap backend keeps owners in the xattr
//   user.kestrel.own on files the app owns, and fakes hard links as proot link2symlink chains
//   (symlinks to host paths, which a chroot cannot follow). to-root: real owners and modes from
//   the records (files without one are root's), chains turned into real hard links. to-app:
//   everything given back to the app (UID:GID), each file with a record of its owner.
//   In root mode the desktop user is the app's own uid (DESKTOP_UID, 70000, in the trap
//   backend): the session's runtime directory, its sockets and the compositor are the app's.
//   Its files, /etc/passwd and /etc/group entry are mapped both ways; root mode also gets
//   Android's network groups, sudo for the desktop user and new users above Android's ids.
//   The rootfs's /.kestrel-backend says where it stands (root, or a conversion under way):
//   an interrupted conversion is resumed by running it again, and a finished one is not redone.
//
// kestrel-run --convert renumber ROOTFS FROM TO   (the app, trap format)
//   A restored backup made in root mode names the desktop user by that device's app uid: its
//   records and account become TO again.
static void usage(void);
#include <ctype.h>
#include <dirent.h>
#include <ftw.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/capability.h>
#include <linux/seccomp.h>
#include <netinet/in.h>
#include <arpa/inet.h>
#include <poll.h>
#include <sched.h>
#include <signal.h>
#include <stddef.h>
#include <sys/mount.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <time.h>

#define CGROOT "/sys/fs/cgroup/kestrel"

// -- launch (app side) ---------------------------------------------------------------------

static void prctl_pdeath(void) { prctl(PR_SET_PDEATHSIG, SIGKILL); }

static volatile sig_atomic_t stop_requests;
static void on_stop(int sig) { (void)sig; stop_requests++; }

// 'arg' quoted for sh -c
static char *shq(const char *a) {
    size_t n = 3;
    for (const char *p = a; *p; p++) n += *p == '\'' ? 4 : 1;
    char *q = malloc(n), *o = q;
    *o++ = '\'';
    for (const char *p = a; *p; p++) {
        if (*p == '\'') { memcpy(o, "'\\''", 4); o += 4; } else *o++ = *p;
    }
    *o++ = '\''; *o = 0;
    return q;
}

static int read_text(const char *path, char *out, size_t size) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = read(fd, out, size - 1);
    close(fd);
    if (n < 0) return -1;
    out[n] = 0;
    out[strcspn(out, "\n")] = 0;
    return 0;
}

// The app's SELinux context with its domain replaced by kestrel_guest (same level).
static char *guest_context(void) {
    char cur[256];
    if (read_text("/proc/self/attr/current", cur, sizeof cur)) return NULL;
    // u:r:DOMAIN:LEVEL
    char *a = strchr(cur, ':'), *b = a ? strchr(a + 1, ':') : NULL, *c = b ? strchr(b + 1, ':') : NULL;
    if (!c) return NULL;
    return fmt("u:r:kestrel_guest%s", c);
}

static int root_launch(int argc, char **argv) {
    char self[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", self, sizeof self - 1);
    if (n < 0) { perror("kestrel-run: /proc/self/exe"); return 1; }
    self[n] = 0;
    char *ctx = guest_context();
    if (!ctx) { fprintf(stderr, "kestrel-run: cannot read the app's SELinux context\n"); return 1; }
    // the same options for the root stage, quoted into one command line for su
    size_t len = strlen(self) + 64;
    for (int i = 1; i < argc; i++) len += strlen(argv[i]) * 4 + 3;
    char *cmd = malloc(len);
    char *o = cmd + sprintf(cmd, "exec %s --root-stage", shq(self));
    int prog = 0;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "--")) prog = 1;
        if (!prog && !strcmp(argv[i], "--backend")) { i++; continue; }
        o += sprintf(o, " %s", shq(argv[i]));
    }
    int ctl[2];
    if (pipe(ctl)) { perror("kestrel-run: pipe"); return 1; }
    struct sigaction sa = {0};
    sa.sa_handler = on_stop;
    sigaction(SIGTERM, &sa, NULL); sigaction(SIGINT, &sa, NULL); sigaction(SIGHUP, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);
    pid_t pid = fork();
    if (pid < 0) { perror("kestrel-run: fork"); return 1; }
    if (pid == 0) {
        dup2(ctl[0], 0);
        close(ctl[0]); close(ctl[1]);
        setenv("PATH", "/system/bin:/system/xbin:/sbin:/debug_ramdisk", 1);
        execlp("su", "su", "-Z", ctx, "-c", cmd, (char *)NULL);
        fprintf(stderr, "kestrel-run: su: %s\n", strerror(errno));
        _exit(127);
    }
    close(ctl[0]);
    int sent = 0, status = 0;
    for (;;) {
        pid_t w = waitpid(pid, &status, 0);
        if (w == pid) break;
        if (w < 0 && errno != EINTR) { perror("kestrel-run: waitpid"); return 1; }
        while (sent < stop_requests && sent < 2) {
            if (write(ctl[1], sent == 0 ? "t" : "k", 1) < 0) break;
            sent++;
        }
    }
    close(ctl[1]);
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

// -- root stage ------------------------------------------------------------------------------

static void die(const char *what) { fprintf(stderr, "kestrel-run (root): %s: %s\n", what, strerror(errno)); exit(1); }
static void warn_(const char *what) { fprintf(stderr, "kestrel-run (root): %s: %s\n", what, strerror(errno)); }

static void node(const char *dir, const char *name, mode_t mode, dev_t dev) {
    char *p = fmt("%s/%s", dir, name);
    unlink(p);
    if (mknod(p, mode, dev)) warn_(p);
    chmod(p, mode & 07777);
}

// A device node like the host's, if it exists
static void host_node(const char *dir, const char *name, const char *host, mode_t perm) {
    struct stat st;
    if (stat(host, &st) == 0 && S_ISCHR(st.st_mode)) node(dir, name, S_IFCHR | perm, st.st_rdev);
}

// Binding at @target inside the rootfs; never through a symlink there (it would point the
// mount at a host path)
static int bind_dir(const char *host, const char *target, int rec) {
    struct stat st;
    if (lstat(target, &st) == 0 && S_ISLNK(st.st_mode)) { fprintf(stderr, "kestrel-run (root): %s is a symlink: not bound\n", target); return -1; }
    mkdirs(target);
    if (mount(host, target, NULL, MS_BIND | (rec ? MS_REC : 0), NULL)) { warn_(host); return -1; }
    return 0;
}

static void make_dev(const char *rootfs, int gpu) {
    char *dev = fmt("%s/dev", rootfs);
    mkdirs(dev);
    if (mount("kestrel-dev", dev, "tmpfs", MS_NOSUID | MS_NOEXEC, "mode=0755,size=1m")) die("tmpfs /dev");
    node(dev, "null", S_IFCHR | 0666, makedev(1, 3));
    node(dev, "zero", S_IFCHR | 0666, makedev(1, 5));
    node(dev, "full", S_IFCHR | 0666, makedev(1, 7));
    node(dev, "random", S_IFCHR | 0666, makedev(1, 8));
    node(dev, "urandom", S_IFCHR | 0666, makedev(1, 9));
    node(dev, "tty", S_IFCHR | 0666, makedev(5, 0));
    host_node(dev, "fuse", "/dev/fuse", 0666);
    char *pts = fmt("%s/pts", dev);
    mkdir(pts, 0755);
    if (mount("devpts", pts, "devpts", MS_NOSUID | MS_NOEXEC, "newinstance,ptmxmode=0666,mode=0620,gid=5")) warn_("devpts");
    symlink("pts/ptmx", fmt("%s/ptmx", dev));
    char *shm = fmt("%s/shm", dev);
    mkdir(shm, 01777);
    if (mount("kestrel-shm", shm, "tmpfs", MS_NOSUID | MS_NODEV, "mode=1777")) warn_("/dev/shm");
    symlink("/proc/self/fd", fmt("%s/fd", dev));
    symlink("/proc/self/fd/0", fmt("%s/stdin", dev));
    symlink("/proc/self/fd/1", fmt("%s/stdout", dev));
    symlink("/proc/self/fd/2", fmt("%s/stderr", dev));
    char *heap = fmt("%s/dma_heap", dev);
    mkdir(heap, 0755);
    host_node(heap, "system", "/dev/dma_heap/system", 0666);
    if (gpu) {
        // Turnip opens the KGSL device itself; Mesa's loader looks for a render node
        host_node(dev, "kgsl-3d0", "/dev/kgsl-3d0", 0666);
        char *dri = fmt("%s/dri", dev);
        mkdir(dri, 0755);
        host_node(dri, "renderD128", "/dev/kgsl-3d0", 0666);
        struct stat st;
        if (stat("/dev/kgsl-3d0", &st) == 0) {
            char *name = fmt("renderD%u", minor(st.st_rdev));
            if (strcmp(name, "renderD128")) host_node(dri, name, "/dev/kgsl-3d0", 0666);
        }
    }
}

// DNS: 127.0.0.53:53 (the guest's resolv.conf) relayed to the app's proxy at 127.0.0.1:port.
// Each query gets an id of the relay's own (clients reuse ids), mapped back on the answer.
static void dns_relay(int port) {
    int in = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(53) };
    inet_pton(AF_INET, "127.0.0.53", &a.sin_addr);
    if (in < 0 || bind(in, (struct sockaddr *)&a, sizeof a)) { warn_("DNS relay"); if (in >= 0) close(in); return; }
    pid_t pid = fork();
    if (pid != 0) { close(in); return; }
    prctl_pdeath();
    close(0);
    int up = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    struct sockaddr_in u = { .sin_family = AF_INET, .sin_port = htons(port) };
    inet_pton(AF_INET, "127.0.0.1", &u.sin_addr);
    static struct { struct sockaddr_in from; unsigned short id; int used; } asked[65536];
    unsigned short next = 1;
    struct pollfd p[2] = { { in, POLLIN, 0 }, { up, POLLIN, 0 } };
    unsigned char buf[4096];
    for (;;) {
        if (poll(p, 2, -1) < 0) { if (errno == EINTR) continue; _exit(1); }
        if (p[0].revents & POLLIN) {
            struct sockaddr_in from; socklen_t fl = sizeof from;
            ssize_t n = recvfrom(in, buf, sizeof buf, 0, (struct sockaddr *)&from, &fl);
            if (n >= 12) {
                unsigned short ours = next++;
                asked[ours].from = from; asked[ours].id = (unsigned short)(buf[0] << 8 | buf[1]); asked[ours].used = 1;
                buf[0] = ours >> 8; buf[1] = ours & 0xff;
                // (sendto: a connect()ed socket was refused here)
                sendto(up, buf, n, 0, (struct sockaddr *)&u, sizeof u);
            }
        }
        if (p[1].revents & POLLIN) {
            ssize_t n = recv(up, buf, sizeof buf, 0);
            if (n >= 12) {
                unsigned short ours = (unsigned short)(buf[0] << 8 | buf[1]);
                if (asked[ours].used) {
                    buf[0] = asked[ours].id >> 8; buf[1] = asked[ours].id & 0xff;
                    sendto(in, buf, n, 0, (struct sockaddr *)&asked[ours].from, sizeof asked[ours].from);
                    asked[ours].used = 0;
                }
            }
        }
    }
}

#include "pads.c"

static int write_str(const char *path, const char *s) {
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = write(fd, s, strlen(s));
    close(fd);
    return n == (ssize_t)strlen(s) ? 0 : -1;
}

// Every process whose root is the rootfs (a guest's), except us; returns how many
static int kill_rooted(const char *rootfs, int sig) {
    DIR *d = opendir("/proc");
    if (!d) return 0;
    int n = 0;
    struct dirent *e;
    char link[PATH_MAX];
    while ((e = readdir(d))) {
        int pid = atoi(e->d_name);
        if (pid <= 1 || pid == getpid()) continue;
        ssize_t l = readlink(fmt("/proc/%d/root", pid), link, sizeof link - 1);
        if (l <= 0) continue;
        link[l] = 0;
        if (!strcmp(link, rootfs)) { kill(pid, sig); n++; }
    }
    closedir(d);
    return n;
}

// Kills a guest cgroup's processes and removes it (waits up to ~2 s for it to empty)
static void kill_cgroup(const char *cg) {
    if (write_str(fmt("%s/cgroup.kill", cg), "1")) {
        // (kernels before 5.14) every process listed, killed
        FILE *f = fopen(fmt("%s/cgroup.procs", cg), "r");
        int pid;
        if (f) { while (fscanf(f, "%d", &pid) == 1) kill(pid, SIGKILL); fclose(f); }
    }
    for (int i = 0; i < 40 && rmdir(cg) && errno == EBUSY; i++) usleep(50000);
}

static int kill_guest_main(int argc, char **argv) {
    if (argc != 3) { fprintf(stderr, "usage: kestrel-run --kill-guest ROOTFS\n"); return 2; }
    char real[PATH_MAX];
    if (!realpath(argv[2], real)) { perror("kill-guest: rootfs"); return 1; }
    DIR *d = opendir(CGROOT);
    struct dirent *e;
    while (d && (e = readdir(d))) if (e->d_name[0] != '.') kill_cgroup(fmt("%s/%s", CGROOT, e->d_name));
    if (d) closedir(d);
    int n = kill_rooted(real, SIGKILL);
    printf("kill-guest: %d process(es) outside a guest cgroup\n", n);
    return 0;
}

// The guest's filter: kill(-1, ...) is refused (EPERM); everything else runs
static void no_kill_all(void) {
    struct sock_filter f[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_kill, 0, 3),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, args[0])), // pid, low word
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 0xffffffffu, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ERRNO | EPERM),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = { sizeof f / sizeof f[0], f };
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog)) warn_("seccomp (kill -1 stays possible)");
}

static volatile sig_atomic_t stage_stop;
static void on_stage_signal(int sig) { (void)sig; stage_stop = 1; }

static int open_up(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)f;
    if (type != FTW_SL) chmod(path, (st->st_mode & 07777) | (S_ISDIR(st->st_mode) ? 0555 : 0444));
    return 0;
}

// The guest's /etc/localtime from the zone the app writes to the run directory (the app cannot
// write /etc in root mode; a change applies at the next start)
static void time_zone(const char *rootfs, const char *run) {
    char tz[128];
    if (!run || read_text(fmt("%s/tz", run), tz, sizeof tz)) return;
    for (const char *p = tz; *p; p++) if (!(isalnum((unsigned char)*p) || strchr("_+-/", *p))) return;
    if (!tz[0] || strstr(tz, "..")) return;
    char *target = fmt("/usr/share/zoneinfo/%s", tz), cur[PATH_MAX];
    struct stat st;
    if (stat(fmt("%s%s", rootfs, target), &st) || !S_ISREG(st.st_mode)) return;
    char *lt = fmt("%s/etc/localtime", rootfs);
    ssize_t n = readlink(lt, cur, sizeof cur - 1);
    if (n > 0) { cur[n] = 0; if (!strcmp(cur, target)) return; }
    char *tmp = fmt("%s/etc/.localtime.kestrel", rootfs);
    unlink(tmp);
    if (symlink(target, tmp) == 0) rename(tmp, lt);
}

// The Flatpak launcher's capped trampoline: copy libexec/kestrel-bwrap-cap from the tools
// bundle onto the rootfs (bound suid, so file capabilities apply), cap it with
// CAP_SYS_ADMIN|CAP_SYS_CHROOT, and verify the copy byte for byte against the bundle file
// (which GuestBundle already verified against its manifest at unpack). Every failure removes
// the capabilities and the copy, so no stale helper survives a failed install; starts then
// fail at unshare as they did before the helper existed. Conversion does not preserve the
// xattr, so this runs idempotently at every root session start; conversion back
// (pass_to_app) removes the copy and its capabilities.
static void install_bwrap_cap(const char *rootfs) {
    char *src = fmt("%s/opt/kestrel/tools/libexec/kestrel-bwrap-cap", rootfs);
    char *dir = fmt("%s/usr/local/libexec", rootfs);
    char *dst = fmt("%s/kestrel-bwrap-cap", dir);
    int in = -1, out = -1;
    // refuse symlinked components inside the (guest-writable) rootfs: never write through a link
    const char *comps[] = { "usr", "local", "libexec" };
    char *p = strdup(rootfs);
    for (size_t i = 0; i < 3; i++) {
        char *np = fmt("%s/%s", p, comps[i]);
        free(p);
        p = np;
        struct stat st;
        if (lstat(p, &st) == 0 && S_ISLNK(st.st_mode)) { warn_("bwrap-cap: symlinked component"); free(p); goto fail; }
    }
    free(p);
    in = open(src, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (in < 0) { warn_("bwrap-cap: bundle helper"); goto fail; }
    if (mkdirs(dir) < 0) { warn_("bwrap-cap: mkdir"); goto fail; }
    // mkdirs creates 0700 components: the desktop user must traverse them to exec the helper
    p = strdup(rootfs);
    for (size_t i = 0; i < 3; i++) {
        char *np = fmt("%s/%s", p, comps[i]);
        free(p);
        p = np;
        if (chmod(p, 0755) < 0) { warn_("bwrap-cap: chmod"); free(p); goto fail; }
    }
    free(p);
    char *tmp = fmt("%s/.kestrel-bwrap-cap.tmp.%d", dir, (int)getpid());
    out = open(tmp, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0755);
    if (out < 0) { warn_("bwrap-cap: temp"); goto fail; }
    char buf[65536];
    ssize_t n;
    size_t off;
    int bad = 0;
    while (!bad && (n = read(in, buf, sizeof buf)) > 0) {
        off = 0;
        while (off < (size_t)n) {
            ssize_t w = write(out, buf + off, (size_t)n - off);
            if (w <= 0) { bad = 1; break; }
            off += (size_t)w;
        }
    }
    if (n < 0 || fchmod(out, 0755) < 0) bad = 1;
    if (close(out) < 0) bad = 1;
    out = -1;
    if (!bad && rename(tmp, dst) < 0) bad = 1;
    unlink(tmp);
    if (bad) { warn_("bwrap-cap: copy"); goto fail; }
    // security.capability, version 2 (permitted/inheritable pairs per word):
    // effective+permitted CAP_SYS_ADMIN|CAP_SYS_CHROOT, nothing inheritable yet
    struct { uint32_t magic_etc; struct { uint32_t permitted; uint32_t inheritable; } data[2]; } cap = {
        0x02000001u, { { (1u << CAP_SYS_ADMIN) | (1u << CAP_SYS_CHROOT), 0 }, { 0, 0 } },
    };
    if (lsetxattr(dst, "security.capability", &cap, sizeof cap, 0) < 0) { warn_("bwrap-cap: setxattr"); goto fail; }
    {
        int cmp = open(dst, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
        if (cmp < 0 || lseek(in, 0, SEEK_SET) < 0) bad = 1;
        while (!bad && (n = read(in, buf, sizeof buf)) > 0) {
            char b2[65536];
            size_t got = 0;
            while (got < (size_t)n) {
                ssize_t r = read(cmp, b2 + got, (size_t)n - got);
                if (r <= 0) { bad = 1; break; }
                got += (size_t)r;
            }
            if (!bad && memcmp(buf, b2, (size_t)n)) bad = 1;
        }
        if (n < 0 || (!bad && read(cmp, buf, 1) != 0)) bad = 1;
        close(cmp);
    }
    if (!bad) { close(in); return; }
    fprintf(stderr, "kestrel-run (root): bwrap-cap: copy differs\n");
fail:
    lremovexattr(dst, "security.capability");
    unlink(dst);
    if (in >= 0) close(in);
    if (out >= 0) close(out);
}

static int root_stage(int argc, char **argv) {
    const char *rootfs = NULL, *state = NULL, *run = NULL, *dns = NULL, *workdir = NULL, *controllers = NULL;
    const char *binds[64], *robinds[64]; int nbinds = 0, nro = 0, gpu = 0, i;
    for (i = 2; i < argc; i++) {
        const char *a = argv[i];
        if (!strcmp(a, "--")) { i++; break; }
        if (!strcmp(a, "--gpu")) { gpu = 1; continue; }
        if (!strcmp(a, "--va")) continue; // root mode has no video entry node in this beta
        if (i + 1 >= argc) usage();
        if (!strcmp(a, "--rootfs")) rootfs = argv[++i];
        else if (!strcmp(a, "--state")) state = argv[++i];
        else if (!strcmp(a, "--run")) run = argv[++i];
        else if (!strcmp(a, "--dns")) dns = argv[++i];
        else if (!strcmp(a, "--workdir")) workdir = argv[++i];
        else if (!strcmp(a, "--pads")) controllers = argv[++i];
        else if (!strcmp(a, "--stats")) ++i; // nothing is trapped
        else if (!strcmp(a, "--bind")) { if (nbinds < 64) binds[nbinds++] = argv[++i]; else ++i; }
        else if (!strcmp(a, "--bind-ro") || !strcmp(a, "--bind-ro-guest")) { // a bind mount in the chroot: its links are guest paths already
            if (nro >= 64) { fprintf(stderr, "kestrel-run (root): more than 64 read-only bindings\n"); return 2; } // never dropped: the guest would write there
            robinds[nro++] = argv[++i];
        }
        else usage();
    }
    if (!rootfs || !state || i >= argc) usage();
    if (getuid() != 0) { fprintf(stderr, "kestrel-run (root): not root\n"); return 1; }
    // su must have put us in the guest domain at the app's level: otherwise files get the wrong
    // label and the guest's buffers cannot reach the app (an old su ignoring -Z, no module)
    char ctx[256];
    if (read_text("/proc/self/attr/current", ctx, sizeof ctx) || !strstr(ctx, ":kestrel_guest:")) {
        fprintf(stderr, "kestrel-run (root): running as %s, not kestrel_guest: is Kestrel's Magisk module enabled?\n", ctx);
        return 1;
    }
    char real[PATH_MAX];
    if (!realpath(rootfs, real)) die("rootfs");
    rootfs = strdup(real);
    // only a rootfs converted for root mode: run as real root on the trap format, the files it
    // creates get real owners (the desktop user's 70000) the app cannot use afterwards
    char mode[64];
    if (read_text(fmt("%s/.kestrel-backend", rootfs), mode, sizeof mode) || strcmp(mode, "root")) {
        fprintf(stderr, "kestrel-run (root): %s is not converted for root mode (kestrel-run --convert to-root)\n", rootfs);
        return 1;
    }

    if (unshare(CLONE_NEWNS | CLONE_NEWUTS)) die("unshare");
    if (mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL)) die("private mounts");
    // the rootfs bound onto itself without nosuid: sudo and other set-id programs work
    if (mount(rootfs, rootfs, NULL, MS_BIND | MS_REC, NULL)) die("bind rootfs");
    if (mount(NULL, rootfs, NULL, MS_REMOUNT | MS_BIND, NULL)) warn_("remount suid");
    make_dev(rootfs, gpu);
    char *proc = fmt("%s/proc", rootfs);
    mkdirs(proc);
    if (mount("proc", proc, "proc", MS_NOSUID | MS_NODEV | MS_NOEXEC, NULL)) die("proc");
    char *sys = fmt("%s/sys", rootfs);
    if (bind_dir("/sys", sys, 1) == 0 && mount(NULL, sys, NULL, MS_REMOUNT | MS_BIND | MS_RDONLY, NULL)) warn_("read-only /sys");
    // the render node's sysfs entry (KWin and libdrm find the GPU through it), as the trap
    // backend makes it: its /sys/dev/char holds only that
    if (gpu) {
        nout = 0; // gpu_bindings() also lists Burrow arguments, unused here
        gpu_bindings(state);
        // made by root (0700/0600 where new): every guest user reads it, as it does /sys
        nftw(fmt("%s/gpu-node", state), open_up, 16, FTW_PHYS);
        bind_dir(fmt("%s/gpu-node/sys", state), fmt("%s/sys/dev/char", rootfs), 0);
    }
    // /run is a fresh tmpfs every session, as on any Linux: nothing a service left (pid files,
    // state of the service manager, locks) outlives it
    char *runfs = fmt("%s/run", rootfs);
    mkdirs(runfs);
    if (mount("kestrel-run", runfs, "tmpfs", MS_NOSUID | MS_NODEV, "mode=0755")) warn_("tmpfs /run");
    mkdir(fmt("%s/run/lock", rootfs), 01777);
    chmod(fmt("%s/run/lock", rootfs), 01777);
    // (the desktop user is the app's uid in root mode: the run directory is already its)
    if (run) bind_dir(run, fmt("%s/run/kestrel", rootfs), 0);
    for (int b = 0; b < nbinds; b++) {
        char *h = strdup(binds[b]), *g = strchr(h, ':');
        if (g) *g++ = 0; else g = h;
        bind_dir(h, fmt("%s%s", rootfs, g), 1);
    }
    // read-only bindings: a bind, then the same mount remounted read-only
    for (int b = 0; b < nro; b++) {
        char *h = strdup(robinds[b]), *g = strchr(h, ':');
        if (g) *g++ = 0; else g = h;
        char *t = fmt("%s%s", rootfs, g);
        if (bind_dir(h, t, 1) == 0 && mount(NULL, t, NULL, MS_REMOUNT | MS_BIND | MS_RDONLY, NULL)) {
            // never left writable: without the binding init falls back to its own copy
            warn_("read-only remount: binding dropped");
            umount2(t, MNT_DETACH);
        }
    }
    install_bwrap_cap(rootfs);
    time_zone(rootfs, run);
    // the guest's host name
    char host[65] = "kestrel";
    if (read_text(fmt("%s/etc/hostname", rootfs), host, sizeof host) || !host[0]) strcpy(host, "kestrel");
    host[strcspn(host, " ")] = 0;
    sethostname(host, strlen(host));
    if (dns) dns_relay(atoi(dns));
    if (controllers) pads_start(rootfs, controllers);

    // the guest's own cgroup (v2), named after this stage
    char *cg = NULL;
    if (access("/sys/fs/cgroup/cgroup.controllers", F_OK) == 0) {
        mkdir(CGROOT, 0755);
        cg = fmt("%s/%d", CGROOT, getpid());
        if (mkdir(cg, 0755) && errno != EEXIST) { warn_(cg); cg = NULL; }
    }
    struct sigaction sa = {0};
    sa.sa_handler = on_stage_signal;
    sigaction(SIGTERM, &sa, NULL); sigaction(SIGINT, &sa, NULL); sigaction(SIGHUP, &sa, NULL);
    pid_t guest = fork();
    if (guest < 0) die("fork");
    if (guest == 0) {
        signal(SIGTERM, SIG_DFL); signal(SIGINT, SIG_DFL); signal(SIGHUP, SIG_DFL);
        if (cg && write_str(fmt("%s/cgroup.procs", cg), "0")) warn_("guest cgroup");
        // Android's foreground scheduling (a plain su process runs much slower), and the
        // out-of-memory killer's view of an ordinary app rather than magiskd's
        write_str("/dev/cpuset/top-app/cgroup.procs", "0");
        write_str("/proc/self/oom_score_adj", "0");
        // stdin is our control pipe: never the guest's
        int nul = open("/dev/null", O_RDONLY | O_CLOEXEC);
        if (nul >= 0) { dup2(nul, 0); close(nul); }
        if (chroot(rootfs)) die("chroot");
        if (chdir(workdir ? workdir : "/")) { if (chdir("/")) die("chdir"); }
        signal(SIGPIPE, SIG_DFL);
        no_kill_all();
        execv(argv[i], argv + i);
        die(argv[i]);
    }
    // supervise: control pipe on stdin ('t' ordered stop, 'k' kill, EOF or a signal = stop)
    signal(SIGPIPE, SIG_IGN);
    int status = 0, stopping = 0;
    time_t deadline = 0;
    struct pollfd p = { 0, POLLIN, 0 };
    for (;;) {
        pid_t w = waitpid(guest, &status, WNOHANG);
        if (w == guest) break;
        int r = poll(&p, p.fd >= 0 ? 1 : 0, 200);
        int stop = stage_stop, kill_now = 0;
        if (r > 0 && (p.revents & (POLLIN | POLLHUP | POLLERR))) {
            char c = 0;
            ssize_t n = read(0, &c, 1);
            if (n <= 0) { stop = 1; p.fd = -1; }
            else if (c == 't') stop = 1;
            else if (c == 'k') kill_now = 1;
        }
        // (services may take a while to stop: the service manager waits up to 20 s for them)
        if (stop && !stopping) { stopping = 1; kill(guest, SIGTERM); deadline = time(NULL) + 25; }
        if (kill_now || (stopping && time(NULL) >= deadline)) {
            if (cg) write_str(fmt("%s/cgroup.kill", cg), "1");
            else kill_rooted(rootfs, SIGKILL);
            deadline = time(NULL) + 1;
        }
    }
    // guest processes left behind (daemons that outlived kestrel-init): this guest's only
    if (cg) kill_cgroup(cg);
    else if (kill_rooted(rootfs, SIGTERM)) { usleep(300000); kill_rooted(rootfs, SIGKILL); }
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

// -- ownership conversion ----------------------------------------------------------------------

#define OWN_XATTR "user.kestrel.own"
#define OWN_MAGIC 0x4b4f574eu
#define OWN_MODE_SET 0x80000000u
struct own { uint32_t magic, uid, gid, mode; };

static int to_root, resuming;
static uid_t app_uid; static gid_t app_gid; static uid_t desk_uid = 70000;
static uid_t renum_from, renum_to;
static const char *conv_root;
static size_t conv_root_len;
static long n_files, n_links, n_errors, n_conflicts;

// Inodes with several names, done once (the first name carries the record)
static struct { dev_t dev; ino_t ino; } *seen;
static size_t nseen, capseen;
static int first_visit(const struct stat *st) {
    if (st->st_nlink < 2 || S_ISDIR(st->st_mode)) return 1;
    for (size_t k = 0; k < nseen; k++) if (seen[k].ino == st->st_ino && seen[k].dev == st->st_dev) return 0;
    if (nseen == capseen) { capseen = capseen ? capseen * 2 : 1024; seen = realloc(seen, capseen * sizeof *seen); }
    seen[nseen].dev = st->st_dev; seen[nseen].ino = st->st_ino; nseen++;
    return 1;
}

static const char *base_of(const char *p) { const char *b = strrchr(p, '/'); return b ? b + 1 : p; }
static int is_l2s_name(const char *path) { return strncmp(base_of(path), ".l2s.", 5) == 0; }

// The app's own files in the rootfs, which it keeps writing in either backend
static int app_kept(const char *path) {
    const char *rel = path + conv_root_len;
    return !strcmp(rel, "/etc/kestrel") || !strcmp(rel, "/etc/kestrel/desktop") || !strcmp(rel, "/.kestrel-backend");
}

// The X server's leftovers in /tmp (its socket and lock, made again every session): deleted, not
// converted. Owned by root, the app could not replace them (/tmp/.X11-unix is sticky) and
// Kestrel's Xwayland would not start.
static int x_leftover(const char *path) {
    const char *rel = path + conv_root_len;
    // a socket directly in /tmp/.X11-unix or /tmp/.ICE-unix
    for (const char *d = "/tmp/.X11-unix/\0/tmp/.ICE-unix/\0"; *d; d += strlen(d) + 1)
        if (!strncmp(rel, d, strlen(d)) && rel[strlen(d)] && !strchr(rel + strlen(d), '/')) return 1;
    // /tmp/.X<digits>-lock
    if (strncmp(rel, "/tmp/.X", 7)) return 0;
    const char *p = rel + 7;
    if (*p < '0' || *p > '9') return 0;
    while (*p >= '0' && *p <= '9') p++;
    return !strcmp(p, "-lock");
}

// A leftover is deleted (every name of it): 1 when @path was one
static int drop_leftover(const char *path, const struct stat *st) {
    if (!x_leftover(path) || S_ISDIR(st->st_mode)) return 0;
    if (unlink(path) && errno != ENOENT) { fprintf(stderr, "convert: %s: %s\n", path, strerror(errno)); n_errors++; }
    return 1;
}

static int get_own(const char *path, struct own *o) {
    return lgetxattr(path, OWN_XATTR, o, sizeof *o) == (ssize_t)sizeof *o && o->magic == OWN_MAGIC ? 0 : -1;
}

// Ids Android uses itself (system 1000-9999, apps 10000+ are refused below 20000): a guest
// user there would be an Android service or app outside the trap backend
static int android_id(uint32_t id) { return id >= 1000 && id < 20000 && id != desk_uid; }

static int pass_conflicts(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)st; (void)f;
    struct own o;
    if (type != FTW_SL && get_own(path, &o) == 0 && (android_id(o.uid) || android_id(o.gid))) {
        if (n_conflicts < 5) fprintf(stderr, "convert: %s belongs to %u:%u, an id Android uses\n", path + conv_root_len, o.uid, o.gid);
        n_conflicts++;
    }
    return 0;
}

// The chain entry named like @target's base name, in the rootfs's /.l2s store or in @dir (old
// proot chains sit beside the file). By name: the stored host path may be another mount of the
// same directory (/data/user/0 vs /data/data, which link() refuses) or an old location.
static int chain_entry(const char *target, const char *dir, char *out) {
    snprintf(out, PATH_MAX, "%s/.l2s/%s", conv_root, base_of(target));
    struct stat st;
    if (lstat(out, &st) == 0) return 0;
    snprintf(out, PATH_MAX, "%s/%s", dir, base_of(target));
    return lstat(out, &st);
}

// to-root, first: a link of a link2symlink chain becomes a real hard link to its file
static int pass_links(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)st; (void)f;
    if (type != FTW_SL || is_l2s_name(path)) return 0;
    char t[PATH_MAX], mid[PATH_MAX], t2[PATH_MAX], fin[PATH_MAX], dir[PATH_MAX], middir[PATH_MAX];
    ssize_t a = readlink(path, t, sizeof t - 1);
    if (a <= 0) return 0;
    t[a] = 0;
    if (t[0] != '/' || !is_l2s_name(t)) return 0;
    snprintf(dir, sizeof dir, "%s", path);
    *strrchr(dir, '/') = 0;
    if (chain_entry(t, dir, mid)) return 0;
    ssize_t b = readlink(mid, t2, sizeof t2 - 1);
    if (b <= 5) return 0;
    t2[b] = 0;
    if (t2[b - 5] != '.') return 0;
    snprintf(middir, sizeof middir, "%s", mid);
    *strrchr(middir, '/') = 0;
    if (chain_entry(t2, middir, fin)) { fprintf(stderr, "convert: %s: chain file missing\n", path); n_errors++; return 0; }
    char *tmp = fmt("%s.kestrel-link", path);
    unlink(tmp);
    if (link(fin, tmp) || rename(tmp, path)) { fprintf(stderr, "convert: link %s: %s\n", path, strerror(errno)); n_errors++; unlink(tmp); return 0; }
    n_links++;
    return 0;
}

// What is left of the chains (intermediates and files, all linked from real names now)
static int pass_unchain(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)st; (void)f;
    if (is_l2s_name(path) && type != FTW_D && type != FTW_DP) unlink(path);
    return 0;
}

// to-root: real owners from the records (kept until every file is done, so a rerun after an
// interruption finds them again)
static int pass_to_root(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)f;
    if (type == FTW_NS || type == FTW_DNR) { n_errors++; return 0; }
    if (drop_leftover(path, st)) return 0;
    if (!first_visit(st)) return 0;
    n_files++;
    if (app_kept(path)) { lchown(path, app_uid, app_gid); return 0; }
    int link_ = S_ISLNK(st->st_mode);
    struct own o;
    uid_t u = 0; gid_t g = 0; int mode = -1;
    if (!link_ && get_own(path, &o) == 0) {
        u = o.uid; g = o.gid;
        if (o.mode & OWN_MODE_SET) mode = o.mode & 07777;
    }
    if (u == desk_uid) u = app_uid;
    if (g == desk_uid) g = app_gid;
    if (lchown(path, u, g)) { n_errors++; return 0; }
    // chown clears set-id bits: the recorded mode (or the file's own) goes back on
    if (!link_) chmod(path, mode >= 0 ? (mode_t)mode : st->st_mode & 07777);
    return 0;
}

static int pass_drop(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)st; (void)f;
    if (type != FTW_SL) lremovexattr(path, OWN_XATTR);
    return 0;
}

// to-app: the app owns everything again; every regular file and directory gets a record of its
// owner (root's too: a record marks it done, for a rerun after an interruption)
static int pass_to_app(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)f;
    if (type == FTW_NS || type == FTW_DNR) { n_errors++; return 0; }
    // the root-mode launcher trampoline (install_bwrap_cap) does not belong to trap mode: the
    // capped copy goes away with root mode, and the xattr would otherwise survive conversion
    if (!strcmp(path + conv_root_len, "/usr/local/libexec/kestrel-bwrap-cap")) { lremovexattr(path, "security.capability"); unlink(path); return 0; }
    if (drop_leftover(path, st)) return 0;
    if (!first_visit(st)) return 0;
    n_files++;
    if (app_kept(path)) { lchown(path, app_uid, app_gid); return 0; }
    int recordable = S_ISREG(st->st_mode) || S_ISDIR(st->st_mode);
    struct own o;
    if (recordable && st->st_uid == app_uid && get_own(path, &o) == 0 && resuming) return 0; // done already
    if (recordable) {
        int setid = st->st_mode & 07000;
        uid_t u = st->st_uid == app_uid ? desk_uid : st->st_uid;
        gid_t g = st->st_gid == app_gid ? desk_uid : st->st_gid;
        struct own r = { OWN_MAGIC, u, g, (uint32_t)(st->st_mode & 07777) | (setid ? OWN_MODE_SET : 0) };
        if (lsetxattr(path, OWN_XATTR, &r, sizeof r, 0)) { fprintf(stderr, "convert: record %s: %s\n", path, strerror(errno)); n_errors++; return 0; }
    }
    // sockets, fifos and devices cannot carry the record (the trap backend shows them as the
    // viewer's anyway)
    if (lchown(path, app_uid, app_gid)) { n_errors++; return 0; }
    return 0;
}

static int pass_renumber(const char *path, const struct stat *st, int type, struct FTW *f) {
    (void)st; (void)f;
    struct own o;
    if (type == FTW_SL || get_own(path, &o)) return 0;
    if (o.uid != renum_from && o.gid != renum_from) return 0;
    if (o.uid == renum_from) o.uid = renum_to;
    if (o.gid == renum_from) o.gid = renum_to;
    if (lsetxattr(path, OWN_XATTR, &o, sizeof o, 0)) n_errors++; else n_files++;
    return 0;
}

// The rootfs's state file
static void state_get(char *out, size_t size) {
    if (read_text(fmt("%s/.kestrel-backend", conv_root), out, size) || !out[0]) snprintf(out, size, "trap");
}
static int state_set(const char *s) {
    char *p = fmt("%s/.kestrel-backend", conv_root), *tmp = fmt("%s/.kestrel-backend.new", conv_root);
    if (!strcmp(s, "trap")) { unlink(p); sync(); return 0; }
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return -1;
    dprintf(fd, "%s\n", s);
    fsync(fd);
    close(fd);
    if (rename(tmp, p)) return -1;
    chown(p, app_uid, app_gid);
    sync();
    return 0;
}

// A line-based rewrite of the account files: the desktop user's uid/gid fields from one id to
// the other (the desktop user is whoever has that id, not whoever is called "kestrel": a rename
// at creation changes the name); the extra lines root mode needs are appended when missing
static int rewrite_account(const char *file, uid_t from, uid_t to, int passwd) {
    char *path = fmt("%s/etc/%s", conv_root, file), *tmp = fmt("%s/etc/.%s.kestrel", conv_root, file);
    FILE *in = fopen(path, "r");
    if (!in) return -1;
    FILE *out = fopen(tmp, "w");
    if (!out) { fclose(in); return -1; }
    char line[4096];
    while (fgets(line, sizeof line, in)) {
        char copy[4096], *fields[8] = {0};
        int nf = 0;
        snprintf(copy, sizeof copy, "%s", line);
        copy[strcspn(copy, "\n")] = 0;
        for (char *s = copy; nf < 8; nf++) { fields[nf] = s; char *c = strchr(s, ':'); if (!c) { nf++; break; } *c = 0; s = c + 1; }
        if (nf >= 3 && (uid_t)atol(fields[2]) == from) {
            char ids[32], gids[32];
            snprintf(ids, sizeof ids, "%u", to);
            fields[2] = ids;
            if (passwd && nf >= 4 && (uid_t)atol(fields[3]) == from) { snprintf(gids, sizeof gids, "%u", to); fields[3] = gids; }
            for (int k = 0; k < nf; k++) fprintf(out, "%s%s", k ? ":" : "", fields[k]);
            fputc('\n', out);
        } else fputs(line, out);
    }
    fclose(in);
    struct stat st;
    stat(path, &st);
    if (fclose(out) || rename(tmp, path)) return -1;
    chown(path, st.st_uid, st.st_gid);
    chmod(path, st.st_mode & 07777);
    return 0;
}

static int has_line_prefix(const char *path, const char *prefix) {
    FILE *f = fopen(path, "r");
    if (!f) return 0;
    char line[4096];
    int found = 0;
    while (!found && fgets(line, sizeof line, f)) found = !strncmp(line, prefix, strlen(prefix));
    fclose(f);
    return found;
}

static void append_line(const char *path, const char *line) {
    FILE *f = fopen(path, "a");
    if (f) { fprintf(f, "%s\n", line); fclose(f); }
}

// The name of the account with uid [uid] in the converted root's passwd; "kestrel" when none
// (an image whose passwd has no such line yet).
static void account_name(uid_t uid, char *out, size_t size) {
    snprintf(out, size, "kestrel");
    FILE *f = fopen(fmt("%s/etc/passwd", conv_root), "r");
    if (!f) return;
    char line[4096];
    while (fgets(line, sizeof line, f)) {
        char *c1 = strchr(line, ':'), *c2 = c1 ? strchr(c1 + 1, ':') : NULL;
        if (!c2 || (uid_t)atol(c2 + 1) != uid) continue;
        *c1 = 0;
        // a plain account name only: it goes into a group file line
        if (line[0] && strlen(line) < size && strspn(line, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-") == strlen(line))
            snprintf(out, size, "%s", line);
        break;
    }
    fclose(f);
}

// The group file's line for [group], with [member] among its members: the line is added when
// missing, and the member when the line exists without it (a rename after an earlier conversion).
static void group_with_member(const char *path, const char *group, int gid, const char *member) {
    char *tmp = fmt("%s.kestrel", path);
    FILE *in = fopen(path, "r");
    if (!in) { append_line(path, fmt("%s:x:%d:%s", group, gid, member)); return; }
    FILE *out = fopen(tmp, "w");
    if (!out) { fclose(in); return; }
    char line[4096];
    size_t gl = strlen(group);
    int found = 0;
    while (fgets(line, sizeof line, in)) {
        if (!strncmp(line, group, gl) && line[gl] == ':') {
            found = 1;
            line[strcspn(line, "\n")] = 0;
            // members are after the third colon
            char *m = line;
            for (int k = 0; k < 3 && m; k++) { m = strchr(m, ':'); if (m) m++; }
            int has = 0;
            if (m) {
                char copy[4096];
                snprintf(copy, sizeof copy, "%s", m);
                char *sp = NULL;
                for (char *t = strtok_r(copy, ",", &sp); t; t = strtok_r(NULL, ",", &sp)) if (!strcmp(t, member)) has = 1;
            }
            if (has) fprintf(out, "%s\n", line);
            else fprintf(out, "%s%s%s\n", line, (m && *m) ? "," : "", member);
        } else fputs(line, out);
    }
    fclose(in);
    if (!found) fprintf(out, "%s:x:%d:%s\n", group, gid, member);
    struct stat st;
    stat(path, &st);
    if (fclose(out) || rename(tmp, path)) return;
    chown(path, st.st_uid, st.st_gid);
    chmod(path, st.st_mode & 07777);
}

// Root mode's extra configuration. [user] is the desktop user's account name.
// Sudo belongs to the account setup, kestrel-account: once it has run (etc/kestrel/account-done)
// the converter never touches sudoers. Until then, a system with no rule of its own gets the
// by-name rule the converter always wrote (the account has no password; Android's lock screen
// guards the device).
static void root_config(const char *user) {
    char *group = fmt("%s/etc/group", conv_root);
    char *sudoers = fmt("%s/etc/sudoers.d/kestrel", conv_root);
    if (access(fmt("%s/etc/kestrel/account-done", conv_root), F_OK) && access(sudoers, F_OK)) {
        mkdirs(fmt("%s/etc/sudoers.d", conv_root));
        FILE *f = fopen(sudoers, "w");
        if (f) { fprintf(f, "%s ALL=(ALL:ALL) NOPASSWD: ALL\n", user); fclose(f); chown(sudoers, 0, 0); chmod(sudoers, 0440); }
    }
    // Android lets only these groups open internet sockets
    group_with_member(group, "aid_inet", 3003, user);
    group_with_member(group, "aid_net_raw", 3004, user);
    // the lines' other members, as the image shipped them (apt's sandbox user, root)
    const char *extra[] = {"_apt", "root"};
    for (int k = 0; k < 2; k++) { group_with_member(group, "aid_inet", 3003, extra[k]); group_with_member(group, "aid_net_raw", 3004, extra[k]); }
    // new users and groups above the ids Android uses (adduser, useradd)
    char *adduser = fmt("%s/etc/adduser.conf", conv_root);
    if (!has_line_prefix(adduser, "FIRST_UID=20000")) { append_line(adduser, "FIRST_UID=20000\nLAST_UID=29999\nFIRST_GID=20000\nLAST_GID=29999"); }
    char *defs = fmt("%s/etc/login.defs", conv_root);
    if (!has_line_prefix(defs, "UID_MIN\t\t\t20000")) append_line(defs, "UID_MIN\t\t\t20000\nUID_MAX\t\t\t29999\nGID_MIN\t\t\t20000\nGID_MAX\t\t\t29999");
}

static int convert_to_root(const char *real) {
    char st[64];
    state_get(st, sizeof st);
    if (!strcmp(st, "root")) { printf("convert to-root: already in root mode\n"); return 0; }
    if (strcmp(st, "root-records")) {
        resuming = !strcmp(st, "converting-to-root");
        if (!strcmp(st, "converting-to-app")) { fprintf(stderr, "convert: a conversion back is unfinished: run to-app first\n"); return 5; }
        if (!resuming) {
            nftw(real, pass_conflicts, 64, FTW_PHYS | FTW_MOUNT);
            if (n_conflicts) { fprintf(stderr, "convert: %ld file(s) belong to ids Android uses (1000-19999): not converted\n", n_conflicts); return 4; }
        }
        if (state_set("converting-to-root")) { perror("convert: state"); return 1; }
        nftw(real, pass_links, 64, FTW_PHYS | FTW_MOUNT);
        // the chains' own entries go only once every link to them is a real one
        if (n_errors) { printf("convert to-root: %ld errors making hard links: stopped (run again to resume)\n", n_errors); return 3; }
        nftw(real, pass_unchain, 64, FTW_PHYS | FTW_MOUNT | FTW_DEPTH);
        rmdir(fmt("%s/.l2s", real));
        nftw(real, pass_to_root, 64, FTW_PHYS | FTW_MOUNT);
        if (n_errors) { printf("convert to-root: %ld errors: stopped (run again to resume)\n", n_errors); return 3; }
        // the rootfs's own directory is the guest's /: every user goes through it (the app made
        // it 0700, its own)
        chmod(real, 0755);
        if (rewrite_account("passwd", desk_uid, app_uid, 1) || rewrite_account("group", desk_uid, app_uid, 0)) { perror("convert: accounts"); return 3; }
        char user[64];
        account_name(app_uid, user, sizeof user);
        root_config(user);
        if (state_set("root-records")) { perror("convert: state"); return 1; }
    }
    nftw(real, pass_drop, 64, FTW_PHYS | FTW_MOUNT);
    if (state_set("root")) { perror("convert: state"); return 1; }
    printf("convert to-root: %ld entries, %ld hard links made, done\n", n_files, n_links);
    return 0;
}

static int convert_to_app(const char *real) {
    char st[64];
    state_get(st, sizeof st);
    if (!strcmp(st, "trap")) { printf("convert to-app: already in the trap backend's format\n"); return 0; }
    if (!strcmp(st, "converting-to-root")) { fprintf(stderr, "convert: a conversion to root mode is unfinished: run to-root first\n"); return 5; }
    if (!strcmp(st, "root-records")) nftw(real, pass_drop, 64, FTW_PHYS | FTW_MOUNT);
    resuming = !strcmp(st, "converting-to-app");
    if (state_set("converting-to-app")) { perror("convert: state"); return 1; }
    nftw(real, pass_to_app, 64, FTW_PHYS | FTW_MOUNT);
    if (n_errors) { printf("convert to-app: %ld errors: stopped (run again to resume)\n", n_errors); return 3; }
    if (rewrite_account("passwd", app_uid, desk_uid, 1) || rewrite_account("group", app_uid, desk_uid, 0)) { perror("convert: accounts"); return 3; }
    // root mode's preload (kestrel-units writes it): the trap runtime needs none
    unlink(fmt("%s/etc/ld.so.preload", real));
    // the by-name rule of root_config, unless the account setup owns sudo now
    if (access(fmt("%s/etc/kestrel/account-done", real), F_OK)) unlink(fmt("%s/etc/sudoers.d/kestrel", real));
    if (state_set("trap")) { perror("convert: state"); return 1; }
    printf("convert to-app: %ld entries, done\n", n_files);
    return 0;
}

static int convert_main(int argc, char **argv) {
    if (argc >= 3 && !strcmp(argv[2], "renumber")) {
        // (as the app: the trap backend's files are its own)
        if (argc != 6) { fprintf(stderr, "usage: kestrel-run --convert renumber ROOTFS FROM TO\n"); return 2; }
        char real[PATH_MAX];
        if (!realpath(argv[3], real)) { perror("convert: rootfs"); return 1; }
        conv_root = real; conv_root_len = strlen(real);
        renum_from = (uid_t)atol(argv[4]); renum_to = (uid_t)atol(argv[5]);
        nftw(real, pass_renumber, 64, FTW_PHYS | FTW_MOUNT);
        if (rewrite_account("passwd", renum_from, renum_to, 1) || rewrite_account("group", renum_from, renum_to, 0)) { perror("convert: accounts"); return 3; }
        printf("convert renumber: %ld records\n", n_files);
        return n_errors ? 3 : 0;
    }
    if ((argc != 6 && argc != 7) || (strcmp(argv[2], "to-root") && strcmp(argv[2], "to-app"))) {
        fprintf(stderr, "usage: kestrel-run --convert to-root|to-app ROOTFS UID GID [DESKTOP_UID]\n");
        return 2;
    }
    if (getuid() != 0) { fprintf(stderr, "convert: not root\n"); return 1; }
    to_root = !strcmp(argv[2], "to-root");
    char real[PATH_MAX];
    if (!realpath(argv[3], real)) { perror("convert: rootfs"); return 1; }
    conv_root = real; conv_root_len = strlen(real);
    app_uid = (uid_t)atol(argv[4]); app_gid = (gid_t)atol(argv[5]);
    if (argc == 7) desk_uid = (uid_t)atol(argv[6]);
    if (app_uid < 10000) { fprintf(stderr, "convert: %u is not an app uid\n", app_uid); return 2; }
    umask(022);
    return to_root ? convert_to_root(real) : convert_to_app(real);
}
