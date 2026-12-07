# Windows apps: Kestrel's bundle of Wine (ARM64, with x86 and x64 translation) and DXVK, unpacked to /opt/kestrel-windows.
# Read by kestrel-app and by the Kestrel app. The bundle-* keys describe the one download (no ".<distribution>": the
# file is the same on every distribution); bundle-url is the folder the file is fetched from (bundle-url/bundle-file).
# pkgs.*: the distribution's libraries Wine loads, plus zstd and tar for the unpack.
name	Windows apps
line	Run Windows programs and games
letter	W
icon	icons/windows-apps.png
category	system
needs	2
pkgs.debian	libxkbregistry0 libxkbcommon0 libwayland-client0 libwayland-egl1 libegl1 libgl1 libvulkan1 libfreetype6 libfontconfig1 libgnutls30t64 libdbus-1-3 libudev1 libpulse0 libx11-6 libxext6 libxcomposite1 libxcursor1 libxfixes3 libxi6 libxinerama1 libxrandr2 libxrender1 libxxf86vm1 zstd tar
pkgs.ubuntu	libxkbregistry0 libxkbcommon0 libwayland-client0 libwayland-egl1 libegl1 libgl1 libvulkan1 libfreetype6 libfontconfig1 libgnutls30t64 libdbus-1-3 libudev1 libpulse0 libx11-6 libxext6 libxcomposite1 libxcursor1 libxfixes3 libxi6 libxinerama1 libxrandr2 libxrender1 libxxf86vm1 zstd tar
pkgs.fedora	libxkbcommon libwayland-client libwayland-egl libglvnd-egl libglvnd-glx vulkan-loader freetype fontconfig gnutls dbus-libs systemd-libs pulseaudio-libs libX11 libXext libXcomposite libXcursor libXfixes libXi libXinerama libXrandr libXrender libXxf86vm zstd tar
pkgs.arch	libxkbcommon wayland libglvnd vulkan-icd-loader freetype2 fontconfig gnutls dbus systemd-libs libpulse libx11 libxext libxcomposite libxcursor libxfixes libxi libxinerama libxrandr libxrender libxxf86vm zstd tar
installed	/opt/kestrel-windows/VERSION
launchers	app.kestrel.WindowsApps
bundle-version	11.16-k23
bundle-file	kestrel-windows_11.16-k23_arm64.tar.zst
bundle-size	90116050
bundle-unpacked	884725871
bundle-sha256	1d934b45b93f58fb09c15b04c2f3339047f91f8d8267059ab22dfd547e835236
bundle-url	https://github.com/tuanpham-dev/kestrel-images/releases/download/windows
