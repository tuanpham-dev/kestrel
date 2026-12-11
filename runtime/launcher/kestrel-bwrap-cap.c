/* Root-mode trampoline for the Flatpak launcher (guest/session/bin/kestrel-bwrap.py).
 *
 * This kernel has no user namespaces, so in root mode the launcher cannot unshare a mount
 * namespace as the desktop user (no CAP_SYS_ADMIN). This binary carries file capabilities
 * (cap_sys_admin,cap_sys_chroot+ep, applied by the root stage at each root session start);
 * it raises both to ambient and execs the launcher as the same user, with fds, SELinux
 * context and credentials untouched. Ambient capabilities survive exec of the uncapped
 * python3; the launcher drops them again before running the app.
 *
 * Security rules: the script path is fixed here, never taken from argv (argv passes
 * straight through to the script); python3 runs with a cleaned environment built below
 * (python is not file-capped, so AT_SECURE does not strip PYTHONPATH-like variables from an
 * inherited environment; none is inherited here); KESTREL_BWRAP_CAPPED=1 is the re-exec guard (set here,
 * checked by the launcher, so a cap-less copy cannot loop).
 */
#define _GNU_SOURCE
#include <linux/capability.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <unistd.h>

#define LAUNCHER "/opt/kestrel/tools/libexec/kestrel-bwrap.py"

static void raise_ambient(int cap) {
    struct __user_cap_header_struct hdr = { _LINUX_CAPABILITY_VERSION_3, 0 };
    struct __user_cap_data_struct data[2];
    memset(data, 0, sizeof data);
    if (syscall(SYS_capget, &hdr, data) == 0) {
        data[CAP_TO_INDEX(cap)].inheritable |= CAP_TO_MASK(cap);
        if (syscall(SYS_capset, &hdr, data) < 0)
            perror("capset(inheritable)");
    } else {
        perror("capget");
    }
    if (prctl(PR_CAP_AMBIENT, PR_CAP_AMBIENT_RAISE, cap, 0, 0) < 0)
        perror("prctl(PR_CAP_AMBIENT_RAISE)");
}

int main(int argc, char **argv) {
    raise_ambient(CAP_SYS_ADMIN);
    raise_ambient(CAP_SYS_CHROOT);
    char *envp[] = {
        "PATH=/usr/bin:/bin",
        "LANG=C.UTF-8",
        "KESTREL_BWRAP_CAPPED=1",
        NULL,
    };
    char **nargv = malloc(sizeof(char *) * (size_t)(argc + 3));
    if (!nargv) return 1;
    nargv[0] = "python3";
    nargv[1] = "-I";
    nargv[2] = LAUNCHER;
    for (int i = 1; i < argc; i++) nargv[i + 2] = argv[i];
    nargv[argc + 2] = NULL;
    // the same two paths guest/session/bin/kestrel-bwrap searches (Debian and Ubuntu have the first)
    const char *py = access("/usr/bin/python3", X_OK) == 0 ? "/usr/bin/python3" : "/usr/local/bin/python3";
    execve(py, nargv, envp);
    perror(py);
    return 1;
}
