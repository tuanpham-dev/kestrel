// kestrel-bench: median cost of syscalls inside the guest.
// getpid: never trapped (baseline). getuid: trapped, no path. fstatat: trapped, path translated.
// openat+close: trapped open plus untrapped close.
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sched.h>
#include <sys/wait.h>
#include <spawn.h>
extern char **environ;

static double now_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e9 + t.tv_nsec; }
static int cmp(const void *a, const void *b) { double x = *(double *)a, y = *(double *)b; return (x > y) - (x < y); }

// Cases 12 to 15 (always, in a tree the program makes under /tmp): files below symlinked folders.
static const char *sl_dir = "/tmp/trapbench-links";
static char sl_flink[256], sl_lnk[256], sl_self[256], sl_chain[256], sl_back[256], sl_deep[512];
static void make_links(void) {
    char p[256];
    mkdir(sl_dir, 0755);
    snprintf(p, sizeof p, "%s/real", sl_dir); mkdir(p, 0755);
    snprintf(p, sizeof p, "%s/real/64", sl_dir); mkdir(p, 0755);
    snprintf(p, sizeof p, "%s/real/64/f.svg", sl_dir); close(open(p, O_WRONLY | O_CREAT, 0644));
    snprintf(p, sizeof p, "%s/real/64/g.svg", sl_dir); unlink(p); symlink("f.svg", p);
    snprintf(p, sizeof p, "%s/lnk", sl_dir); unlink(p); symlink("real", p);
    snprintf(p, sizeof p, "%s/real/self", sl_dir); unlink(p); symlink(".", p);
    snprintf(p, sizeof p, "%s/chain", sl_dir); unlink(p); symlink("lnk/self", p);
    snprintf(sl_lnk, sizeof sl_lnk, "%s/lnk/64/f.svg", sl_dir);          /* a symlinked folder */
    snprintf(sl_self, sizeof sl_self, "%s/real/self/64/f.svg", sl_dir);  /* a folder that links to "." (icon themes' actions/actions) */
    snprintf(sl_chain, sizeof sl_chain, "%s/chain/self/64/f.svg", sl_dir); /* links to links */
    {   /* thirty folder links in a row: what gtk-update-icon-cache walks (its recursion follows actions/actions until ELOOP) */
        int n = snprintf(sl_deep, sizeof sl_deep, "%s/real", sl_dir);
        for (int i = 0; i < 30; i++) n += snprintf(sl_deep + n, sizeof sl_deep - n, "/self");
        snprintf(sl_deep + n, sizeof sl_deep - n, "/64/f.svg");
    }
    snprintf(sl_back, sizeof sl_back, "%s/real/self/64/g.svg", sl_dir);  /* the file is a link too */
    snprintf(sl_flink, sizeof sl_flink, "%s/real/64/g.svg", sl_dir);    /* the file is a link, its folder is not */
}

// Cases 8 to 11 (only when set): a file four folders deep in a -B binding and in a -W binding.
static const char *deep_b, *deep_w;

#define ROUNDS 201
#define BATCH 2000
static double median_ns(int which) {
    static double r[ROUNDS];
    struct stat st;
    for (int i = 0; i < ROUNDS; i++) {
        double t0 = now_ns();
        for (int j = 0; j < BATCH; j++) {
            switch (which) {
            case 0: syscall(SYS_getpid); break;
            case 1: syscall(SYS_getuid); break;
            case 2: fstatat(AT_FDCWD, "/usr/lib/os-release", &st, 0); break;
            case 3: close(openat(AT_FDCWD, "/etc/hostname", O_RDONLY)); break;
            case 4: fstatat(AT_FDCWD, "/usr/share/doc/libc6/copyright", &st, 0); break;           /* deep path */
            case 5: fstatat(AT_FDCWD, "/usr/include/kestrel/does/not/exist.h", &st, 0); break;   /* missing file */
            case 6: fstatat(AT_FDCWD, "/lib/aarch64-linux-gnu/libc.so.6", &st, 0); break;      /* through /lib -> usr/lib */
            case 7: fstatat(AT_FDCWD, "/proc/self/status", &st, 0); break;                        /* under a binding */
            case 8: fstatat(AT_FDCWD, deep_b, &st, 0); break;
            case 9: close(openat(AT_FDCWD, deep_b, O_RDONLY)); break;
            case 10: fstatat(AT_FDCWD, deep_w, &st, 0); break;
            case 11: close(openat(AT_FDCWD, deep_w, O_RDONLY)); break;
            case 12: fstatat(AT_FDCWD, sl_lnk, &st, 0); break;
            case 13: fstatat(AT_FDCWD, sl_self, &st, 0); break;
            case 14: fstatat(AT_FDCWD, sl_chain, &st, 0); break;
            case 15: close(openat(AT_FDCWD, sl_self, O_RDONLY)); break;
            case 17: fstatat(AT_FDCWD, sl_deep, &st, 0); break;
            case 16: fstatat(AT_FDCWD, sl_back, &st, 0); break;
            case 18: close(openat(AT_FDCWD, sl_flink, O_RDONLY)); break;      /* a file link in a plain folder (libfoo.so.1) */
            }
        }
        r[i] = (now_ns() - t0) / BATCH;
    }
    qsort(r, ROUNDS, sizeof r[0], cmp);
    return r[ROUNDS / 2];
}

// fork+exec: posix_spawn /bin/true and wait; median over 101 runs (in microseconds).
static double spawn_us(void) {
    static double r[101];
    char *argv[] = {"/bin/true", NULL};
    for (int i = 0; i < 101; i++) {
        pid_t p; double t0 = now_ns();
        if (posix_spawn(&p, "/bin/true", NULL, NULL, argv, environ) == 0) waitpid(p, NULL, 0);
        r[i] = (now_ns() - t0) / 1000;
    }
    qsort(r, 101, sizeof r[0], cmp);
    return r[50];
}

// usage: [TRAPBENCH_ONLY="12 13"] [TRAPBENCH_B=FILE TRAPBENCH_W=FILE] trapbench [CPU]   -- FILEs: guest paths four folders deep in a -B and a -W
// binding (kestrel-run --bind-ro and --bind-ro-guest), for cases 8 to 11. With CPU, pin to that core (0-2 small, 3-6 middle, 7 big on 8 Gen 2/3)
int main(int argc, char **argv) {
    if (argc > 1) {
        cpu_set_t set; CPU_ZERO(&set); CPU_SET(atoi(argv[1]), &set);
        if (sched_setaffinity(0, sizeof set, &set)) perror("sched_setaffinity");
        else printf("pinned to cpu %s\n", argv[1]);
    }
    deep_b = getenv("TRAPBENCH_B"); deep_w = getenv("TRAPBENCH_W");
    const char *names[] = {"getpid (untrapped)", "getuid (trap, no path)", "fstatat (trap, path)", "openat+close (trap, path)",
                           "fstatat deep path", "fstatat missing file", "fstatat via /lib symlink", "fstatat /proc binding",
                           "fstatat deep in -B", "openat+close deep in -B", "fstatat deep in -W", "openat+close deep in -W",
                           "fstatat below symlinked dir", "fstatat below dir link to .", "fstatat below chained links", "openat+close below dir link", "fstatat below links, file link", "fstatat below 30 dir links", "openat+close of a file link"};
    make_links();
    const char *only = getenv("TRAPBENCH_ONLY"); /* e.g. "12 13 17": run those cases only (and not the spawn) */
    for (int k = 0; k < 19; k++) {
        if (k >= 8 && k < 12 && !(deep_b && deep_w)) continue;
        if (only) { char tag[8]; snprintf(tag, sizeof tag, " %d ", k); char all[256]; snprintf(all, sizeof all, " %s ", only); if (!strstr(all, tag)) continue; }
        printf("%-28s %8.0f ns\n", names[k], median_ns(k));
    }
    if (!only) printf("%-28s %8.0f us\n", "spawn+wait /bin/true", spawn_us());
    return 0;
}
