# Firefox's hooks (sourced by kestrel-app, root only). Repository recipe "mozilla" (Ubuntu): Mozilla's apt
# repository with its `firefox` pinned at 1000 above Ubuntu's snap stub, and snapd kept off the system
# (pin -1: there is no snapd here, and its half-installed state breaks dpkg). Where Firefox is an ordinary
# package (Debian, Fedora, Arch) there is nothing to set up.

# Ubuntu: no half-installed snapd, the snapd pin, Mozilla's repository and the firefox pin (idempotent, no
# network; the key is the shipped one unless a downloaded one has replaced it). Run at every Linux start
# (06-kestrel-setup) and by the app's install.
mozilla_setup_files() {
    [ "$DISTRO" = ubuntu ] && [ "$PMK" = apt ] || return 0
    # an install of the stub that failed leaves snapd half installed: clear it
    if [ -z "$R" ] && dpkg -s snapd 2>/dev/null | grep -q '^Status: .* \(half\|unpacked\|failed\)'; then
        dpkg --remove --force-remove-reinstreq --force-depends snapd >/dev/null 2>&1 || true
    fi
    mkdir -p "$R/etc/apt/keyrings" "$R/etc/apt/preferences.d" "$R/etc/apt/sources.list.d"
    put "$R/etc/apt/preferences.d/kestrel-no-snapd" 'Package: snapd
Pin: release *
Pin-Priority: -1
'
    key_install "$CAT/keys/mozilla.asc" /etc/apt/keyrings/packages.mozilla.org.asc own
    [ -s "$R/etc/apt/keyrings/packages.mozilla.org.asc" ] || return 0   # no key: no repository
    put "$R/etc/apt/sources.list.d/mozilla.sources" 'Types: deb
URIs: https://packages.mozilla.org/apt
Suites: mozilla
Components: main
Architectures: arm64
Signed-By: /etc/apt/keyrings/packages.mozilla.org.asc
'
    put "$R/etc/apt/preferences.d/mozilla" 'Package: firefox*
Pin: origin packages.mozilla.org
Pin-Priority: 1000
'
}

recipe_mozilla_setup() { # ID
    mozilla_setup_files
    [ "$DISTRO" = ubuntu ] && [ -s "$R/etc/apt/keyrings/packages.mozilla.org.asc" ] || return 0
    key_refresh "$CAT/keys/mozilla.asc" https://packages.mozilla.org/apt/repo-signing-key.gpg "$R/etc/apt/keyrings/packages.mozilla.org.asc"
}
# Mozilla's entry stays: Linux rewrites it at every start and the desktop sets rely on it
recipe_mozilla_remove() { return 0; }

# Linux writes Mozilla's entry at every start: always there
recipe_mozilla_present() { return 0; }
