# Changelog

All notable changes to Kestrel are listed here, newest first. Releases and their APKs are on the
[Releases](https://github.com/tuanpham-dev/kestrel/releases) page.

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
