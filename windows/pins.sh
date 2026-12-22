# Sources the Windows apps bundle is built from (windows/build.sh), each pinned by commit or sha256, and
# Kestrel's revision of the bundle. Bump KESTREL_REVISION when patches, options or helpers change without a new
# Wine release; the bundle's version is $WINE_VERSION-k$KESTREL_REVISION.
KESTREL_REVISION=25

# Wine: the WineHQ release tarball. The tag's commit is recorded to tell which source the tarball is.
WINE_VERSION=11.16
WINE_URL=https://dl.winehq.org/wine/source/11.x/wine-$WINE_VERSION.tar.xz
WINE_SHA256=c66e2090343dcd727f7f7fd2f87ee0bfb0b118790c1d745ab7b8a4c3a4197f2f
WINE_TAG=wine-$WINE_VERSION
WINE_COMMIT=8da89f8493b21ebfbe344a54dbef0cde23c7ea59

# FEX: its ARM64EC module (libarm64ecfex.dll) runs x64 programs. No tag: the branch that carries the Wine
# module, at a fixed commit. Submodules are taken at the commits this commit names.
FEX_URL=https://github.com/AndreRH/FEX.git
FEX_COMMIT=fa556167d5a64ec7adb5503c2aa15b169c292cac

# Box64: its Wine module (wowbox64.dll) runs x86 programs.
BOX64_VERSION=0.4.4
BOX64_URL=https://github.com/ptitSeb/box64.git
BOX64_TAG=v$BOX64_VERSION
BOX64_COMMIT=2f130fab1d6e1a4ee8a71dc60cfdfcc839ad192a

# DXVK: Direct3D 8-11 on Vulkan. Submodules are taken at the commits the tag names.
DXVK_VERSION=3.2
DXVK_URL=https://github.com/doitsujin/dxvk.git
DXVK_TAG=v$DXVK_VERSION
DXVK_COMMIT=1011dd97474a1c8c2608f3466429e4df45b36b7c
# Which DXVK serves x64 programs: x86_64 (run by FEX), arm64x (ARM64EC, native code) or both (both are built;
# x86_64 goes to dxvk/x64, the other to dxvk/arm64x). arm64x: it loads in x64 programs and draws as many frames or
# more than the x86_64 build, and the x64 code of DXVK itself then needs no emulation.
DXVK_X64_KIND=arm64x

# VKD3D-Proton: Direct3D 12 on Vulkan, with DXVK's dxgi. Submodules are taken at the commits the tag names. x64 programs
# get the ARM64X build (native code, as DXVK_X64_KIND), x86 programs the i686 one.
VKD3D_VERSION=3.2
VKD3D_URL=https://github.com/HansKristian-Work/vkd3d-proton.git
VKD3D_TAG=v$VKD3D_VERSION
VKD3D_COMMIT=16ff748bd71a8662ac993fdf66f79370357608c4

# llvm-mingw: the PE compiler for Wine, FEX, Box64 and DXVK (clang with ARM64EC, ARM64X and i686 targets).
# Two builds of the same release: the one matching the machine that runs the compiler is used.
LLVM_MINGW_VERSION=20260826
LLVM_MINGW_BASE=https://github.com/mstorsjo/llvm-mingw/releases/download/$LLVM_MINGW_VERSION
LLVM_MINGW_AARCH64=llvm-mingw-$LLVM_MINGW_VERSION-ucrt-ubuntu-22.04-aarch64
LLVM_MINGW_AARCH64_SHA256=4eb475cccf5e5e37ea3b693a52227e70a86ae70abafceb9ecd83887e67699c9d
LLVM_MINGW_X86_64=llvm-mingw-$LLVM_MINGW_VERSION-ucrt-ubuntu-22.04-x86_64
LLVM_MINGW_X86_64_SHA256=cee8d2ce3da5145ce4dc882e70d0b0719a783d53a99752c60948fc0659975a65
