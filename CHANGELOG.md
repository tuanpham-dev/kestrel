# Changelog

All notable changes to Kestrel are listed here, newest first. Releases and their APKs are on the
[Releases](https://github.com/tuanpham-dev/kestrel/releases) page.

## 0.3.0 — 2026-12-30

The 0.3.0 betas become the regular release. Compared with 0.2.4:

- **Game controllers**, Bluetooth, USB or on screen, in Linux games, Windows programs and web browsers.
- **Windows apps:** Direct3D 12, .NET Framework programs, and Uninstall for `.msi` programs.
- **GPU on Mali, Xclipse and PowerVR** (experimental, not yet tested on those chips).
- A game layout per app, ready-made game layouts, and layouts as files.

The full lists are in the three beta entries below, with their known limits.

## 0.3.0-beta3 — 2026-12-30

A beta from the `venus-beta` branch, on GitHub only: 0.3.0-beta2 with game controllers.

### Added
- **Game controllers.** A Bluetooth or USB controller connected to Android works in Linux games, Flatpak games and
  Windows programs as an Xbox 360 controller, with vibration. It can be connected or disconnected while a game runs.
  This works in normal mode and in root mode.
- **On-screen game controller.** A new game layout can start from "Game controller": two analog sticks, D-pad, A, B, X, Y,
  shoulder buttons and triggers that games see as a real controller. Any control of a layout can be set to a controller
  button or stick.
- **A game layout per app.** In the game layout list, a layout's menu has "Open with" the app in front. That app then always
  brings its own layout, and the other apps keep the one picked last.
- **Ready-made game layouts.** A new layout can start as Shooter, Racing or Platform game.
- **Game layouts as files.** "Save as a file" in a layout's menu saves it anywhere Android's file picker reaches, and
  "New layout" has "From a file" to open one, for example from another device.
- **Direct3D 12 in Windows programs**, with VKD3D-Proton.
- **.NET Framework programs.** The first time one is opened, Kestrel offers to download Wine Mono (43 MB), a free
  replacement for Microsoft's .NET Framework. It can also be added in the settings of Windows apps.

- **Uninstall for `.msi` programs** in the Windows apps window. It names the other programs that go with the package.

### Changed
- "New layout" first shows a list of what to start from, then asks for the name.
- In "New layout", the start "Gamepad defaults" is now called "Keys and mouse".

### Fixed
- **Title bar wider than the window.** A game that draws at the screen's full resolution but asks for a smaller window
  (SuperTuxKart) had a title bar across the whole screen and opened in the corner.
- **Missing title bars after DeX.** Windows of GTK programs (Thunar, Mousepad) opened in DeX or as app windows had no title
  bar back on the desktop.
- **Chromium's address bar** did not open the keyboard on a tap when it had the focus since the window opened.
- **Fedora XFCE:** the top-left desktop icon was partly under the panel.
- **Recording a keyboard shortcut.** In XFCE's keyboard settings, pressing a shortcut that was already in use ran its
  command instead of recording it.
- **Touch shell:** letters and icons on the home screen could miss small pieces on Snapdragon devices.
- **Windows programs too small in newer KDE Plasma** (seen on Fedora). They follow Kestrel's display scale again.
- **Controllers in Firefox.** Firefox did not find a connected controller (without root), since Android does not let
  apps list the folder it searches first. Connect the controller before opening the page that uses it.
- **.NET programs with a status bar** (KeePass, for one) stopped with "Unhandled exception": Kestrel's Windows theme
  now has the parts Wine Mono paints them with. Comes with a new Windows apps download.
- **Windows .msi installers** opened small on high-resolution screens; they are now drawn at the screen's size. Comes with
  a new Windows apps download.
- **A Windows installer that stops responding** no longer holds up every other Windows program at the next start.
- **.NET programs with a WPF window** (ILSpy, for one) ended while drawing their first text: Windows' common font names
  now lead to the Liberation fonts. Both come with a new Windows apps download.
- **Controllers in Chromium.** Each controller is now also a joystick device (`/dev/input/js0`), the only kind Chromium
  reads. In root mode too, also on kernels without the joystick driver.
- **Slow games with V-Sync.** Android lowered the screen to 60 Hz under a game, which then lost much of its speed. While
  something redraws quickly, Kestrel now asks for the screen's full rate.
- **App windows (DeX):** a program that asked for its window to come forward could bring another program's window instead.

### Known limits
- Windows programs see controllers, and the Windows fixes above arrive, after Windows apps is updated in Install apps
  (11.16-k26).
- The installer of Microsoft's newer .NET (6 and later) stops at "Processing". Programs made for .NET Framework work.
- ILSpy 8 and other WPF programs on newer .NET sometimes end while starting.

## 0.3.0-beta2 — 2026-12-22

A beta from the `venus-beta` branch, on GitHub only: 0.3.0-beta1 with the fix of 0.2.4.

### Fixed
- **Slow mouse with "Keep pointer in Linux".** The pointer of an external mouse now moves at Android's own speed,
  with the same pointer speed setting and acceleration. Fast movements were up to three times slower before.

## 0.3.0-beta1 — 2026-12-14

A beta from the `venus-beta` branch, on GitHub only. Adreno devices behave as in 0.2.3.

### Added
- **GPU on non-Snapdragon devices (experimental).** On Mali, Xclipse and PowerVR GPUs, Linux programs draw
  through Android's own Vulkan driver (Venus), and OpenGL works on top of it (Zink). That covers native apps,
  X11 apps and Flatpak apps, and hardware video decoding in those sessions. Nothing has been tested on those
  chips yet. Each session draws a small test image before the desktop opens: if Android's driver fails it, that
  session draws in software and later sessions stay in software until GPU rendering is switched off and on in
  Settings → Display, which then says the GPU is paused.
- KDE Plasma (Debian) and GNOME run on these devices with their own compositing in software and their apps on
  the GPU. KDE Plasma on Fedora and Arch Linux ARM needs a Snapdragon GPU: a session on these devices starts
  XFCE instead and says why in its log.

### Known limits
- Frames are copied once on their way to the screen; a faster direct route is not enabled yet.
- A Linux program asking for more GPU memory than Kestrel's limit waits instead of getting an error.

## 0.2.4 — 2026-12-22

### Fixed
- **Slow mouse with "Keep pointer in Linux".** The pointer of an external mouse now moves at Android's own speed,
  with the same pointer speed setting and acceleration. Fast movements were up to three times slower before.

## 0.2.3 — 2026-12-14

### Added
- **GPU and hardware video for Flatpak apps.** Flatpak apps now draw on the Adreno GPU and decode video in
  hardware, like apps from the system's own packages, on the freedesktop.org runtimes 22.08, 23.08, 24.08, 25.08
  and 26.08. Settings → Display → Graphics has a "GPU for Flatpak apps" switch (on by default); one app can opt
  out with `flatpak override --user --env=KESTREL_FLATPAK_GPU=0 APP_ID` (undo with
  `flatpak override --user --unset-env=KESTREL_FLATPAK_GPU APP_ID`).

### Changed
- GNOME Software's packaging order is no longer set by Kestrel. Where Kestrel had set it and the value is still
  exactly the list Kestrel wrote, it is reset to GNOME Software's default once.
- Linux programs spend less time in Kestrel's runtime in Normal (no root) mode: fewer system calls are caught, and
  file owners, working folders and open folders are remembered between calls.

## 0.2.2 — 2026-12-09

### Added
- **Kestrel on Google Play** (closed test): a separate app, `app.kestrel.linux.play`, with Debian (XFCE, KDE Plasma or
  GNOME) and Windows programs, its systems and Windows support delivered by Google Play. It installs next to this app.
  See the website for how to join the test.
- Settings → About has a link to the privacy policy.

### Fixed
- Tapping a browser's address bar (Firefox, Chromium) on XFCE no longer lifts the desktop past the field when the
  keyboard opens; the field you tapped stays in view until the browser says where its cursor is.
- In trackpad mode the keyboard lift follows the pointer, not where the finger landed.
- A Linux system restored from a backup can be backed up again (the restore no longer leaves hard-link records pointing
  at a temporary folder); systems restored earlier are repaired when they start.

## 0.2.1 — 2026-12-08

### Changed
- The APK's signature no longer carries Google's dependency-info block (an encrypted blob only Google can read), so
  F-Droid-style repositories such as IzzyOnDroid can list Kestrel. Nothing else changed in the app.

### Added
- A website with every feature and screenshots: https://tuanpham-dev.github.io/kestrel/

## 0.2.0 — 2026-12-08

### Added
- **Windows apps.** "Windows apps" in Install apps adds Wine to a Linux system (an ARM64 build, with FEX for x64
  programs, Box64 for x86 programs and DXVK for Direct3D 8 to 11), downloaded once and kept up to date from Install
  apps. Open an installer or a program (.exe, .msi) from the file manager to run it; installed programs appear in the
  desktop's menu with "(Windows)" after their name. The Windows apps window lists programs and their options (size,
  light or dark look), and shows the licences of what the bundle contains.
- **PC keyboard height.** Drag the handle at the top of the PC keyboard to make its keys taller or shorter, kept
  for portrait and landscape separately; a double tap on the handle brings back Medium. TalkBack offers Taller and
  Shorter on it.

### Fixed
- The runtime handles `openat2()` with `RESOLVE_BENEATH` (used by newer versions of tar) instead of refusing it.
- After the screen size changes (a rotation, a resized DeX window), XFCE's panel and dock fill the new width at once, and windows that no longer fit are moved back onto the screen.
- Linux programs see only the screen's current size; the list of display sizes no longer grows with every rotation.
- With Samsung DeX on, Alt+Tab opens DeX's own app switcher instead of doing nothing.
- GNOME on Debian (GNOME 48) follows a rotation: the desktop and its top bar fill the screen in both orientations, and open windows stay open.
- Fedora's XFCE desktop shows its icons and opens its menu on a press and hold, also in DeX.
- Chromium on Fedora XFCE has its title bar with minimise, maximise and close, from its very first start.
- On GNOME (Ubuntu, Fedora, Arch), X11 programs started from Kestrel's app list open instead of failing with "Authorization required".
- Typing with Android's keyboard stays in step with fields that change their own text, such as Chromium's address bar: a field the program clears or completes is no longer overwritten by earlier typing.
- X11 dialogs and menus (XFCE's Keyboard and Mouse settings, menus of X11 GTK programs) are drawn whole, with the right icons, at first sight.
- X11 dialogs get Kestrel's title bar with minimise, maximise and close, and X11 programs that ask for full screen at start get it.
- XFCE's Applications menu on Debian shows its category icons.
- An icon theme chosen in XFCE's Appearance settings reaches X11 programs started afterwards, without a restart.
- A program's own window icon is shown in the window switcher and on its app window in Android's recents when its menu entry names an icon the theme lacks; X11 programs' icons too.
- An icon a program changes while it runs reaches its app window and Kestrel's window switcher.
- In app windows, a dialog (Thunar's Preferences) opens centred over its program at its own size, and a program's main window opens at its own size after a start-up question (Mousepad's restore question).
- The desktop window's quick-menu handle stays in place when the PC keyboard lifts or zooms the picture.
- In the Touch shell, a dialog that cannot be resized opens centred between the bars.
- In DeX, a Linux program started while Kestrel is in the background opens its window, or, where Android does not allow that, shows a notification that opens it.
- With the Touch shell, Samsung DeX gives each Linux app its own window, as the setup wizard and Settings → Windows say. The shell's window stays its Home, and a card in Apps brings that app's window to the front; out of DeX the apps fill the shell again.
- Kestrel's window switcher shows the latest icon of an X11 program without a menu entry when the program changes it, also while the switcher is open.
- The Touch shell no longer opens Android's keyboard on a tap on Home or Apps after its window changed size (Samsung DeX turned on or off).
- In KDE Plasma and GNOME, the picture lifts for the text field just tapped when Android's keyboard opens, instead of for the field typed in before, which lifted the new field out of view until the first letter.
- GNOME on Fedora and Ubuntu (GNOME 50 and newer) answers typing and touch at once: its apps drew a new frame only every 4.3 seconds, so after the first key the next ones showed up together seconds later.

### Known limits
- Samsung's recents keep the icon an app window first showed; a later icon change shows in Kestrel's window switcher only.
- Windows programs count towards Android's process limit like the rest of the desktop; lift it as the README's
  Install section describes, or the whole session may be stopped.
- A game set to full resolution draws lower resolutions in the top-left corner; a program's menu in a small app
  window is drawn scaled down to fit; the very first app window after installing Windows apps may once open below
  the screen edge.

## 0.1.1 — 2026-11-29

### Added
- **Window switcher (Alt+Tab).** Holding Alt and pressing Tab shows the open windows, like XFCE's own switcher:
  a grid of app icons and titles (or previews of each window), or a list. Most recently used first; Shift+Tab,
  the arrow keys and Esc work; a tap or click on a tile switches to it; Alt+Q closes the selected window. Colours
  follow the XFCE theme, and titles are drawn in any script. Options (minimised windows, all workspaces, one entry
  per app, frame, raise, previews, grid or list) are in XFCE Settings → Window Switcher. Works in the Touch shell too.
- **Switch windows by touch.** The quick panel's second page has a Switch windows button that opens the switcher;
  tap the window you want.
- **XFCE keyboard shortcuts.** Settings → Keyboard and Settings → Mouse and Touchpad open, and shortcuts set under
  Application Shortcuts work, including XFCE's defaults (for example Super+E for the file manager).

### Fixed
- The runtime's test suite skips its branch-protection checks on CPUs without them.

### Known limits
- Titles in Japanese, Chinese or emoji show as boxes until the Linux system has fonts for them.
- In XFCE's Keyboard and Mouse settings only the shortcuts have an effect; key repeat, layout and pointer speed do
  not apply on Wayland.

## 0.1.0 — 2026-11-26

First public release.

- A Linux desktop on Android without root: Debian, Ubuntu, Fedora or Arch Linux with XFCE, KDE Plasma or GNOME.
- Linux apps draw straight to the screen through Kestrel's own Wayland compositor.
- GPU acceleration on Adreno devices: Vulkan through Turnip and OpenGL through Zink.
- Linux apps as their own Android windows (Samsung DeX and pop-up view), reopening at the size and place they
  were left.
- Touch, trackpad mode, three-finger gestures and a quick panel; Android's keyboard opens for Linux text fields;
  a key row, a full PC keyboard and an on-screen gamepad with custom layouts.
- Install apps: one-tap installs of common Linux apps on every distribution.
- Clipboard shared between Android and Linux.
- Open-source licences page in Settings → About.
