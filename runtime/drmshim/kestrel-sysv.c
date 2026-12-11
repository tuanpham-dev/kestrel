// SysV shared memory for root mode: the tablet's kernel has no CONFIG_SYSVIPC, so
// shmget() and friends fail with ENOSYS, and PostgreSQL (its interlock segment) and some X11
// programs (MIT-SHM) need them. Emulated here with files in /dev/shm (the session's tmpfs),
// only when the kernel has no SysV IPC. Part of libkestrel-root.so (LD_PRELOAD in root mode).
//
//   /dev/shm/.kestrel-sysv/id-N          the segment (its size is the file's)
//   /dev/shm/.kestrel-sysv/key-HEX -> id-N   a keyed segment's name
//   /dev/shm/.kestrel-sysv/rm-N          IPC_RMID was asked: removed when the last detaches
// Every attachment holds a shared flock on its segment's file, so "attached anywhere" is known
// (shm_nattch is 1 or 0, enough for PostgreSQL's orphan check), and a removed segment stays
// attachable by id until nothing has it, as on Linux (the MIT-SHM pattern: attach, RMID, the X
// server attaches).
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/shm.h>
#include <sys/stat.h>
#include <sys/file.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#define DIR_ "/dev/shm/.kestrel-sysv"

static int emulate(void) {
    static int state; // 0 unknown, 1 kernel has it, 2 emulate
    if (!state) {
        long r = syscall(SYS_shmctl, 0, IPC_INFO, NULL);
        state = (r < 0 && errno == ENOSYS) ? 2 : 1;
    }
    return state == 2;
}

static void ensure_dir(void) {
    if (mkdir(DIR_, 01777) == 0) chmod(DIR_, 01777);
}

static void id_path(int id, char *out, size_t n) { snprintf(out, n, DIR_ "/id-%d", id); }

// A new segment file: its id
static int new_segment(size_t size, int mode) {
    ensure_dir();
    unsigned seed = (unsigned)(getpid() ^ time(NULL));
    for (int tries = 0; tries < 1000; tries++) {
        int id = (int)(rand_r(&seed) & 0x3fffffff) + 1;
        char p[64];
        id_path(id, p, sizeof p);
        int fd = open(p, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, mode & 0777);
        if (fd < 0) { if (errno == EEXIST) continue; return -1; }
        fchmod(fd, mode & 0777);
        if (ftruncate(fd, (off_t)size)) { int e = errno; close(fd); unlink(p); errno = e; return -1; }
        close(fd);
        return id;
    }
    errno = ENOSPC;
    return -1;
}

static int keyed(key_t key) {
    char k[64], t[64];
    snprintf(k, sizeof k, DIR_ "/key-%x", (unsigned)key);
    ssize_t n = readlink(k, t, sizeof t - 1);
    if (n <= 0) return -1;
    t[n] = 0;
    int id = 0; // "id-N": atoi by hand (atoi links __isoc23_strtol, glibc 2.38; this preload must load on 2.35)
    {
        const char *q = t + 3;
        int neg = (*q == '-');
        int v = 0, any = 0;
        for (q += neg; *q >= '0' && *q <= '9'; q++) { v = v * 10 + (*q - '0'); any = 1; }
        id = any ? (neg ? -v : v) : 0;
    }
    char p[64];
    id_path(id, p, sizeof p);
    if (access(p, F_OK)) {
        // removed meanwhile: the stale name goes, unless another process just made it again
        char t2[64];
        ssize_t m = readlink(k, t2, sizeof t2 - 1);
        if (m == n && !memcmp(t, t2, n)) unlink(k);
        return -1;
    }
    return id;
}

int shmget(key_t key, size_t size, int flags) {
    if (!emulate()) return (int)syscall(SYS_shmget, key, size, flags);
    for (int round = 0; round < 3; round++) {
        if (key != IPC_PRIVATE) {
            int id = keyed(key);
            if (id >= 0) {
                if ((flags & IPC_CREAT) && (flags & IPC_EXCL)) { errno = EEXIST; return -1; }
                struct stat st;
                char p[64];
                id_path(id, p, sizeof p);
                if (stat(p, &st)) continue;
                if ((size_t)st.st_size < size) { errno = EINVAL; return -1; }
                return id;
            }
            if (!(flags & IPC_CREAT)) { errno = ENOENT; return -1; }
        }
        if (size == 0) { errno = EINVAL; return -1; }
        int id = new_segment(size, flags);
        if (id < 0 || key == IPC_PRIVATE) return id;
        char k[64], t[32];
        snprintf(k, sizeof k, DIR_ "/key-%x", (unsigned)key);
        snprintf(t, sizeof t, "id-%d", id);
        if (symlink(t, k) == 0) return id;
        // another process made the key first: use its segment
        char p[64];
        id_path(id, p, sizeof p);
        unlink(p);
    }
    errno = EAGAIN;
    return -1;
}

static struct { void *addr; size_t size; int fd; int id; } maps[256];

// Nothing attached anywhere: a probe's exclusive lock succeeds
static int unattached(int id) {
    char p[64];
    id_path(id, p, sizeof p);
    int fd = open(p, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return 0;
    int free_ = flock(fd, LOCK_EX | LOCK_NB) == 0;
    close(fd);
    return free_;
}

// A removed segment nothing has any more: gone
static void reap(int id) {
    char p[64], r[64];
    snprintf(r, sizeof r, DIR_ "/rm-%d", id);
    if (access(r, F_OK) || !unattached(id)) return;
    id_path(id, p, sizeof p);
    unlink(p);
    unlink(r);
}
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

void *shmat(int id, const void *addr, int flags) {
    if (!emulate()) return (void *)syscall(SYS_shmat, id, addr, flags);
    char p[64];
    id_path(id, p, sizeof p);
    int ro = flags & SHM_RDONLY;
    int fd = open(p, (ro ? O_RDONLY : O_RDWR) | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) { errno = errno == ENOENT ? EINVAL : errno; return (void *)-1; }
    struct stat st;
    if (fstat(fd, &st)) { close(fd); return (void *)-1; }
    size_t size = (size_t)st.st_size;
    if (addr && (flags & SHM_RND)) addr = (void *)((unsigned long)addr & ~(SHMLBA - 1));
    // a given address replaces nothing there, unless SHM_REMAP (as the kernel: EINVAL)
    int fixed = addr ? ((flags & SHM_REMAP) ? MAP_FIXED : MAP_FIXED_NOREPLACE) : 0;
    pthread_mutex_lock(&lock);
    int slot = -1;
    for (int i = 0; i < 256; i++) if (!maps[i].addr) { slot = i; break; }
    if (slot < 0) { pthread_mutex_unlock(&lock); close(fd); errno = EMFILE; return (void *)-1; }
    void *m = mmap((void *)addr, size, PROT_READ | (ro ? 0 : PROT_WRITE), MAP_SHARED | fixed, fd, 0);
    if (m == MAP_FAILED) { int e = errno; pthread_mutex_unlock(&lock); close(fd); errno = e == EEXIST ? EINVAL : e; return (void *)-1; }
    flock(fd, LOCK_SH); // attached (kept until shmdt or exit)
    maps[slot].addr = m; maps[slot].size = size; maps[slot].fd = fd; maps[slot].id = id;
    pthread_mutex_unlock(&lock);
    return m;
}

int shmdt(const void *addr) {
    if (!emulate()) return (int)syscall(SYS_shmdt, addr);
    pthread_mutex_lock(&lock);
    for (int i = 0; i < 256; i++) {
        if (maps[i].addr == addr) {
            size_t size = maps[i].size;
            int fd = maps[i].fd, id = maps[i].id;
            maps[i].addr = NULL;
            pthread_mutex_unlock(&lock);
            int r = munmap((void *)addr, size);
            close(fd); // its lock with it
            reap(id);
            return r;
        }
    }
    pthread_mutex_unlock(&lock);
    errno = EINVAL;
    return -1;
}

static void unlink_keys_of(int id) {
    DIR *d = opendir(DIR_);
    if (!d) return;
    struct dirent *e;
    char want[32], k[300], t[64];
    snprintf(want, sizeof want, "id-%d", id);
    while ((e = readdir(d))) {
        if (strncmp(e->d_name, "key-", 4)) continue;
        snprintf(k, sizeof k, DIR_ "/%s", e->d_name);
        ssize_t n = readlink(k, t, sizeof t - 1);
        if (n > 0) { t[n] = 0; if (!strcmp(t, want)) unlink(k); }
    }
    closedir(d);
}

int shmctl(int id, int cmd, struct shmid_ds *buf) {
    if (!emulate()) return (int)syscall(SYS_shmctl, id, cmd, buf);
    char p[64];
    id_path(id, p, sizeof p);
    struct stat st;
    switch (cmd) {
    case IPC_RMID: {
        if (access(p, F_OK)) { errno = EINVAL; return -1; }
        unlink_keys_of(id); // a new shmget() of the key makes another segment at once
        char r[64];
        snprintf(r, sizeof r, DIR_ "/rm-%d", id);
        int fd = open(r, O_WRONLY | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd >= 0) close(fd);
        reap(id); // nothing attached: gone now
        return 0;
    }
    case IPC_STAT:
    case SHM_STAT:
        if (stat(p, &st)) { errno = EINVAL; return -1; }
        if (buf) {
            memset(buf, 0, sizeof *buf);
            buf->shm_segsz = (size_t)st.st_size;
            buf->shm_perm.uid = buf->shm_perm.cuid = st.st_uid;
            buf->shm_perm.gid = buf->shm_perm.cgid = st.st_gid;
            buf->shm_perm.mode = st.st_mode & 0777;
            buf->shm_ctime = st.st_ctime;
            buf->shm_nattch = unattached(id) ? 0 : 1;
        }
        return 0;
    case IPC_SET:
        if (!buf) { errno = EFAULT; return -1; }
        if (chmod(p, buf->shm_perm.mode & 0777)) { errno = errno == ENOENT ? EINVAL : errno; return -1; }
        return 0;
    default:
        errno = EINVAL;
        return -1;
    }
}
