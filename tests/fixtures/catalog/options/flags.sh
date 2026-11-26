# TEST CATALOG (tests/fixtures/catalog/options): the catalog's flags.sh with --kestrel-test-option added for chromium and chrome.
# Keep it equal to guest/tools/share/apps/flags.sh apart from those two lines.
# Kestrel's options for the apps that need them, computed at each start (sourced by the wrappers and
# options files kestrel-app writes: /opt/kestrel/tools/share/apps/flags.sh, from the read-only bundle, so the
# options follow app updates and live in one place). POSIX sh.
#   kestrel_flags chromium    Chromium: the options of the session package's /etc/chromium.d/kestrel-wayland
#                             (a test compares the two lists), and --no-sandbox when it has no sandbox
#   kestrel_flags chrome      Google Chrome
#   kestrel_flags electron    VS Code
# Android's keyboard (text-input v3) and video decoded by Android's hardware decoder through Kestrel's
# VA-API driver (not one Chromium knows, hence VaapiIgnoreDriverChecks).

# 0 when Chromium has a sandbox here: unprivileged user namespaces, or its setuid helper. Android gives
# apps no user namespaces, but the helper works in both modes (really in root mode, emulated by the
# runtime in normal mode). Without it Chromium refuses to start, so then it runs without its sandbox.
kestrel_sandbox_ok() {
    unshare -Ur true 2>/dev/null && return 0
    for h in /usr/lib/chromium/chrome-sandbox /usr/lib64/chromium-browser/chrome-sandbox; do
        [ -u "$h" ] && return 0
    done
    return 1
}

kestrel_flags() {
    case ${1:-} in
        chromium)
            printf '%s' '--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3 --enable-features=AcceleratedVideoDecodeLinuxGL,AcceleratedVideoDecodeLinuxZeroCopyGL,VaapiVideoDecoder,VaapiIgnoreDriverChecks'
            kestrel_sandbox_ok || printf '%s' ' --no-sandbox'
            printf '%s' ' --kestrel-test-option'
            ;;
        chrome)
            printf '%s' '--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3 --kestrel-test-option'
            ;;
        electron)
            printf '%s' '--ozone-platform=wayland --enable-wayland-ime --wayland-text-input-version=3'
            ;;
    esac
}
