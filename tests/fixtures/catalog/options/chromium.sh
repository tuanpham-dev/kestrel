# TEST CATALOG (tests/fixtures/catalog/options): the catalog's chromium.sh with --kestrel-test-option added to Arch's flag block.
# Keep it equal to guest/tools/share/apps/chromium.sh apart from that line.
# Chromium's hooks (sourced by kestrel-app, root only).

# Repository recipe "debian" (Ubuntu: Chromium and Thunderbird, whose own packages are snap stubs): Debian 13's
# repository and its security repository, pinned so that nothing else comes from Debian. Both apps share
# the three files; each app's .repo record lists them, and the last one removed deletes them.
# The files of the old `kestrel-browser chromium` (one stanza, no security repository, no Thunderbird pin) are
# adopted as they are, byte for byte, and rewritten: Thunderbird's pin and trixie-security are added.
debian_old_sources='Types: deb
URIs: https://deb.debian.org/debian
Suites: trixie
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.pgp'
debian_old_prefs='Package: *
Pin: release o=Debian
Pin-Priority: 50

Package: chromium chromium-common chromium-sandbox chromium-l10n
Pin: release o=Debian
Pin-Priority: 500'
recipe_debian_setup() { # ID
    mkdir -p "$R/etc/apt/keyrings" "$R/etc/apt/preferences.d" "$R/etc/apt/sources.list.d"
    adopt_exact "$1" /etc/apt/sources.list.d/debian-chromium.sources "$debian_old_sources" || true
    adopt_exact "$1" /etc/apt/preferences.d/debian-chromium "$debian_old_prefs" || true
    key_put "$1" /etc/apt/keyrings/kestrel-debian-archive.asc "$CAT/keys/debian-archive.asc" "" || return 1
    entry_put "$1" /etc/apt/sources.list.d/debian-chromium.sources 'Types: deb
URIs: https://deb.debian.org/debian
Suites: trixie
Components: main
Signed-By: /etc/apt/keyrings/kestrel-debian-archive.asc

Types: deb
URIs: https://security.debian.org/debian-security
Suites: trixie-security
Components: main
Signed-By: /etc/apt/keyrings/kestrel-debian-archive.asc
'
    # 1001 for Thunderbird: above Ubuntu's snap stub, whatever its version
    entry_put "$1" /etc/apt/preferences.d/debian-chromium 'Package: *
Pin: release o=Debian
Pin-Priority: 50

Package: chromium chromium-common chromium-sandbox chromium-l10n
Pin: release o=Debian
Pin-Priority: 500

Package: thunderbird thunderbird-l10n-*
Pin: release o=Debian
Pin-Priority: 1001
'
    # an app of this recipe that is installed already (the old kestrel-browser put Chromium there) uses these files
    # too: its record lists them, so that removing the other app does not take its repository away
    for other in chromium thunderbird; do
        [ "$other" != "$1" ] || continue
        case $(state "$other") in installed|unpatched) ;; *) continue ;; esac
        for f in /etc/apt/sources.list.d/debian-chromium.sources /etc/apt/preferences.d/debian-chromium /etc/apt/keyrings/kestrel-debian-archive.asc; do
            rec_any "$f" && rec_add "$other" "$f"
        done
    done
}
recipe_debian_remove() { repo_drop "$1"; }

# Options. Debian and Ubuntu: /etc/chromium.d/kestrel-apps (shell, every file of /etc/chromium.d is sourced at each
# start); the session package's /etc/chromium.d/kestrel-wayland, when there, already holds the flags and this file is
# skipped. Fedora: a shell block in /etc/chromium/chromium.conf (chromium-browser.sh sources it, then lets a
# CHROMIUM_USER_FLAGS from the person's environment replace CHROMIUM_FLAGS: the block adds to CHROMIUM_FLAGS, so the
# vendor's own flags stay) and the sandbox helper's permission. Arch: a static block in
# /etc/chromium-flags.conf (its launcher reads a flag list, no shell).
app_flags_kind() { echo chromium; }
app_options_skip() { # FILE
    [ "$1" = /etc/chromium.d/kestrel-apps ] && [ -e "$R/etc/chromium.d/kestrel-wayland" ]
}
app_options_block() { # FILE
    case $1 in
        /etc/chromium.d/kestrel-apps)
            echo 'if [ -r /opt/kestrel/tools/share/apps/flags.sh ]; then
    . /opt/kestrel/tools/share/apps/flags.sh
    export CHROMIUM_FLAGS="$CHROMIUM_FLAGS $(kestrel_flags chromium)"
fi' ;;
        /etc/chromium/chromium.conf)
            echo 'if [ -r /opt/kestrel/tools/share/apps/flags.sh ]; then
    . /opt/kestrel/tools/share/apps/flags.sh
    CHROMIUM_FLAGS="$CHROMIUM_FLAGS $(kestrel_flags chromium)"
fi' ;;
        /etc/chromium-flags.conf)
            echo '--ozone-platform=wayland
--enable-wayland-ime
--wayland-text-input-version=3
--kestrel-test-option' ;;
    esac
}
# Fedora: the sandbox helper ships root-owned (0755) without the setuid bit, and Chromium then does not start. Made
# setuid, recorded as "mode ORIGINAL PATH" in the marker so that __unpatch restores it; a package update
# resets it, __refresh sets it again at the next start. The original mode the marker holds stays whatever it was;
# a helper with any other mode than the package's 0755 is not touched.
app_options_extra() { # ID FILE
    [ "$2" = /etc/chromium/chromium.conf ] || return 0
    h=$FEDORA_HELPER
    old=$(sed -n 's/^mode \([0-7]\{3,4\}\) .*/\1/p' "$(marker_path "$1")" 2>/dev/null | head -n 1)
    if [ -f "$R$h" ] && [ ! -u "$R$h" ]; then
        if [ "$(stat -c %a "$R$h")" = 755 ] && { [ -n "$TEST" ] || [ "$(stat -c %u "$R$h")" = 0 ]; }; then
            [ -n "$old" ] || old=0755
            chmod 4755 "$R$h"
        else
            klog "$h has another mode than the package's 0755, left as it is"
        fi
    fi
    [ -z "$old" ] || LINES="$LINES
mode $old $h"
}

# 0 when Debian's entry (shared by Chromium and Thunderbird) is there
recipe_debian_present() { exists /etc/apt/sources.list.d/debian-chromium.sources; }
