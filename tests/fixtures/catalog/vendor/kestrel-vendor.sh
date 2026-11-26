# The test vendor's hooks: GitHub CLI's own repository (tests/fixtures/catalog/vendor; sourced by kestrel-app, root only).
# A vendor the APK has never used: its source entry and key come with the catalog, as a published catalog may add them.

github_apt_entry() {
    echo 'Types: deb
URIs: https://cli.github.com/packages
Suites: stable
Components: main
Architectures: arm64
Signed-By: /usr/share/keyrings/githubcli-archive-keyring.gpg'
}
github_dnf_entry() {
    echo '[gh-cli]
name=packages for the GitHub CLI
baseurl=https://cli.github.com/packages/rpm
enabled=1
gpgcheck=1
gpgkey=file:///etc/pki/rpm-gpg/kestrel-github.asc
skip_if_unavailable=1'
}

# Repository recipe "github" (Debian, Ubuntu, Fedora): the source and its key, written only when no source names the vendor yet.
recipe_github_setup() { # ID
    id=$1
    repo_foreign "$id" cli.github.com/packages && return 0
    case $PMK in
    apt)
        key_put "$id" /usr/share/keyrings/githubcli-archive-keyring.gpg "$CAT/keys/github.gpg" https://cli.github.com/packages/githubcli-archive-keyring.gpg || return 1
        entry_put "$id" /etc/apt/sources.list.d/github-cli.sources "$(github_apt_entry)
"
        ;;
    dnf)
        key_put "$id" /etc/pki/rpm-gpg/kestrel-github.asc "$CAT/keys/github.asc" https://cli.github.com/packages/githubcli-archive-keyring.asc || return 1
        entry_put "$id" /etc/yum.repos.d/github-cli.repo "$(github_dnf_entry)
"
        ;;
    esac
}
# the entry and key Kestrel recorded; on Fedora the key imported into the rpm database goes too
recipe_github_remove() { # ID
    [ -f "$(rec_path "$1")" ] || return 0
    repo_drop "$1"
    [ "$PMK" != dnf ] || [ "$KEYS_KEPT" = 1 ] || rpm_key_drop 7f38bbb59d064dbcb3d84d725612b36462313325
}

# the wrapper patch: /usr/local/bin/gh runs /usr/bin/gh (flags of kind "none" are empty)
app_flags_kind() { echo none; }
app_wrapper_target() { echo /usr/bin/gh; }

# 0 when the entry file the setup writes is there
recipe_github_present() { # ID
    case $PMK in
        apt) any_exists /etc/apt/sources.list.d/github-cli.sources /etc/apt/sources.list.d/github-cli.list ;;
        dnf) exists /etc/yum.repos.d/github-cli.repo ;;
        *) return 0 ;;
    esac
}
