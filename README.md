# Kestrel

Kestrel is an Android app that runs a full Linux desktop on your phone or tablet, with no root and no
separate computer. It brings its own runtime to run Linux programs, its own Wayland compositor that draws the
desktop in an Android window, and a Mesa build that uses the device's Adreno GPU. You pick a distribution
(Debian, Ubuntu, Fedora or Arch) and a desktop in the app, and it downloads, checks and installs the system for you.

## Screenshots

<p align="center"><img src="screenshots/kestrel-overview.gif" alt="Kestrel: Android's keyboard in a Linux app, WebGL Aquarium in Chrome, SuperTux with the on-screen game layout" width="720"></p>
<p align="center"><a href="https://github.com/tuanpham-dev/kestrel/releases/download/v0.1.0/kestrel-overview.mp4">Watch the 90-second overview (MP4)</a>: KDE Plasma starting, Android's keyboard popping up in Linux apps, the GPU in fastfetch, Chrome with WebGL Aquarium at about 50 fps with 1,000 fish, and SuperTux with the game layout.</p>

<table>
  <tr>
    <td width="50%"><img src="screenshots/tablet-home.jpg" alt="Kestrel home screen with four Linux systems"></td>
    <td width="50%"><img src="screenshots/tablet-kde-desktop.jpg" alt="KDE Plasma desktop with Konsole and Dolphin"></td>
  </tr>
  <tr>
    <td>The home screen with four systems: Debian XFCE, Debian KDE Plasma, Fedora GNOME and Arch Linux XFCE (light theme).</td>
    <td>Debian with KDE Plasma on a tablet: Konsole and the Dolphin file manager, drawn on the Adreno GPU.</td>
  </tr>
  <tr>
    <td><img src="screenshots/tablet-kde-pc-keyboard.jpg" alt="PC keyboard over the KDE Plasma desktop"></td>
    <td><img src="screenshots/supertux-game-layout.jpg" alt="Game layout over SuperTux"></td>
  </tr>
  <tr>
    <td>The PC keyboard, with Esc, F-keys, Ctrl, Alt and Super.</td>
    <td>SuperTux with the Game layout: a stick, face buttons and shoulder keys mapped to keyboard keys.</td>
  </tr>
  <tr>
    <td><img src="screenshots/supertux-game-layout-edit.jpg" alt="Game layout in Edit mode over SuperTux with the stick selected"></td>
    <td align="center"><img src="screenshots/phone-desktop.jpg" alt="XFCE desktop on a phone in portrait" width="220"></td>
  </tr>
  <tr>
    <td>Edit mode: move, resize or remap each control, and keep a layout per game.</td>
    <td>Debian XFCE on a phone (Galaxy Note10+, portrait).</td>
  </tr>
</table>

## Supported devices

- Android 12 (API 31) or later, on a 64-bit ARM (arm64) device.
- GPU acceleration: Qualcomm Adreno GPUs draw through Turnip. On Mali, Xclipse and PowerVR GPUs, the 0.3.0 beta
  draws through Android's own Vulkan driver (Venus, experimental and not yet tested on those chips; reports
  welcome). If that driver fails its check at the start of a session, the desktop draws in software.
- Checked on a Samsung Galaxy Note10+ (Android 12, kernel 4.14) and a Samsung Galaxy Tab S9 Ultra (Android 14).
- Image signatures are checked by the app's own Ed25519 verifier on every Android version (no dependence on the
  platform's crypto provider).
- Not tested yet: Samsung DeX, hardware touchpads on Android 12, and Android 12L and 13 (their instructions below
  come from Android's documentation, not from a device).

**Flatpak apps** draw on the GPU and decode video in hardware, like apps from the system's own packages, on the
freedesktop.org runtimes 22.08, 23.08, 24.08, 25.08 and 26.08; nothing is downloaded for it. Settings → Display →
Graphics has a "GPU for Flatpak apps" switch (on by default) for troubleshooting. One app can opt back to software
drawing and decoding, and back again, with
`flatpak override --user --env=KESTREL_FLATPAK_GPU=0 APP_ID` and
`flatpak override --user --unset-env=KESTREL_FLATPAK_GPU APP_ID`.

## Install

1. Download the APK from the [Releases](https://github.com/tuanpham-dev/kestrel/releases) page of this repository
   and open it on the device (Android asks you to allow installing apps from that source).
2. Open Kestrel, choose a distribution and a desktop, and wait for the download and installation.

Updates: add this repository to [Obtainium](https://obtainium.imranr.dev/), or add Kestrel's own F-Droid repository in
F-Droid, Neo Store or Droid-ify:
`https://tuanpham-dev.github.io/kestrel-fdroid/repo?fingerprint=840731B75D359665CB74AE9731D973BAD917C0DB3EF81057849BEF344F7139A4`
(`tools/publish-fdroid.sh vX.Y.Z` adds a release to it).

**Kestrel on Google Play.** A separate app (`app.kestrel.linux.play`) for Google Play, with Debian only (XFCE, KDE Plasma
or GNOME) and Windows programs. Its Linux systems, Windows support and app list arrive with the app from Google Play and
are refreshed by app updates. It leaves out keyboard shortcut capture, Android's files in Linux (a shared folder,
`~/Shared`, appears in Downloads/Kestrel Shared instead), the camera and Root mode. It installs next to this app and
replaces nothing. To move a system between the two apps: in the app that holds it, Settings → Systems → "Back up Linux"
(the archive is saved in Downloads/Kestrel); in the other app, Settings → Systems → "Restore from a backup…" and choose
the archive; the system appears on Home as a new one. See the [privacy page](docs/privacy.html) for what each build
contacts.

**Help test Kestrel for Google Play.** Google asks for at least 12 testers over 14 days before the app can be released
to everyone. Join the [Kestrel testers group](https://groups.google.com/g/kestrel-testers), then open
<https://play.google.com/apps/testing/app.kestrel.linux.play> with the same Google account, tap "Become a tester" and
install it from Google Play (it installs next to this app). Please stay opted in for at least 14 days, and report
problems on the [issue tracker](https://github.com/tuanpham-dev/kestrel/issues) with the label `play`.

**Android's process limit.** Android stops an app whose background processes exceed a limit, which a Linux desktop
does. The app tells you what to do for the version it runs on, at the first start of a desktop and again in
Settings → About → Android process limit:

- **Android 14 and later:** turn on Settings → Developer options → "Disable child process restrictions".
- **Android 12L and 13 (API 32, 33):** there is no switch. Connect the device to a computer with adb and run both:

  ```sh
  adb shell device_config put activity_manager max_phantom_processes 2147483647
  adb shell settings put global settings_enable_monitor_phantom_procs false
  ```

- **Android 12 (API 31):** run only the `device_config` line above; the `settings` line has no effect there.
  Android may forget the value some time after a restart; if Linux programs close on their own, run it again.

**Local network (Android 17 and later).** The first time a Linux desktop opens, Kestrel explains that Linux
programs need the local-network permission to reach devices on your network (a home server, a printer), then shows
Android's permission dialog. The desktop starts whatever you answer, and Kestrel does not ask again; you can allow it
later in Android's settings for Kestrel. Earlier Android versions do not ask.

## Build from source

The build runs on an x86-64 Linux computer (tested on Debian 13). It downloads its third-party sources and the
prebuilt Mesa packages (the current build and a compat build for older Flatpak runtimes) at pinned versions and
checks each against a pinned hash.

### Tools

- JDK 21
- Gradle 9.9 (the Android Gradle Plugin 9.4.1 comes with the build)
- Android SDK platform 37 (`platforms;android-37.0`), build-tools 37.0.0, platform-tools and cmdline-tools, with
  NDK r30 (`ndk;30.0.16248370`) at `$ANDROID_NDK_HOME`
- Rust 1.99.1 (pinned in `rust-toolchain.toml`; rustup fetches it with its `aarch64-linux-android` and
  `aarch64-unknown-linux-gnu` targets) and cargo-ndk (tested with cargo-ndk 4.1)
- meson, ninja, cmake, zstd, the aarch64 cross gcc, bison 3.6 or newer, wayland-scanner, dpkg-deb, curl, git, make

On Debian 13 the last line is
`apt install crossbuild-essential-arm64 meson ninja-build cmake zstd bison libwayland-bin dpkg-dev curl git make`;
Rust comes from rustup (`rustup target add aarch64-linux-android aarch64-unknown-linux-gnu`,
`cargo install cargo-ndk`), the SDK parts from `sdkmanager`.

### Commands

```sh
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=/path/to/android-sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/30.0.16248370
export PATH=/path/to/gradle-9.9/bin:$ANDROID_HOME/platform-tools:$PATH

git clone --recurse-submodules https://github.com/tuanpham-dev/kestrel.git
cd kestrel
tools/doctor.sh
app/build-native.sh
cd app && gradle assembleDebug
adb install build/outputs/apk/debug/kestrel-debug.apk
```

- `ANDROID_HOME` is needed because the SDK's location is not stored in the repository (`local.properties` is not
  tracked).
- `tools/doctor.sh` checks the tools for the app build (JDK, the SDK at `$ANDROID_HOME`, NDK 30 at
  `$ANDROID_NDK_HOME`, Gradle, Rust, the native build tools) and prints each version; `tools/doctor.sh --device` also
  checks what the device tests and image builds need (a connected device, mmdebstrap, qemu-user).
- `app/build-native.sh` builds the runtime, the compositor, libxkbcommon and zstd into `app/src/main/jniLibs`.
- Gradle builds the guest tools bundle (including the two input-method helpers, compiled against the Debian packages
  pinned in `guest/sysroot.lock`) and packs the Mesa package named in `mesa/package.lock`, downloaded from the
  `kestrel-images` releases and refused unless its sha256 matches.
- Use `gradle assembleDebug`, not `gradle build`: `build` includes the release build, which stops without a release
  key.

**Release builds.** `tools/release-key.sh` creates a signing key and the file
`~/.config/kestrel/release-signing.properties` that the build reads it from (outside the repository; keep a copy of
both, since an update must be signed with the same key). Then `gradle assembleRelease` in `app/`. Without the key
the release build stops and names what is missing.

**The Google Play variant.** `KESTREL_PLAY=1 KESTREL_PRIVATE=0 gradle assembleDebug` builds the Play app from the same tree:
application ID `app.kestrel.linux.play`, its own version code (`app/play-version.properties`), its own lock file
(`app/gradle-play.lockfile`) and its own build folder (`app/build-play`, a link to a build disk). It is the public
edition only (with the private folder in the tree the build stops unless `KESTREL_PRIVATE=0`), and the standard build is
unchanged by it. Its release tasks sign with an upload key (`~/.config/kestrel/play-upload-signing.properties` or the
`KESTREL_PLAY_UPLOAD_*` variables), never with the release key. `tools/variant.sh` prints `play` or `standard`.

The Play bundle: `tools/play-upload-key.sh` (once) asks for a password and makes the upload key and its settings file in
`~/.config/kestrel` (keep a copy of that folder; it is a different key from the release key). Then
`tools/build-play-bundle.sh` runs the checks, fills the packs (`tools/play-packs.sh`), builds `bundleRelease`, copies the
bundle to `/srv/vm/kestrel-build/play/kestrel-play-<versionName>-<versionCode>.aab`, runs
`tools/check-play-bundle.sh --play` on it and prints how to install it on a device with bundletool's local testing.
Raise `versionCode` in `app/play-version.properties` before each upload.

### Mesa from source

The build uses the published Mesa package by default. To build it yourself (needs mmdebstrap, qemu-user-static with
binfmt registered, and unprivileged user namespaces):

```sh
tools/make-builder.sh        # build/mesa-builder-arm64.tar.zst: an arm64 Debian 13 build root with Mesa's dependencies
mesa/build-in-root.sh        # runs mesa/build-deb.sh inside that root through qemu-user; the package lands in build/out/
cd app && KESTREL_MESA_LOCAL=1 gradle assembleDebug
```

The compat build (for the Flatpak runtimes 22.08 and 23.08, built against a glibc 2.35 baseline) is a second flavor
of the same scripts, from the same Mesa release and patches:

```sh
tools/make-builder.sh --compat        # build/mesa-compat-builder-arm64.tar.zst: an arm64 Ubuntu 22.04 build root
KESTREL_MESA_FLAVOR=compat mesa/build-in-root.sh   # the package lands in build/out/ as kestrel-mesa-compat_<version>_arm64.deb
```

`KESTREL_MESA_LOCAL=1` lets the build take your own packages from `build/out/` even though their hashes differ from
`mesa/package.lock`. The Mesa version and its source checksum are in `mesa/version.sh`, Kestrel's patches in
`mesa/patches/`; `mesa/rebase.sh` moves the patches to a newer Mesa release. New published packages are uploaded
with `tools/publish-mesa.sh` (it uploads both), and `mesa/package.lock` is then updated to their names and sha256s.

### Windows apps

"Windows apps" in Install apps adds a bundle to a Linux system: an ARM64 build of Wine with FEX (x64 programs) and
Box64 (x86 programs) as its emulators, DXVK for Direct3D 8 to 11, VKD3D-Proton for Direct3D 12, and Kestrel's helpers from `guest/windows/` (the
launcher `kestrel-wine`, the menu sync and the "Windows apps" window). It is unpacked to `/opt/kestrel-windows` and
nothing of it is in the APK. Windows programs run as desktop windows on Wayland, sized to Kestrel's display scale.
Without root they start more slowly than with it, as every Linux program does in that mode.

The bundle is built from the sources pinned in `windows/pins.sh`, with Kestrel's Wine patches in
`windows/patches/wine/` (needs the same tools as Mesa from source):

```sh
windows/build-in-root.sh WORK OUT            # the full bundle; WORK keeps sources and objects, so it resumes
windows/build.sh --helpers-only OLD OUT      # repacks an existing bundle with the current guest/windows/ only
```

Bump `KESTREL_REVISION` in `windows/pins.sh` first; the bundle's values then go into `windows/package.lock` and the
app catalog's `windows-apps.app` (`tools/catalog.sh bump`), and `tools/publish-windows.sh` uploads it. The licence
texts of Wine, FEX, Box64, DXVK, VKD3D-Proton and the libraries in them travel with the bundle in
`/opt/kestrel-windows/share/licenses` and are listed in `THIRD-PARTY-NOTICES.md`.

Programs for Microsoft's .NET Framework need Wine Mono, which is not in the bundle: `kestrel-wine` offers to download it
from winehq.org into the user's Windows folder when the first such program is opened (`guest/windows/kestrel-wine-dotnet`
holds its version and checksum; change them with Wine's).

Windows programs count towards Android's process limit like the rest of the desktop: with Android's defaults the
whole Linux session, Windows programs included, is stopped (on Android 14, about a minute and a half after Notepad++
and 7-Zip File Manager were opened). Lift the limit as described under Install.

### Tests

```sh
(cd app && gradle testDebugUnitTest)   # the app's unit tests
(cd compositor && cargo test)          # the compositor's tests (headless; after app/build-native.sh)
tools/test-catalog.sh                  # the app catalog: format, repositories and install steps in a fake root
tools/test-bwrap-gpu.sh                # the Flatpak launcher's GPU decisions (fake runtimes, no device)
```

Scripts that drive a device (`tools/test-*.sh`, `tools/touch-inject.sh` and others) need `ANDROID_SERIAL` set to the
device's adb serial. Never run Gradle's `connected*` tasks against a device you care about: they uninstall the app,
and with it the installed Linux systems.

## Layout of the tree

- `app/` — the Android app `app.kestrel.linux`: session service, installer, desktop, input, settings. The app has
  an optional extension point (`app/src/main/java/app/kestrel/linux/ext/`) with a do-nothing default.
- `compositor/` — the Wayland compositor (Rust, Smithay with Kestrel's patches in `compositor/patches/`; Android
  backend, GPU buffer allocator, Xwayland), with its tests in `compositor/tests/`.
- `runtime/` — the runtime: the Burrow submodule (`runtime/upstream`), the launcher, `kestrel-init`,
  `kestrel-untar` and a small trap benchmark.
- `guest/` — what runs inside the Linux systems: the session package, the guest tools bundle the app mounts in every
  system, the input-method helpers, the app catalog (`guest/tools/share/apps`) and per-desktop integration.
- `mesa/` — the Mesa version pin, patch series, package lock and build scripts.
- `windows/` — the Windows apps bundle: source pins, Kestrel's Wine patches, package lock and build scripts; its
  helpers are in `guest/windows/`.
- `rootfs/`, `repo/` — the image builds and the Kestrel apt repository build.
- `protocols/` — notes on Kestrel's own sockets between the app and the guest.
- `tests/` — test fixtures, catalog test records and small device test programs.
- `tools/` — build, check, test and publishing scripts.

## Where images come from

The Linux systems the app installs are downloaded from the releases of
[tuanpham-dev/kestrel-images](https://github.com/tuanpham-dev/kestrel-images): the image index, the images, the app
catalog, the Kestrel apt repository and the Mesa package. Images and the catalog are signed (Ed25519); the app holds
the public keys (`rootfs/keys/`) and refuses anything that does not verify. Each image is built by `rootfs/build.sh`
(Debian and Ubuntu), `rootfs/build-fedora.sh` or `rootfs/build-arch.sh` from the distribution's own package
archives, plus Kestrel's packages built by `repo/build.sh`. The VA-API driver (`tools/build-va.sh`) is compiled on a
device inside a running system and is used only by the image builds.

## Licence

Copyright (C) 2026 Tuan Pham.

Kestrel is free software under the GNU General Public License, version 3 or (at your option) any later version (GPL-3.0-or-later). The
full text is in [`LICENSE`](LICENSE). Third-party components and their licences are listed in
[`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md) and in the app under Settings → About → Open-source licences.
[`LICENSE-EXCEPTION.md`](LICENSE-EXCEPTION.md) adds a GPL section 7 permission for Kestrel's own code to be combined with
Google's Play libraries in the Google Play build.
The runtime is a fork of Burrow (GPL-3.0) at
[github.com/tuanpham-dev/kestrel-burrow](https://github.com/tuanpham-dev/kestrel-burrow); Kestrel's Mesa patches are
under Mesa's MIT licence. The Windows apps bundle is not part of the APK; its components (Wine under
LGPL-2.1-or-later with Kestrel's patches in `windows/patches/wine/`, FEX, Box64, DXVK, VKD3D-Proton and the libraries in
them) and their licences are listed in the same notices file and shipped in the bundle.

## Problems and changes

Report problems and ask questions in the [issues](https://github.com/tuanpham-dev/kestrel/issues) of this
repository; say which device and Android version you use, and attach the logs from Settings → About → Export logs
when you can. Changes are welcome as pull requests; by sending one you agree that it is distributed under the GNU
General Public License, version 3 or later.
