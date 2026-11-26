# VS Code's hooks (sourced by kestrel-app, root only).

# The entries: Kestrel's, and Microsoft's own documented dnf file (what a person copies from their page).
microsoft_apt_entry() {
    echo 'Types: deb
URIs: https://packages.microsoft.com/repos/code
Suites: stable
Components: main
Architectures: arm64
Signed-By: /usr/share/keyrings/microsoft.gpg'
}
microsoft_dnf_entry() {
    echo '[code]
name=Visual Studio Code
baseurl=https://packages.microsoft.com/yumrepos/vscode
enabled=1
autorefresh=1
type=rpm-md
gpgcheck=1
gpgkey=file:///etc/pki/rpm-gpg/kestrel-microsoft.asc
skip_if_unavailable=1'
}
microsoft_dnf_vendor_entry() {
    echo '[code]
name=Visual Studio Code
baseurl=https://packages.microsoft.com/yumrepos/vscode
enabled=1
autorefresh=1
type=rpm-md
gpgcheck=1
gpgkey=https://packages.microsoft.com/keys/microsoft.asc'
}

# Repository recipe "microsoft" (Debian, Ubuntu, Fedora). apt: the entry and key at the paths the package
# itself uses (its postinst then finds both and adds nothing; on Debian its postrm deletes them on a plain
# remove, tolerated), and debconf's code/add-microsoft-repo=false so that it never adds a second entry. dnf: the
# rpm adds no repository at all, so Kestrel writes it.
recipe_microsoft_setup() { # ID
    id=$1
    case $PMK in
    apt)
        repo_foreign "$id" packages.microsoft.com/repos/code && return 0
        debconf_set "code code/add-microsoft-repo boolean false"
        key_put "$id" /usr/share/keyrings/microsoft.gpg "$CAT/keys/microsoft.gpg" https://packages.microsoft.com/keys/microsoft.asc || return 1
        entry_put "$id" /etc/apt/sources.list.d/vscode.sources "$(microsoft_apt_entry)
"
        ;;
    dnf)
        repo_foreign "$id" packages.microsoft.com/yumrepos/vscode && return 0
        key_put "$id" /etc/pki/rpm-gpg/kestrel-microsoft.asc "$CAT/keys/microsoft.asc" https://packages.microsoft.com/keys/microsoft.asc || return 1
        entry_put "$id" /etc/yum.repos.d/vscode.repo "$(microsoft_dnf_entry)
"
        ;;
    esac
}
# Remove takes the vendor's own entry too, one that has exactly its content and is on no record (the package
# wrote it, or the person copied Microsoft's file): with its key
microsoft_adopt() { # ID
    case $PMK in
    apt) adopt_exact "$1" /etc/apt/sources.list.d/vscode.sources "$(microsoft_apt_entry)" && adopt_key "$1" /usr/share/keyrings/microsoft.gpg "$CAT/keys/microsoft.gpg" || true ;;
    dnf) adopt_exact "$1" /etc/yum.repos.d/vscode.repo "$(microsoft_dnf_entry)" "$(microsoft_dnf_vendor_entry)" && adopt_key "$1" /etc/pki/rpm-gpg/kestrel-microsoft.asc "$CAT/keys/microsoft.asc" || true ;;
    esac
    return 0
}
# the entry and key Kestrel recorded (they may be gone already: `rm -f`), debconf's answer, and on Fedora the
# key imported into the rpm database
recipe_microsoft_remove() { # ID
    [ -f "$(rec_path "$1")" ] || microsoft_adopt "$1"
    [ -f "$(rec_path "$1")" ] || return 0
    repo_drop "$1"
    case $PMK in
        apt) debconf_purge code ;;
        dnf) [ "$KEYS_KEPT" = 1 ] || rpm_key_drop bc528686b50d79e339d3721ceb3e94adbe1229cf ;;
    esac
}

app_flags_kind() { echo electron; }
app_wrapper_target() { echo /usr/share/code/bin/code; }

# 0 when the entry file the setup writes (or the vendor's own name for it) is there
recipe_microsoft_present() { # ID
    case $PMK in
        apt) any_exists /etc/apt/sources.list.d/vscode.sources /etc/apt/sources.list.d/vscode.list ;;
        dnf) exists /etc/yum.repos.d/vscode.repo ;;
        *) return 0 ;;
    esac
}
