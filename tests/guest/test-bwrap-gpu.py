#!/usr/bin/env python3
"""Self-test for guest/session/bin/kestrel-bwrap.py's GPU decisions.

Runs on a PC with no device: loads the launcher as a module (nothing runs on import),
points its path constants at temporary folders with fake Mesa trees, fake runtime
libraries (text files; elf_exports replaced by a reader of that format) and fake
session state, then checks gpu_plan/env/try_bind/translation decisions case by case.
Exits 1 naming the failing case; prints the case count and the launcher's added
import time on success.
"""
import importlib.util
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
spec = importlib.util.spec_from_file_location("kestrel_bwrap", os.path.join(REPO, "guest/session/bin/kestrel-bwrap.py"))
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

ORIG = {"MESA": m.MESA, "TOOLS_LIB": m.TOOLS_LIB, "RUN": m.RUN, "elf_exports": m.elf_exports,
        "pwd": m.pwd, "libc": m.libc, "root": getattr(m, "root", None)}


def fake_elf_exports(path):
    try:
        text = open(path).read()
    except OSError:
        return None
    if text.strip() == "BROKEN":
        return None
    defined, versions = set(), set()
    for line in text.splitlines():
        if line.startswith("def "):
            defined.add(line[4:].strip())
        elif line.startswith("verdef "):
            versions.add(line[7:].strip())
    return defined, versions


class FakeLibc:
    def __init__(self):
        self.calls = []

    def mount(self, src, dst, fstype, flags, data):
        self.calls.append(("mount", os.fsdecode(src), os.fsdecode(dst)))
        return 0

    def prctl(self, *a):
        self.calls.append(("prctl",) + a)
        return 0

    def syscall(self, *a):
        self.calls.append(("syscall",) + a)
        return 0

    def unshare(self, flags):
        self.calls.append(("unshare", flags))
        return 0

    def chroot(self, path):
        self.calls.append(("chroot", os.fsdecode(path)))
        return 0


class FakePwd:
    def __init__(self, home):
        self._home = home

    def getpwuid(self, uid):
        return type("Pw", (), {"pw_dir": self._home})()


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(text)


def make_socket(path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    s = socket.socket(socket.AF_UNIX)
    s.bind(path)
    s.close()


def needs_text(libs, syms, vers):
    out = [f"lib {x}" for x in libs] + [f"sym {x}" for x in syms] + [f"ver {a} {b}" for a, b in vers]
    return "\n".join(out) + "\n"


# The default fixture: current needs fit, compat needs less.
CUR_NEEDS = (["libc.so.6", "libx.so.1"], ["malloc", "xcb_new"], [("libc.so.6", "GLIBC_2.34")])
COMPAT_NEEDS = (["libc.so.6"], ["malloc"], [("libc.so.6", "GLIBC_2.35")])
CUR_LIBS = {"libc.so.6": ({"malloc"}, {"GLIBC_2.34", "GLIBC_2.35"}), "libx.so.1": ({"xcb_new"}, set()),
            "libva.so.2": (set(), set())}


def setup(tmp, *, session="gpu=on\nbackend=trap\nrootfs=/data/user/0/app.kestrel.linux/files/s-x\n",
          switch=None, cur=True, compat=True, alloc=True, video=True, driver=True,
          libs=None, cur_needs=CUR_NEEDS, compat_needs=COMPAT_NEEDS, runtime_name="runtime1",
          venus=False, vtest=True, manifest=True, node=True):
    mesa = os.path.join(tmp, "mesa")
    run = os.path.join(tmp, "run")
    tools = os.path.join(tmp, "tools")
    home = os.path.join(tmp, "home")
    for d in (mesa, run, tools, home):
        os.makedirs(d, exist_ok=True)
    write(os.path.join(mesa, "MANIFEST"), "fake-manifest\n")
    if cur:
        write(os.path.join(mesa, "FLATPAK-NEEDS"), needs_text(*cur_needs))
    if compat:
        write(os.path.join(mesa, "compat", "FLATPAK-NEEDS"), needs_text(*compat_needs))
    if venus and session is not None:
        session += "driver=venus\n"
    if venus and manifest:
        for tree in (mesa, os.path.join(mesa, "compat")):
            write(os.path.join(tree, "share/vulkan/icd.d/virtio_icd.aarch64.json"), "{}")
    if venus and vtest:
        make_socket(os.path.join(run, "venus-vtest"))
    if session is not None:
        write(os.path.join(run, "session-mode"), session)
    if switch is not None:
        write(os.path.join(run, "flatpak-gpu"), switch)
    if alloc:
        make_socket(os.path.join(run, "kestrel-alloc"))
    if video:
        make_socket(os.path.join(run, "kestrel-video"))
    if driver:
        write(os.path.join(tools, "dri", "kestrel_drv_video.so"), "fake-driver")
    runtime = os.path.join(tmp, runtime_name)
    libdir = os.path.join(runtime, "lib", "aarch64-linux-gnu")
    os.makedirs(libdir, exist_ok=True)
    for soname, (defines, vers) in (libs if libs is not None else CUR_LIBS).items():
        body = "".join(f"def {x}\n" for x in sorted(defines)) + "".join(f"verdef {x}\n" for x in sorted(vers))
        write(os.path.join(libdir, soname), body if body else "BROKEN" if soname == "broken.so" else "")
    m.MESA, m.TOOLS_LIB, m.RUN = mesa, tools, run
    m.VA_NODE = os.path.join(tmp, "dev", "dri", "renderD128")  # the video entry's display node (a plain file here)
    if node:
        write(m.VA_NODE, "")
    m.elf_exports = fake_elf_exports
    m.pwd = FakePwd(home)
    m._HOOKS = {}
    m._ROOTFS_PREFIX = ""
    ops = [("--ro-bind", [runtime, "/usr"], None)]
    env = {"FLATPAK_ID": "org.test.App", "PATH": "/usr/bin:/bin"}
    return {"tmp": tmp, "mesa": mesa, "run": run, "tools": tools, "home": home,
            "runtime": runtime, "ops": ops, "env": env}


def plan(ctx, env_extra=None, command=("glxinfo",)):
    env = dict(ctx["env"])
    if env_extra:
        env.update(env_extra)
    return m.gpu_plan(ctx["ops"], env, list(command))


CASES = []


def case(fn):
    CASES.append((fn.__name__, fn))
    return fn


@case
def session_without_gpu(tmp):
    ctx = setup(tmp, session="gpu=off\nbackend=trap\n")
    p = plan(ctx)
    assert p["mode"] == "software" and not p["notify"], p


@case
def session_mode_missing(tmp):
    ctx = setup(tmp, session=None)
    p = plan(ctx)
    assert p["mode"] == "software" and not p["notify"], p


@case
def switch_off(tmp):
    ctx = setup(tmp, switch="off\n")
    p = plan(ctx)
    assert p["mode"] == "software" and not p["notify"], p


@case
def per_app_opt_out(tmp):
    ctx = setup(tmp)
    p = plan(ctx, {"KESTREL_FLATPAK_GPU": "0"})
    assert p["mode"] == "software" and not p["notify"], p


@case
def tree_missing(tmp):
    ctx = setup(tmp, cur=False)
    p = plan(ctx)
    assert p["mode"] == "software" and not p["notify"], p


@case
def alloc_socket_missing(tmp):
    ctx = setup(tmp, alloc=False)
    p = plan(ctx)
    assert p["mode"] == "software" and not p["notify"], p


@case
def fits_current(tmp):
    ctx = setup(tmp, runtime_name="weird-future-name")
    p = plan(ctx)
    assert p["mode"] == "gpu" and p["tree"] == ctx["mesa"] and p["cls"] == "current", p


@case
def fits_compat_only(tmp):
    libs = {"libc.so.6": ({"malloc"}, {"GLIBC_2.35"})}
    ctx = setup(tmp, libs=libs)
    p = plan(ctx)
    assert p["mode"] == "gpu" and p["tree"] == ctx["mesa"] + "/compat" and not p["notify"], p


@case
def fits_neither(tmp):
    libs = {"libc.so.6": (set(), {"GLIBC_2.35"})}
    ctx = setup(tmp, libs=libs)
    p = plan(ctx)
    assert p["mode"] == "software" and p["notify"] and p["cls"] == "neither", p
    assert p["reason"] == "neither:sym malloc", p  # the first missing library or function is named


@case
def neither_named_2308(tmp):
    libs = {"libc.so.6": (set(), {"GLIBC_2.35"})}
    ctx = setup(tmp, libs=libs, runtime_name="23.08")
    p = plan(ctx)
    assert p["mode"] == "software" and p["notify"] and p["cls"] == "neither", p
    assert p["reason"] == "neither:sym malloc", p


@case
def compat_tree_missing(tmp):
    # current does not fit (libx absent) and the compat tree is not shipped: software, no notice
    libs = {"libc.so.6": ({"malloc"}, {"GLIBC_2.35"})}
    ctx = setup(tmp, compat=False, libs=libs)
    p = plan(ctx)
    assert p["mode"] == "software" and not p["notify"] and p["cls"] == "error", p
    assert p["reason"] == "fit-error:compat-needs", p


@case
def unreadable_library(tmp):
    libs = {"libc.so.6": ({"malloc"}, {"GLIBC_2.34", "GLIBC_2.35"}), "libx.so.1": (set(), set())}
    ctx = setup(tmp, libs=libs)
    write(os.path.join(ctx["runtime"], "lib/aarch64-linux-gnu/libx.so.1"), "BROKEN")
    p = plan(ctx)
    assert p["mode"] == "software" and not p["notify"], p
    cache_dir = os.path.join(ctx["home"], ".cache/kestrel/flatpak-fit")
    assert not os.path.exists(cache_dir) or not os.listdir(cache_dir), "error result was cached"


@case
def video_driver_missing(tmp):
    ctx = setup(tmp, driver=False)
    p = plan(ctx)
    assert p["mode"] == "gpu" and p["video"] is False, p


@case
def video_socket_missing(tmp):
    ctx = setup(tmp, video=False)
    p = plan(ctx)
    assert p["mode"] == "gpu" and p["video"] is False, p


@case
def helper_commands(tmp):
    ctx = setup(tmp)
    for cmd in (["ldconfig"], ["/usr/bin/xdg-dbus-proxy"]):
        p = plan(ctx, command=cmd)
        assert p["mode"] == "software" and not p["notify"], (cmd, p)


@case
def no_flatpak_id(tmp):
    ctx = setup(tmp)
    env = dict(ctx["env"])
    del env["FLATPAK_ID"]
    p = m.gpu_plan(ctx["ops"], env, ["glxinfo"])
    assert p["mode"] == "software" and not p["notify"], p


@case
def root_preload_keeps_app_value(tmp):
    ctx = setup(tmp, session="gpu=on\nbackend=root\nrootfs=/data/user/0/app.kestrel.linux/files/s-x\n")
    p = plan(ctx, {"LD_PRELOAD": "/app/lib/pre.so"})
    assert p["root"] is True, p
    e = m.env_gpu(ctx["env"] | {"LD_PRELOAD": "/app/lib/pre.so"}, p)
    assert e["LD_PRELOAD"] == ctx["tools"] + "/libkestrel-root.so:/app/lib/pre.so", e["LD_PRELOAD"]


@case
def app_libpath_kept_after(tmp):
    ctx = setup(tmp)
    p = plan(ctx)
    e = m.env_gpu({"LD_LIBRARY_PATH": "/app/lib"}, p)
    assert e["LD_LIBRARY_PATH"].endswith(":/app/lib"), e["LD_LIBRARY_PATH"]
    assert e["LD_LIBRARY_PATH"].startswith(ctx["mesa"] + "/lib/aarch64-linux-gnu:"), e["LD_LIBRARY_PATH"]


@case
def gpu_env_columns(tmp):
    ctx = setup(tmp)
    p = plan(ctx)
    e = m.env_gpu({}, p)
    t = ctx["mesa"]
    expect = {
        "VK_DRIVER_FILES": t + "/share/vulkan/icd.d/freedreno_icd.aarch64.json",
        "__EGL_VENDOR_LIBRARY_FILENAMES": t + "/share/glvnd/egl_vendor.d/50_kestrel.json",
        "DRIRC_CONFIGDIR": t + "/share/drirc.d",
        "__GLX_VENDOR_LIBRARY_NAME": "kestrel",
        "MESA_LOADER_DRIVER_OVERRIDE": "zink",
        "GALLIUM_DRIVER": "zink",
        "KESTREL_ALLOC_SOCKET": m.SOCK_DIR + "/kestrel-alloc",
        "LIBVA_DRIVER_NAME": "kestrel",
        "LIBVA_DRIVERS_PATH": ctx["tools"] + "/dri",
        "KESTREL_VIDEO_SOCKET": m.SOCK_DIR + "/kestrel-video",
    }
    for k, v in expect.items():
        assert e.get(k) == v, (k, e.get(k))
    assert "LIBGL_ALWAYS_SOFTWARE" not in e
    assert "LD_PRELOAD" not in e


@case
def software_env_exact(tmp):
    got = m.env_software({
        "VK_DRIVER_FILES": "/x", "__EGL_VENDOR_LIBRARY_FILENAMES": "/y", "DRIRC_CONFIGDIR": "/z",
        "__GLX_VENDOR_LIBRARY_NAME": "kestrel", "MESA_LOADER_DRIVER_OVERRIDE": "zink",
        "GALLIUM_DRIVER": "zink", "KESTREL_ALLOC_SOCKET": "/run/kestrel/kestrel-alloc",
        "LIBVA_DRIVER_NAME": "kestrel", "LIBVA_DRIVERS_PATH": "/dri",
        "KESTREL_VIDEO_SOCKET": "/run/kestrel/kestrel-video",
        "LD_LIBRARY_PATH": "/opt/kestrel/mesa/lib/aarch64-linux-gnu:/app/lib",
        "LD_PRELOAD": "/opt/kestrel/tools/lib/libkestrel-root.so:/app/pre.so",
        "KEEP": "1",
    })
    expect = {
        "GALLIUM_DRIVER": "llvmpipe", "LIBGL_ALWAYS_SOFTWARE": "1",
        "LD_LIBRARY_PATH": "/app/lib", "LD_PRELOAD": "/app/pre.so", "KEEP": "1",
    }
    assert got == expect, got


@case
def try_bind_refuses_protected(tmp):
    ctx = setup(tmp)
    fake = FakeLibc()
    m.libc = fake
    m.root = os.path.join(tmp, "tree")
    os.makedirs(m.root, exist_ok=True)
    m.bound = []
    src = os.path.join(tmp, "srcfile")
    write(src, "x")
    assert m.try_bind(src, "/usr/x") is False
    assert m.try_bind(src, "/app/x") is False
    assert m.try_bind(src, "/usr") is False
    assert fake.calls == [], fake.calls


@case
def try_bind_below_existing_same(tmp):
    ctx = setup(tmp)
    fake = FakeLibc()
    m.libc = fake
    m.root = os.path.join(tmp, "tree")
    os.makedirs(m.root, exist_ok=True)
    m.bound = ["/opt"]
    srcdir = os.path.join(tmp, "mesasrc")
    os.makedirs(srcdir)
    destdir = os.path.join(m.root, "opt/kestrel/mesa")
    os.makedirs(os.path.dirname(destdir), exist_ok=True)
    os.symlink(srcdir, destdir)
    assert m.try_bind(srcdir, "/opt/kestrel/mesa") is True
    assert fake.calls == [], fake.calls


@case
def try_bind_below_existing_different(tmp):
    ctx = setup(tmp)
    fake = FakeLibc()
    m.libc = fake
    m.root = os.path.join(tmp, "tree")
    os.makedirs(m.root, exist_ok=True)
    m.bound = ["/opt"]
    srcdir = os.path.join(tmp, "mesasrc")
    other = os.path.join(tmp, "other")
    os.makedirs(srcdir)
    os.makedirs(other)
    destdir = os.path.join(m.root, "opt/kestrel/mesa")
    os.makedirs(os.path.dirname(destdir), exist_ok=True)
    os.symlink(other, destdir)
    assert m.try_bind(srcdir, "/opt/kestrel/mesa") is False
    assert fake.calls == [], fake.calls


@case
def try_bind_symlink_component_refused(tmp):
    ctx = setup(tmp)
    fake = FakeLibc()
    m.libc = fake
    m.root = os.path.join(tmp, "tree")
    os.makedirs(m.root, exist_ok=True)
    m.bound = []
    srcdir = os.path.join(tmp, "mesasrc")
    os.makedirs(srcdir)
    os.symlink(tmp, os.path.join(m.root, "opt"))
    assert m.try_bind(srcdir, "/opt/kestrel/mesa") is False
    assert fake.calls == [], fake.calls


@case
def try_bind_happy_path(tmp):
    ctx = setup(tmp)
    fake = FakeLibc()
    m.libc = fake
    m.root = os.path.join(tmp, "tree")
    os.makedirs(m.root, exist_ok=True)
    m.bound = []
    srcdir = os.path.join(tmp, "mesasrc")
    os.makedirs(srcdir)
    assert m.try_bind(srcdir, "/opt/kestrel/mesa") is True
    assert len(fake.calls) == 1 and fake.calls[0][0] == "mount", fake.calls
    assert fake.calls[0][2] == os.path.join(m.root, "opt/kestrel/mesa"), fake.calls
    assert m.bound == ["/opt/kestrel/mesa"]


@case
def software_no_changes(tmp):
    ctx = setup(tmp, session=None)
    ops_before = [tuple([a, list(v), p]) for a, v, p in ctx["ops"]]
    cmd = ["glxinfo"]
    p = m.gpu_plan(ctx["ops"], dict(ctx["env"]), cmd)
    assert p["mode"] == "software", p
    assert [(a, list(v), p2) for a, v, p2 in ctx["ops"]] == ops_before
    assert cmd == ["glxinfo"]


@case
def cache_under_pwd_home(tmp):
    ctx = setup(tmp)
    env = dict(ctx["env"])
    env["HOME"] = os.path.join(tmp, "bogus-home")
    env["XDG_CACHE_HOME"] = os.path.join(tmp, "bogus-cache")
    p = m.gpu_plan(ctx["ops"], env, ["glxinfo"])
    assert p["mode"] == "gpu", p
    cache_dir = os.path.join(ctx["home"], ".cache/kestrel/flatpak-fit")
    assert os.path.isdir(cache_dir) and os.listdir(cache_dir), "no cache under pwd home"
    assert not os.path.exists(env["XDG_CACHE_HOME"]), "cache leaked to env home"


@case
def hide_lib_hook(tmp):
    ctx = setup(tmp)
    m._HOOKS = {"hide-lib": "libc.so.6"}
    p = plan(ctx)
    assert p["mode"] == "software" and p["notify"], p
    cache_dir = os.path.join(ctx["home"], ".cache/kestrel/flatpak-fit")
    assert not os.path.exists(cache_dir) or not os.listdir(cache_dir), "hide-lib result was cached"


@case
def root_reexec_decision(tmp):
    old = os.environ.pop("KESTREL_BWRAP_CAPPED", None)
    try:
        assert m._helper_argv({"backend": "root"}, ["--args", "3"]) == [m._HELPER, "--args", "3"]
        assert m._helper_argv({"backend": "trap"}, ["--args", "3"]) is None
        assert m._helper_argv({}, ["--args", "3"]) is None
        os.environ["KESTREL_BWRAP_CAPPED"] = "1"
        assert m._helper_argv({"backend": "root"}, ["--args", "3"]) is None
    finally:
        if old is None:
            os.environ.pop("KESTREL_BWRAP_CAPPED", None)
        else:
            os.environ["KESTREL_BWRAP_CAPPED"] = old


@case
def caps_drop_order(tmp):
    fake = FakeLibc()
    m.libc = fake
    m._drop_caps()
    kinds = [c[0] for c in fake.calls]
    assert kinds == ["prctl", "syscall", "prctl"], fake.calls
    assert fake.calls[0][1] == 47 and fake.calls[0][2] == 4, fake.calls  # ambient clear-all first
    assert fake.calls[1][1] == 91, fake.calls  # SYS_capset on arm64 (126 would be sched_get_priority_min)
    assert fake.calls[2][1] == 38, fake.calls  # then PR_SET_NO_NEW_PRIVS


def _run_main_child(tmp, capped, parent=False):
    """Runs main() down its sandbox-child path: fork reports 0, the tree build and the final
    exec are faked, so the child's finish sequence (build, caps drop, seccomp, exec) is recorded.
    With parent=True, fork reports a pid instead: the waiting parent's own caps drop is recorded."""
    setup(tmp, session="gpu=off\nbackend=trap\nrootfs=/data/x\n")
    fake = FakeLibc()
    saved = {k: getattr(m, k, None) for k in ("libc", "build", "install_filters", "TOP", "root")}
    saved_fork, saved_execve = m.os.fork, m.os.execve
    old_argv = sys.argv
    old_cap = os.environ.pop("KESTREL_BWRAP_CAPPED", None)
    old_sig = {s: signal.getsignal(s) for s in m.FORWARDED}
    execs = []

    def fake_execve(prog, argv, env):
        execs.append((prog, list(argv)))
        raise SystemExit(0)

    m.libc = fake
    m.build = lambda: None
    m.install_filters = lambda: None
    m.TOP = os.path.join(tmp, "top")
    m.os.fork = (lambda: 4242) if parent else (lambda: 0)
    m.os.execve = fake_execve
    if capped:
        os.environ["KESTREL_BWRAP_CAPPED"] = "1"
    sys.argv = ["kestrel-bwrap.py", "--", "true"]
    try:
        try:
            m.main()
        except SystemExit:
            pass
    finally:
        for s, h in old_sig.items():
            if h is not None:
                signal.signal(s, h)
        sys.argv = old_argv
        m.os.fork, m.os.execve = saved_fork, saved_execve
        for k, v in saved.items():
            setattr(m, k, v)
        fd = getattr(m, "lock_fd", None)
        if isinstance(fd, int):
            try:
                os.close(fd)
            except OSError:
                pass
        m.lock_fd = None
        if old_cap is None:
            os.environ.pop("KESTREL_BWRAP_CAPPED", None)
        else:
            os.environ["KESTREL_BWRAP_CAPPED"] = old_cap
    return fake.calls, execs


@case
def capped_child_drops_before_exec(tmp):
    calls, execs = _run_main_child(tmp, capped=True)
    assert [c[0] for c in calls] == ["prctl", "syscall", "prctl"], calls
    assert calls[0][1] == 47 and calls[0][2] == 4, calls  # ambient clear-all
    assert calls[1][1] == 91, calls  # capset zeroes permitted/effective/inheritable
    assert calls[2][1] == 38 and calls[2][2] == 1, calls  # no_new_privs
    assert len(execs) == 1 and execs[0][0].endswith("/true") and execs[0][1] == ["true"], execs


@case
def uncapped_child_never_drops(tmp):
    calls, execs = _run_main_child(tmp, capped=False)
    assert calls == [], calls  # trap mode's start never reaches the caps code
    assert len(execs) == 1, execs


@case
def parent_drops_after_fork(tmp):
    calls, execs = _run_main_child(tmp, capped=True, parent=True)
    assert execs == [], execs  # the parent never starts a command
    assert [c[0] for c in calls] == ["prctl", "syscall", "prctl"], calls
    assert calls[0][1] == 47 and calls[0][2] == 4, calls
    assert calls[1][1] == 91, calls


@case
def helper_reexec_in_main(tmp):
    ctx = setup(tmp, session="gpu=on\nbackend=root\nrootfs=/data/user/0/app.kestrel.linux/files/s-x\n")
    old_argv = sys.argv
    old_execv = m.os.execv
    old_cap = os.environ.pop("KESTREL_BWRAP_CAPPED", None)
    calls = []

    def fake_execv(path, argv):
        calls.append((path, list(argv)))
        raise SystemExit(0)

    m.os.execv = fake_execv
    sys.argv = ["kestrel-bwrap.py", "--ro-bind", ctx["runtime"], "/usr", "--", "true"]
    try:
        try:
            m.main()
        except SystemExit:
            pass
    finally:
        sys.argv = old_argv
        m.os.execv = old_execv
        if old_cap is not None:
            os.environ["KESTREL_BWRAP_CAPPED"] = old_cap
    assert calls == [(m._HELPER, [m._HELPER, "--ro-bind", ctx["runtime"], "/usr", "--", "true"])], calls


@case
def path_translation(tmp):
    m._ROOTFS_PREFIX = "/data/user/0/app.kestrel.linux/files/s-x"
    assert m._translate("/data/user/0/app.kestrel.linux/files/s-x/home/k") == "/home/k"
    # the /data/data/<pkg> alias form Flatpak's fd readlinks actually arrive in
    assert m._translate("/data/data/app.kestrel.linux/files/s-x/home/k") == "/home/k"
    assert m._translate("/data/app.kestrel.linux/files/s-x/usr/lib") == "/usr/lib"
    assert m._translate("/etc/hosts") == "/etc/hosts"
    assert m._translate("/data/user/0/other/files/s-x/home/k") == "/data/user/0/other/files/s-x/home/k"
    assert m._translate("/data/data/other/files/s-x/home/k") == "/data/data/other/files/s-x/home/k"
    # and the reverse: a /data/data prefix in session-mode still strips the canonical form
    m._ROOTFS_PREFIX = "/data/data/app.kestrel.linux/files/s-x"
    assert m._translate("/data/user/0/app.kestrel.linux/files/s-x/home/k") == "/home/k"
    assert m._translate("/data/data/app.kestrel.linux/files/s-x/home/k") == "/home/k"
    m._ROOTFS_PREFIX = ""
    assert m._translate("/data/user/0/app.kestrel.linux/files/s-x/home/k") == "/data/user/0/app.kestrel.linux/files/s-x/home/k"
    assert m._translate("/data/data/app.kestrel.linux/files/s-x/home/k") == "/data/data/app.kestrel.linux/files/s-x/home/k"


@case
def elf_exports_real(tmp):
    m.elf_exports = ORIG["elf_exports"]
    import glob as _g
    cands = (_g.glob("/usr/lib/*/libc.so.6") + _g.glob("/lib/*/libc.so.6")
             + ["/lib64/libc.so.6", "/usr/lib64/libc.so.6"])
    libc = next((p for p in cands if os.path.exists(p)), None)
    if libc is None:
        return  # another host layout: the fake-ELF cases still cover the parser
    ex = m.elf_exports(libc)
    assert ex is not None and "malloc" in ex[0], "host libc malloc missing"
    assert any(v.startswith("GLIBC_") for v in ex[1]), "host libc versions missing"
    sysroot_lib = _g.glob(os.path.join(REPO, "build/guest-sysroot/root/usr/lib/*/libc.so.6"))
    if sysroot_lib:
        ex2 = m.elf_exports(sysroot_lib[0])
        assert ex2 is not None and "malloc" in ex2[0], "sysroot arm64 libc malloc missing"
    assert m.elf_exports(os.path.join(REPO, "guest/session/bin/kestrel-bwrap.py")) is None


@case
def notice_sends_and_marks(tmp):
    import subprocess as _sp
    ctx = setup(tmp)
    bindir = os.path.join(tmp, "bin")
    os.makedirs(bindir)
    write(os.path.join(bindir, "gdbus"), "#!/bin/sh\nexit 0\n")
    os.chmod(os.path.join(bindir, "gdbus"), 0o755)
    orig_run = _sp.run
    orig_env = {k: os.environ.get(k) for k in ("PATH", "HOME", "XDG_STATE_HOME")}
    sent_log = os.path.join(tmp, "sent.log")

    def fake_run(cmd, **kw):
        # the grandchild's memory is a fork copy: record through the filesystem, not a list
        with open(sent_log, "a") as f:
            f.write(" ".join(cmd) + "\n")
        return type("R", (), {"returncode": 0})()

    _sp.run = fake_run
    os.environ["PATH"] = bindir
    os.environ["HOME"] = ctx["home"]  # outer_env keeps an inherited HOME; point it at the fixture
    os.environ.pop("XDG_STATE_HOME", None)
    try:
        m.notice("org.test.App")
    finally:
        _sp.run = orig_run
        for k, v in orig_env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
    mark = os.path.join(ctx["home"], ".local/state/kestrel/flatpak-notice/org.test.App")
    for _ in range(100):  # the grandchild sends asynchronously; give it a moment before asserting
        if os.path.exists(mark) and os.path.exists(sent_log):
            break
        time.sleep(0.02)
    sent = open(sent_log).read() if os.path.exists(sent_log) else ""
    assert "org.freedesktop.Notifications.Notify" in sent, sent
    assert os.path.exists(mark), "notice mark not written (fork path broken?)"


@case
def runtime_via_fd(tmp):
    ctx = setup(tmp)
    seen = {}
    orig = m.fd_source

    def fake_fd_source(fd):
        seen["fd"] = fd
        return ctx["runtime"]

    m.fd_source = fake_fd_source
    try:
        p = m.gpu_plan([("--ro-bind-fd", ["22", "/usr"], None)], dict(ctx["env"]), ["glxinfo"])
    finally:
        m.fd_source = orig
    assert seen.get("fd") == 22 and p["mode"] == "gpu", (seen, p)


@case
def ver_missing_falls_to_compat(tmp):
    libs = {"libc.so.6": ({"malloc"}, {"GLIBC_2.35"}), "libx.so.1": ({"xcb_new"}, set()),
            "libva.so.2": (set(), set())}
    ctx = setup(tmp, libs=libs)
    p = plan(ctx)
    assert p["mode"] == "gpu" and p["cls"] == "compat" and p["reason"].startswith("ver "), p


@case
def hooks_no_video_and_fail_mount(tmp):
    ctx = setup(tmp)
    m._HOOKS = {"no-video": True}
    p = plan(ctx)
    assert p["mode"] == "gpu" and p["video"] is False, p
    fake = FakeLibc()
    m.libc = fake
    m.root = os.path.join(tmp, "tree")
    os.makedirs(m.root, exist_ok=True)
    m.bound = []
    m._HOOKS = {"fail-mount": True}
    assert m.try_bind(ctx["mesa"], ctx["mesa"]) is False
    assert fake.calls == [], fake.calls


@case
def corrupt_cache_recomputed(tmp):
    ctx = setup(tmp)
    p1 = plan(ctx)
    assert p1["mode"] == "gpu", p1
    cache_dir = os.path.join(ctx["home"], ".cache/kestrel/flatpak-fit")
    files = os.listdir(cache_dir)
    assert files, "cache not written"
    with open(os.path.join(cache_dir, files[0]), "wb") as f:
        f.write(b"\xff\xfe garbage")
    p2 = plan(ctx)
    assert p2["mode"] == "gpu" and p2["cls"] == "current", p2


@case
def translation_boundary(tmp):
    m._ROOTFS_PREFIX = "/data/user/0/app.kestrel.linux/files/s-x"
    assert m._translate("/data/user/0/app.kestrel.linux/files/s-x2/home") == "/data/user/0/app.kestrel.linux/files/s-x2/home"
    assert m._translate("/data/user/0/app.kestrel.linux/files/s-x") == "/"


def _run_build(tmp, plan, env, fail_dst_part):
    class SelectiveLibc(FakeLibc):
        def mount(self, src, dst, fstype, flags, data):
            self.calls.append(("mount", os.fsdecode(src), os.fsdecode(dst)))
            return -1 if fail_dst_part in os.fsdecode(dst) else 0

    fake = SelectiveLibc()
    m.libc = fake
    m.root = os.path.join(tmp, "tree")  # build() creates it (os.mkdir)
    m.bound = []
    m.ops = []
    had_opt = hasattr(m, "opt")
    m.opt = {"chdir": None, "seccomp": [], "info": None, "status": None, "block": None,
             "die": False, "session": False, "sync": None}
    m._PLAN = plan
    m.env = env
    cwd = os.getcwd()
    try:
        m.build()
        return m.env
    finally:
        os.chdir(cwd)
        if not had_opt:
            del m.opt


@case
def build_tools_fail_drops_video_vars(tmp):
    ctx = setup(tmp)
    p = plan(ctx)
    assert p["mode"] == "gpu" and p["video"] is True, p
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), ctx["tools"])
    assert "LIBVA_DRIVER_NAME" not in env, env
    assert env.get("GALLIUM_DRIVER") == "zink", env  # still GPU drawing


@case
def build_mesa_fail_falls_to_software(tmp):
    ctx = setup(tmp)
    p = plan(ctx)
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), ctx["mesa"])
    assert env.get("GALLIUM_DRIVER") == "llvmpipe", env
    assert env.get("LIBGL_ALWAYS_SOFTWARE") == "1", env


@case
def drop_caps_failure_reported(tmp):
    class FailLibc(FakeLibc):
        def prctl(self, *a):
            self.calls.append(("prctl",) + a)
            return -1 if a and a[0] == 47 else 0

    m.libc = FailLibc()
    assert m._drop_caps() is False  # ambient clear failed: the start must not proceed


@case
def ctypes_structs_predefined(tmp):
    # the structures the sandbox child uses after chroot() are defined at module load, before
    # any chroot: Python 3.14+ would otherwise import ctypes._layout lazily inside the tree,
    # where the host stdlib does not exist
    for cls, fields in ((m._CapHdr, ["version", "pid"]),
                        (m._CapData, ["effective", "permitted", "inheritable"]),
                        (m._SockFprog, ["len", "filter"])):
        assert issubclass(cls, m.ctypes.Structure), cls
        assert [name for name, _t in cls._fields_] == fields, cls
    assert m.ctypes.sizeof(m._CapData) == 12
    buf = m.ctypes.create_string_buffer(8)
    assert m.ctypes.cast(buf, m.ctypes.c_void_p).value


@case
def rootfs_prefix_gating(tmp):
    assert m._rootfs_prefix({"backend": "root", "rootfs": "/data/x/"}) == "/data/x"
    assert m._rootfs_prefix({"backend": "trap", "rootfs": "/data/x"}) == ""
    assert m._rootfs_prefix({}) == ""


@case
def cache_inplace_rewrite_invalidates(tmp):
    ctx = setup(tmp)
    p1 = plan(ctx)
    assert p1["cls"] == "current", p1
    # truncate-rewrite libx.so.1 in place (same name, new content): the class must flip, not stick
    write(os.path.join(ctx["runtime"], "lib/aarch64-linux-gnu/libx.so.1"), "def other_sym\n")
    p2 = plan(ctx)
    assert p2["mode"] == "gpu" and p2["cls"] == "compat", p2


@case
def build_alloc_fail_falls_to_software(tmp):
    ctx = setup(tmp)
    p = plan(ctx)
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), "kestrel-alloc")
    assert env.get("GALLIUM_DRIVER") == "llvmpipe", env


@case
def build_video_socket_fail_drops_va(tmp):
    ctx = setup(tmp)
    p = plan(ctx)
    assert p["video"] is True, p
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), "kestrel-video")
    assert "LIBVA_DRIVER_NAME" not in env, env
    assert env.get("GALLIUM_DRIVER") == "zink", env


@case
def build_root_tools_fail_falls_to_software(tmp):
    ctx = setup(tmp, session="gpu=on\nbackend=root\nrootfs=/x\n")
    p = plan(ctx)
    assert p["mode"] == "gpu" and p["root"] is True, p
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), ctx["tools"])
    assert env.get("GALLIUM_DRIVER") == "llvmpipe", env



def _venus_gpu_plan(ctx):
    p = plan(ctx)
    assert p["mode"] == "gpu" and p["driver"] == "venus", p
    return p


@case
def legacy_state_is_turnip(tmp):
    # no driver line (and driver=turnip): the Turnip branch, with no Venus variable
    for extra in ("", "driver=turnip\n"):
        ctx = setup(tmp + "/" + str(len(extra)), session="gpu=on\nbackend=trap\n" + extra)
        p = plan(ctx)
        assert p["mode"] == "gpu" and p["driver"] == "turnip", p
        e = m.env_gpu({}, p)
        assert e["VK_DRIVER_FILES"].endswith("freedreno_icd.aarch64.json"), e
        assert "VTEST_SOCKET_NAME" not in e and "VN_PERF" not in e, e
        assert e["KESTREL_ALLOC_SOCKET"] == m.SOCK_DIR + "/kestrel-alloc", e


@case
def unknown_driver_is_software(tmp):
    ctx = setup(tmp, session="gpu=on\nbackend=trap\ndriver=direct\n")
    p = plan(ctx)
    assert p["mode"] == "software" and not p["notify"], p


@case
def venus_env_exact(tmp):
    ctx = setup(tmp, venus=True)
    p = _venus_gpu_plan(ctx)
    t = ctx["mesa"]
    e = m.env_gpu({"KESTREL_ALLOC_SOCKET": "/run/kestrel/kestrel-alloc", "KWIN_RENDER_NODES": "/dev/dri/x",
                   "LIBGL_ALWAYS_SOFTWARE": "1"}, p)
    expect = {
        "VK_DRIVER_FILES": t + "/share/vulkan/icd.d/virtio_icd.aarch64.json",
        "VTEST_SOCKET_NAME": m.SOCK_DIR + "/venus-vtest",
        "VN_PERF": "no_fence_feedback",
        "MESA_VK_WSI_DEBUG": "sw",
        "__EGL_VENDOR_LIBRARY_FILENAMES": t + "/share/glvnd/egl_vendor.d/50_kestrel.json",
        "DRIRC_CONFIGDIR": t + "/share/drirc.d",
        "__GLX_VENDOR_LIBRARY_NAME": "kestrel",
        "MESA_LOADER_DRIVER_OVERRIDE": "zink",
        "GALLIUM_DRIVER": "zink",
        "LD_LIBRARY_PATH": t + "/lib/aarch64-linux-gnu:" + t + "/lib",
        "LIBVA_DRIVER_NAME": "kestrel",
        "LIBVA_DRIVERS_PATH": ctx["tools"] + "/dri",
        "KESTREL_VIDEO_SOCKET": m.SOCK_DIR + "/kestrel-video",
    }
    assert e == expect, e  # also: no allocator env, no render node, no forced software


@case
def venus_compat_tree(tmp):
    libs = {"libc.so.6": ({"malloc"}, {"GLIBC_2.35"})}
    ctx = setup(tmp, venus=True, libs=libs)
    p = _venus_gpu_plan(ctx)
    assert p["tree"] == ctx["mesa"] + "/compat", p
    assert m.env_gpu({}, p)["VK_DRIVER_FILES"] == ctx["mesa"] + "/compat" + m.VENUS_ICD


@case
def venus_without_allocator_socket_still_draws(tmp):
    # the allocator is not a Venus prerequisite; without it only the video driver is off
    ctx = setup(tmp, venus=True, alloc=False)
    p = _venus_gpu_plan(ctx)
    assert p["video"] is False, p


@case
def venus_socket_missing_is_software(tmp):
    ctx = setup(tmp, venus=True, vtest=False)  # the allocator socket is there: still never Turnip
    p = plan(ctx)
    assert p["mode"] == "software" and p["driver"] == "software" and not p["notify"], p


@case
def venus_selftest_failed_is_software(tmp):
    ctx = setup(tmp, venus=True)
    write(os.path.join(tmp, "run", "venus-selftest-failed"), "no EGL display\n")
    p = plan(ctx)
    assert p["mode"] == "software" and p["reason"] == "venus-selftest-failed", p


@case
def venus_manifest_missing_is_software(tmp):
    ctx = setup(tmp, venus=True, manifest=False)
    p = plan(ctx)
    assert p["mode"] == "software" and p["reason"] == "venus-manifest-missing", p
    libs = {"libc.so.6": ({"malloc"}, {"GLIBC_2.35"})}  # compat tree lacks it
    ctx = setup(tmp + "/c", venus=True, libs=libs)
    os.remove(ctx["mesa"] + "/compat" + m.VENUS_ICD)
    p = plan(ctx)
    assert p["mode"] == "software" and p["reason"] == "venus-manifest-missing", p


@case
def venus_switch_off_and_opt_out(tmp):
    ctx = setup(tmp, venus=True, switch="off\n")
    p = plan(ctx)
    assert p["mode"] == "software" and not p["notify"], p
    ctx = setup(tmp + "/b", venus=True)
    p = plan(ctx, {"KESTREL_FLATPAK_GPU": "0"})
    assert p["mode"] == "software" and not p["notify"], p
    ctx = setup(tmp + "/c", venus=True, session="gpu=off\nbackend=trap\n")
    assert plan(ctx)["mode"] == "software"


@case
def software_env_drops_the_sw_wsi_switch(tmp):
    # a Venus session's MESA_VK_WSI_DEBUG=sw must not follow the app into a software fallback
    got = m.env_software({"MESA_VK_WSI_DEBUG": "sw", "KEEP": "1"})
    assert got == {"GALLIUM_DRIVER": "llvmpipe", "LIBGL_ALWAYS_SOFTWARE": "1", "KEEP": "1"}, got


@case
def software_env_has_no_venus_variable(tmp):
    got = m.env_software({"VTEST_SOCKET_NAME": "/run/kestrel/venus-vtest", "VN_PERF": "no_fence_feedback",
                          "VK_DRIVER_FILES": "/x", "KEEP": "1"})
    assert got == {"GALLIUM_DRIVER": "llvmpipe", "LIBGL_ALWAYS_SOFTWARE": "1", "KEEP": "1"}, got


def _mounts(tmp):
    return [c[1:] for c in m.libc.calls if c[0] == "mount"]


@case
def build_venus_binds(tmp):
    ctx = setup(tmp, venus=True)
    p = _venus_gpu_plan(ctx)
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), "never-matches")
    assert env.get("GALLIUM_DRIVER") == "zink" and "LIBVA_DRIVER_NAME" in env, env
    srcs = {src for src, _dst in _mounts(tmp)}
    for want in (ctx["mesa"], ctx["run"] + "/venus-vtest", ctx["run"] + "/kestrel-alloc",
                 ctx["run"] + "/kestrel-video", ctx["tools"]):
        assert want in srcs, (want, srcs)
    assert m.VA_NODE in srcs, srcs  # the VA display node goes in with the video group


@case
def build_venus_socket_fail_falls_to_software(tmp):
    ctx = setup(tmp, venus=True)
    p = _venus_gpu_plan(ctx)
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), "venus-vtest")
    assert env.get("GALLIUM_DRIVER") == "llvmpipe" and "VTEST_SOCKET_NAME" not in env, env
    assert "VK_DRIVER_FILES" not in env, env


@case
def build_venus_tree_fail_falls_to_software(tmp):
    ctx = setup(tmp, venus=True)
    p = _venus_gpu_plan(ctx)
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), ctx["mesa"])
    assert env.get("GALLIUM_DRIVER") == "llvmpipe" and "VN_PERF" not in env, env


@case
def build_venus_alloc_fail_drops_video_only(tmp):
    ctx = setup(tmp, venus=True)
    p = _venus_gpu_plan(ctx)
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), "kestrel-alloc")
    assert "LIBVA_DRIVER_NAME" not in env and "KESTREL_VIDEO_SOCKET" not in env, env
    assert env.get("GALLIUM_DRIVER") == "zink" and env.get("VTEST_SOCKET_NAME"), env  # drawing stays


@case
def build_venus_tools_fail_drops_video_only(tmp):
    ctx = setup(tmp, venus=True)
    p = _venus_gpu_plan(ctx)
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), ctx["tools"])
    assert "LIBVA_DRIVER_NAME" not in env, env
    assert env.get("GALLIUM_DRIVER") == "zink" and env.get("VTEST_SOCKET_NAME"), env


@case
def build_venus_video_socket_fail_drops_video_only(tmp):
    ctx = setup(tmp, venus=True)
    p = _venus_gpu_plan(ctx)
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), "kestrel-video")
    assert "LIBVA_DRIVER_NAME" not in env and env.get("GALLIUM_DRIVER") == "zink", env


@case
def venus_without_va_node_has_no_video(tmp):
    ctx = setup(tmp, venus=True, node=False)  # no display node in the guest: libva cannot start, drawing is unaffected
    p = _venus_gpu_plan(ctx)
    assert p["video"] is False, p
    e = m.env_gpu(ctx["env"], p)
    assert "LIBVA_DRIVER_NAME" not in e and e.get("GALLIUM_DRIVER") == "zink", e


@case
def build_venus_va_node_fail_drops_video_only(tmp):
    ctx = setup(tmp, venus=True)
    p = _venus_gpu_plan(ctx)
    assert p["video"] is True, p
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), "renderD128")
    assert "LIBVA_DRIVER_NAME" not in env and "KESTREL_VIDEO_SOCKET" not in env, env
    assert env.get("GALLIUM_DRIVER") == "zink" and env.get("VTEST_SOCKET_NAME"), env  # drawing stays


@case
def turnip_build_has_no_va_node_bind(tmp):
    ctx = setup(tmp)  # Turnip: the KGSL node is in the guest's /dev already; no entry node is added
    p = plan(ctx)
    _run_build(tmp, p, m.env_gpu(ctx["env"], p), "never-matches")
    assert m.VA_NODE not in {src for src, _d in _mounts(tmp)}, _mounts(tmp)


@case
def build_venus_root_tools_fail_falls_to_software(tmp):
    ctx = setup(tmp, venus=True, session="gpu=on\nbackend=root\nrootfs=/x\n")
    p = _venus_gpu_plan(ctx)
    assert p["root"] is True, p
    env = _run_build(tmp, p, m.env_gpu(ctx["env"], p), ctx["tools"])
    assert env.get("GALLIUM_DRIVER") == "llvmpipe", env  # the root preload needs the library


@case
def turnip_build_has_no_venus_socket(tmp):
    ctx = setup(tmp)
    p = plan(ctx)
    _run_build(tmp, p, m.env_gpu(ctx["env"], p), "never-matches")
    assert not any("venus" in src for src, _d in _mounts(tmp)), _mounts(tmp)


def import_time_ms():
    try:
        r = subprocess.run([sys.executable, "-I", "-X", "importtime",
                            os.path.join(REPO, "guest/session/bin/kestrel-bwrap.py"), "--bogus"],
                           capture_output=True, text=True, timeout=60)
        total, matched = 0.0, 0
        for line in r.stderr.splitlines():
            mm = re.match(r"import time:\s+[\d.]+ \|\s+([\d.]+)\s+\|\s+(struct|hashlib|pwd)\s*$", line)
            if mm:
                total += float(mm.group(1))
                matched += 1
        return total / 1000.0, matched
    except Exception:
        return None, 0


def main():
    passed = []
    failed = []
    for name, fn in CASES:
        # reset module state a case may have touched
        m.MESA, m.TOOLS_LIB, m.RUN = ORIG["MESA"], ORIG["TOOLS_LIB"], ORIG["RUN"]
        m.elf_exports, m.pwd, m.libc = ORIG["elf_exports"], ORIG["pwd"], ORIG["libc"]
        m.root, m.bound = ORIG["root"], []
        m._HOOKS = {}
        m._ROOTFS_PREFIX = ""
        m._PLAN = None
        try:
            with tempfile.TemporaryDirectory(prefix="bwrap-gpu-test-") as tmp:
                fn(tmp)
            passed.append(name)
        except Exception as e:
            failed.append((name, e))
            print(f"FAIL {name}: {type(e).__name__}: {e}")
    if failed:
        print(f"{len(failed)} of {len(CASES)} cases FAILED: {[n for n, _ in failed]}")
        return 1
    ms, matched = import_time_ms()
    if ms is None:
        print(f"{len(passed)} cases passed; launcher import time unavailable")
    elif matched == 0:
        print(f"{len(passed)} cases passed; FAIL: struct/hashlib/pwd are not imported at the launcher's top level")
        return 1
    else:
        print(f"{len(passed)} cases passed; launcher new-import time {ms:.1f} ms")
    return 0


if __name__ == "__main__":
    sys.exit(main())
