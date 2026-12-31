# Builds the Android-side runtime binaries into runtime/out/ (copied into the app's jniLibs).
NDK ?= $(HOME)/Android/sdk/ndk/30.0.16248370
CC_ANDROID := $(NDK)/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang
OUT := out
.DEFAULT_GOAL := all
# no build path in the binaries: source paths are recorded relative to runtime/ (CURDIR is the physical folder)
PREFIX_MAP := -ffile-prefix-map=$(CURDIR)=.
# Burrow's Makefile sets its own CFLAGS, so the map goes in through the compiler command: the NDK's clang (it has the
# lld that Burrow links with), not whatever clang the computer has
BURROW_CC ?= $(NDK)/toolchains/llvm/prebuilt/linux-x86_64/bin/clang

# The compilers and flags each set of outputs was built with: a stamp file that changes only when they do, so a change of
# compiler, NDK or flags rebuilds the outputs (and Burrow, whose own Makefile looks only at its sources)
ANDROID_FLAGS := $(CC_ANDROID) $(PREFIX_MAP) | $(BURROW_CC) $(PREFIX_MAP)
GUEST_FLAGS = $(GUEST_CC) $(PREFIX_MAP)
$(OUT)/.flags-android: FORCE | $(OUT)
	@echo '$(ANDROID_FLAGS)' | cmp -s - $@ || echo '$(ANDROID_FLAGS)' > $@
$(OUT)/.flags-guest: FORCE | $(OUT)
	@echo '$(GUEST_FLAGS)' | cmp -s - $@ || echo '$(GUEST_FLAGS)' > $@
FORCE:
.PHONY: FORCE all guest clean

all: $(OUT)/libkestrel_run.so $(OUT)/libburrow.so $(OUT)/libkestrel_untar.so

$(OUT)/libkestrel_run.so: launcher/kestrel-run.c launcher/root.c launcher/pads.c $(OUT)/.flags-android | $(OUT)
	$(CC_ANDROID) $(PREFIX_MAP) -O2 -Wall -Wextra -Werror -fPIE -pie -o $@ $<

# static: it runs inside a root filesystem that has no libraries yet
$(OUT)/libkestrel_untar.so: untar/kestrel-untar.c $(OUT)/.flags-android | $(OUT)
	$(CC_ANDROID) $(PREFIX_MAP) -O2 -Wall -Wextra -Werror -static -o $@ $<

$(OUT)/kestrel-untar-host: untar/kestrel-untar.c | $(OUT)
	cc -O2 -Wall -Wextra -Werror -o $@ $<

$(OUT)/libburrow.so: $(wildcard upstream/src/*) $(OUT)/.flags-android | $(OUT)
	rm -f upstream/burrow
	$(MAKE) -C upstream CC="$(BURROW_CC) $(PREFIX_MAP)"
	cp upstream/burrow $@

$(OUT):
	mkdir -p $@

clean:
	rm -rf $(OUT)
	$(MAKE) -C upstream clean

# Guest-side binaries (glibc, arm64), installed into the rootfs.
GUEST_CC ?= aarch64-linux-gnu-gcc
guest: $(OUT)/kestrel-init $(OUT)/trapbench $(OUT)/libkestrel-root.so $(OUT)/kestrel-bwrap-cap $(OUT)/kestrel-venus-selftest
# root mode's preload: the KGSL node's DRM version, SysV shared memory
$(OUT)/libkestrel-root.so: drmshim/kestrel-drm.c drmshim/kestrel-sysv.c $(OUT)/.flags-guest | $(OUT)
	$(GUEST_CC) $(PREFIX_MAP) -O2 -Wall -Werror -shared -fPIC -o $@ drmshim/kestrel-drm.c drmshim/kestrel-sysv.c -ldl -lpthread
# root-mode Flatpak launcher trampoline: ambient CAP_SYS_ADMIN+CAP_SYS_CHROOT (see the .c file)
$(OUT)/kestrel-bwrap-cap: launcher/kestrel-bwrap-cap.c $(OUT)/.flags-guest | $(OUT)
	$(GUEST_CC) $(PREFIX_MAP) -O2 -Wall -Werror -o $@ $<
# the Venus session self-test (runs from the tools bundle before the desktop): dlopens the session's Mesa, no link-time dependency
$(OUT)/kestrel-venus-selftest: venus/selftest.c $(OUT)/.flags-guest | $(OUT)
	$(GUEST_CC) $(PREFIX_MAP) -O2 -Wall -Werror -o $@ $< -ldl
$(OUT)/kestrel-init: init/kestrel-init.c $(OUT)/.flags-guest | $(OUT)
	$(GUEST_CC) $(PREFIX_MAP) -O2 -Wall -Wno-format-truncation -Wno-unused-result -o $@ $<
$(OUT)/trapbench: bench/trapbench.c $(OUT)/.flags-guest | $(OUT)
	$(GUEST_CC) $(PREFIX_MAP) -O2 -static -o $@ $<
