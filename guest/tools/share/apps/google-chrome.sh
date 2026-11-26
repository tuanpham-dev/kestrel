# Google Chrome's hooks (sourced by kestrel-app, root only).

# The entries: exactly the one Chrome's own package writes (apt), and its dnf file with and without Kestrel's additions.
google_apt_entry() {
    echo '### THIS FILE IS AUTOMATICALLY CONFIGURED ###
# Changes to this file will not be preserved.
# This file will not be recreated if removed.
X-Repolib-Name: Google Chrome
Types: deb
URIs: https://dl.google.com/linux/chrome-stable/deb/
Suites: stable
Components: main
Architectures: arm64
Signed-By: /usr/share/keyrings/google-chrome.gpg'
}
google_dnf_entry() {
    echo '[google-chrome]
name=google-chrome
baseurl=https://dl.google.com/linux/chrome/rpm/stable/aarch64
enabled=1
gpgcheck=1
gpgkey=file:///etc/pki/rpm-gpg/kestrel-google.asc
skip_if_unavailable=1'
}
google_dnf_vendor_entry() {
    echo '[google-chrome]
name=google-chrome
baseurl=https://dl.google.com/linux/chrome/rpm/stable/aarch64
enabled=1
gpgcheck=1
gpgkey=https://dl.google.com/linux/linux_signing_key.pub'
}
# what the package leaves in /etc/default/google-chrome
google_defaults_package='repo_add_once="false"
repo_reenable_on_distupgrade="true"'

# Repository recipe "google" (Debian, Ubuntu, Fedora): exactly the entry Chrome's own package writes, at its own
# file name, so that the package finds it and rewrites it with the same content: one entry whatever the
# package does (a second one with another key makes `apt-get update` fail). /etc/default/google-chrome with
# repo_add_once="false" keeps the package and its daily cron job from adding their own. When an entry of Google's
# is there already and is not Kestrel's, it is left alone, but the defaults file is still written (recorded apart
# in google-chrome.suppress, which does not claim the entry).
recipe_google_setup() { # ID
    id=$1
    if repo_foreign "$id" dl.google.com/linux/chrome; then
        if [ ! -e "$R/etc/default/google-chrome" ]; then
            put "$R/etc/default/google-chrome" 'repo_add_once="false"
'
            mkdir -p "$STATE_DIR"
            echo /etc/default/google-chrome > "$STATE_DIR/google-chrome.suppress"
        fi
        return 0
    fi
    case $PMK in
    apt)
        key_put "$id" /usr/share/keyrings/google-chrome.gpg "$CAT/keys/google-chrome.gpg" https://dl.google.com/linux/linux_signing_key.pub || return 1
        entry_put "$id" /etc/apt/sources.list.d/google-chrome.sources "$(google_apt_entry)
"
        ;;
    dnf)
        key_put "$id" /etc/pki/rpm-gpg/kestrel-google.asc "$CAT/keys/google.asc" https://dl.google.com/linux/linux_signing_key.pub || return 1
        entry_put "$id" /etc/yum.repos.d/google-chrome.repo "$(google_dnf_entry)
"
        ;;
    *) return 0 ;;
    esac
    if [ ! -e "$R/etc/default/google-chrome" ]; then
        put "$R/etc/default/google-chrome" 'repo_add_once="false"
'
        rec_add "$id" /etc/default/google-chrome
    fi
}
google_adopt() { # ID: Chrome's own entry, key and defaults file, exactly as the package writes them
    case $PMK in
    apt) adopt_exact "$1" /etc/apt/sources.list.d/google-chrome.sources "$(google_apt_entry)" && adopt_key "$1" /usr/share/keyrings/google-chrome.gpg "$CAT/keys/google-chrome.gpg" || true ;;
    dnf) adopt_exact "$1" /etc/yum.repos.d/google-chrome.repo "$(google_dnf_entry)" "$(google_dnf_vendor_entry)" && adopt_key "$1" /etc/pki/rpm-gpg/kestrel-google.asc "$CAT/keys/google.asc" || true ;;
    esac
    if [ -f "$(rec_path "$1")" ]; then
        adopt_exact "$1" /etc/default/google-chrome 'repo_add_once="false"' "$google_defaults_package" || true
    fi
    return 0
}
# the entry, the key and the defaults file Kestrel recorded (the package leaves them after a plain remove)
recipe_google_remove() { # ID
    [ -f "$(rec_path "$1")" ] || google_adopt "$1"
    if [ -f "$STATE_DIR/google-chrome.suppress" ]; then
        while IFS= read -r f; do
            [ "$f" = /etc/default/google-chrome ] && [ "$(cat "$R$f" 2>/dev/null)" = 'repo_add_once="false"' ] && rm -f "$R$f"
        done < "$STATE_DIR/google-chrome.suppress"
        rm -f "$STATE_DIR/google-chrome.suppress"
    fi
    [ -f "$(rec_path "$1")" ] || return 0
    repo_drop "$1"
    [ "$PMK" != dnf ] || [ "$KEYS_KEPT" = 1 ] || rpm_key_drop eb4c1bfd4f042f6dddccec917721f63bd38b4796
}

app_flags_kind() { echo chrome; }
app_wrapper_target() { echo /opt/google/chrome/google-chrome; }

# 0 when the entry file the setup writes (or the vendor's own name for it) is there
recipe_google_present() { # ID
    case $PMK in
        apt) any_exists /etc/apt/sources.list.d/google-chrome.sources /etc/apt/sources.list.d/google-chrome.list ;;
        dnf) exists /etc/yum.repos.d/google-chrome.repo ;;
        *) return 0 ;;
    esac
}
