/*
 * Venus session self-test: the guest program kestrel-init runs once before the desktop in a Venus session.
 *
 * Surfaceless EGL on the session's Mesa tree (Zink on the Venus Vulkan driver, picked by the session's
 * environment), one framebuffer clear, one glReadPixels, and a check that the renderer really is Zink (a
 * missing driver would otherwise fall back to llvmpipe and pass). It proves the whole chain the host probe cannot
 * see: the vtest socket, the render server, the virtio driver, Zink's device and a readback.
 *
 * Prints one line on stdout and exits:
 *   "ok <renderer>"      exit 0
 *   "<reason>"           exit 1 (one line, no newline inside)
 *
 * libEGL and libGLESv2 are opened with dlopen, from whatever the environment names (LD_LIBRARY_PATH holds the
 * session's Mesa tree): this program has no link-time Mesa dependency, so it builds with the plain cross
 * compiler and no Mesa headers. alarm() bounds a hung driver; kestrel-init has its own deadline as well.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <unistd.h>

#define BOUND_SECONDS 5

typedef void *EGLDisplay, *EGLConfig, *EGLContext, *EGLSurface;
typedef unsigned int EGLenum, GLenum, GLuint, GLbitfield;
typedef int EGLint, EGLBoolean, GLint, GLsizei;
typedef float GLfloat;

#define EGL_NONE 0x3038
#define EGL_SURFACE_TYPE 0x3033
#define EGL_PBUFFER_BIT 1
#define EGL_RENDERABLE_TYPE 0x3040
#define EGL_OPENGL_ES2_BIT 4
#define EGL_OPENGL_ES_API 0x30A0
#define EGL_CONTEXT_CLIENT_VERSION 0x3098
#define EGL_PLATFORM_SURFACELESS_MESA 0x31DD
#define GL_RENDERER 0x1F01
#define GL_TEXTURE_2D 0x0DE1
#define GL_RGBA 0x1908
#define GL_UNSIGNED_BYTE 0x1401
#define GL_FRAMEBUFFER 0x8D40
#define GL_COLOR_ATTACHMENT0 0x8CE0
#define GL_FRAMEBUFFER_COMPLETE 0x8CD5
#define GL_COLOR_BUFFER_BIT 0x4000
#define SIDE 16

static void fail(const char *fmt, ...) {
    char line[200];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    for (char *p = line; *p; p++) if (*p == '\n') *p = ' ';
    printf("%s\n", line);
    fflush(stdout);
    _exit(1);
}

static void *sym(void *lib, const char *name) {
    void *p = dlsym(lib, name);
    if (!p) fail("missing symbol %s", name);
    return p;
}

int main(void) {
    alarm(BOUND_SECONDS);
    /* Mesa's own warnings would come first on the output, where the caller reads the reason */
    setenv("EGL_LOG_LEVEL", "fatal", 1);
    void *egl = dlopen("libEGL.so.1", RTLD_NOW | RTLD_GLOBAL);
    if (!egl) fail("libEGL.so.1 not loadable: %s", dlerror());
    void *gles = dlopen("libGLESv2.so.2", RTLD_NOW | RTLD_GLOBAL);
    if (!gles) fail("libGLESv2.so.2 not loadable: %s", dlerror());

    void *(*eglGetProcAddress)(const char *) = sym(egl, "eglGetProcAddress");
    EGLBoolean (*eglInitialize)(EGLDisplay, EGLint *, EGLint *) = sym(egl, "eglInitialize");
    EGLBoolean (*eglBindAPI)(EGLenum) = sym(egl, "eglBindAPI");
    EGLBoolean (*eglChooseConfig)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *) = sym(egl, "eglChooseConfig");
    EGLContext (*eglCreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint *) = sym(egl, "eglCreateContext");
    EGLBoolean (*eglMakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext) = sym(egl, "eglMakeCurrent");
    EGLint (*eglGetError)(void) = sym(egl, "eglGetError");

    EGLDisplay (*getPlatformDisplay)(EGLenum, void *, const EGLint *) = dlsym(egl, "eglGetPlatformDisplay");
    if (!getPlatformDisplay) getPlatformDisplay = (EGLDisplay (*)(EGLenum, void *, const EGLint *))eglGetProcAddress("eglGetPlatformDisplayEXT");
    if (!getPlatformDisplay) fail("no eglGetPlatformDisplay");
    EGLDisplay dpy = getPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA, NULL, NULL);
    if (!dpy) fail("no surfaceless EGL display (error 0x%x)", eglGetError());
    EGLint major = 0, minor = 0;
    if (!eglInitialize(dpy, &major, &minor)) fail("eglInitialize failed (error 0x%x)", eglGetError());
    if (!eglBindAPI(EGL_OPENGL_ES_API)) fail("eglBindAPI failed (error 0x%x)", eglGetError());
    // surfaceless configs are pbuffer-only: the default (window) surface type matches none of them
    EGLint cfg_attr[] = { EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL_NONE };
    EGLConfig cfg = NULL;
    EGLint ncfg = 0;
    if (!eglChooseConfig(dpy, cfg_attr, &cfg, 1, &ncfg) || ncfg < 1) fail("no EGL config (error 0x%x)", eglGetError());
    EGLint ctx_attr[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLContext ctx = eglCreateContext(dpy, cfg, NULL, ctx_attr);
    if (!ctx) fail("eglCreateContext failed (error 0x%x)", eglGetError());
    if (!eglMakeCurrent(dpy, NULL, NULL, ctx)) fail("eglMakeCurrent failed (error 0x%x)", eglGetError());

    const unsigned char *(*glGetString)(GLenum) = sym(gles, "glGetString");
    void (*glGenTextures)(GLsizei, GLuint *) = sym(gles, "glGenTextures");
    void (*glBindTexture)(GLenum, GLuint) = sym(gles, "glBindTexture");
    void (*glTexImage2D)(GLenum, GLint, GLint, GLsizei, GLsizei, GLint, GLenum, GLenum, const void *) = sym(gles, "glTexImage2D");
    void (*glGenFramebuffers)(GLsizei, GLuint *) = sym(gles, "glGenFramebuffers");
    void (*glBindFramebuffer)(GLenum, GLuint) = sym(gles, "glBindFramebuffer");
    void (*glFramebufferTexture2D)(GLenum, GLenum, GLenum, GLuint, GLint) = sym(gles, "glFramebufferTexture2D");
    GLenum (*glCheckFramebufferStatus)(GLenum) = sym(gles, "glCheckFramebufferStatus");
    void (*glClearColor)(GLfloat, GLfloat, GLfloat, GLfloat) = sym(gles, "glClearColor");
    void (*glClear)(GLbitfield) = sym(gles, "glClear");
    void (*glReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *) = sym(gles, "glReadPixels");
    void (*glFinish)(void) = sym(gles, "glFinish");
    GLenum (*glGetError)(void) = sym(gles, "glGetError");

    const char *renderer = (const char *)glGetString(GL_RENDERER);
    if (!renderer) renderer = "";
    // llvmpipe (or anything but Zink) means the Venus driver was not reached: the session would not be on the GPU
    if (!strcasestr(renderer, "zink")) fail("renderer is not Zink: \"%s\"", renderer);

    GLuint tex = 0, fbo = 0;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, SIDE, SIDE, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    glGenFramebuffers(1, &fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
    GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    if (st != GL_FRAMEBUFFER_COMPLETE) fail("framebuffer incomplete (0x%x) on %s", st, renderer);
    glClearColor(0.25f, 0.5f, 0.75f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    unsigned char px[SIDE * SIDE * 4];
    memset(px, 0, sizeof px);
    glReadPixels(0, 0, SIDE, SIDE, GL_RGBA, GL_UNSIGNED_BYTE, px);
    glFinish();
    GLenum err = glGetError();
    if (err) fail("GL error 0x%x after the clear on %s", err, renderer);
    static const int want[4] = { 64, 128, 191, 255 };
    for (int i = 0; i < SIDE * SIDE; i++)
        for (int c = 0; c < 4; c++)
            if (abs((int)px[i * 4 + c] - want[c]) > 2)
                fail("readback mismatch at pixel %d: %d,%d,%d,%d on %s", i, px[i * 4], px[i * 4 + 1], px[i * 4 + 2], px[i * 4 + 3], renderer);
    printf("ok %s\n", renderer);
    fflush(stdout);
    _exit(0); // no driver teardown
}
