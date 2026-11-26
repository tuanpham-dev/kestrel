#!/bin/sh
# Tests kestrel-desktopd's activity filter (pm_activity) on sample apt, dnf and pacman output.
# Runs on the PC: sh tools/test-desktopd-activity.sh
here=$(dirname "$0")
src="$here/../guest/session/bin/kestrel-desktopd"
eval "$(sed -n '/^# --- activity filter/,/^# --- end activity filter/p' "$src")"
fail=0
check() { # NAME EXPECTED INPUT
    got=$(printf '%b' "$3" | pm_activity)
    if [ "$got" = "$2" ]; then echo "ok   $1"; else echo "FAIL $1: got '$got', want '$2'"; fail=1; fi
}
check apt-unpack 'Unpacking libgtk-4-1:arm64 (4.18.6-1) ...' 'Selecting previously unselected package x.\nUnpacking libgtk-4-1:arm64 (4.18.6-1) ...\n(Reading database ... 35%\n'
check apt-setup 'Setting up gnome-shell (50.1-1) ...' 'Unpacking a (1) ...\nSetting up gnome-shell (50.1-1) ...\nW: some warning\n'
check apt-get 'Get:3 http://ports.ubuntu.com/ubuntu-ports noble/main arm64 libfoo arm64 1.0 [12.3 kB]' 'Get:3 http://ports.ubuntu.com/ubuntu-ports noble/main arm64 libfoo arm64 1.0 [12.3 kB]\nFetched 1 MB in 2s\n'
check apt-url-percent 'Get:1 http://x/a%2bb.deb [1 kB]' 'Get:1 http://x/a%2bb.deb [1 kB]\n'
check apt-triggers 'Processing triggers for man-db (2.12.0-4) ...' 'Setting up x ...\nProcessing triggers for man-db (2.12.0-4) ...\n'
check apt-warning '' 'dpkg: warning: ignoring\nWarning: Installing is slow\n'
check dnf5-install 'Installing foo-1.0-1.fc43.aarch64 ...' '[ 7/45] Installing foo-1.0-1.fc43.aarch64 ...\n'
check dnf5-install-meter 'Installing mathjax-winie6-fonts' '[ 7/31] Installing mathjax-winie6-fonts 100% |   8.0 MiB/s |  57.0 KiB |  00m00s\n'
check dnf5-summary '' 'Installing:\n firefox  aarch64\nInstalling dependencies:\nTransaction Summary:\n Installing 29 packages\n'
check dnf5-download-then-run 'Installing atril-0:1.28.7-2.fc4' '[29/29] firefox-0:160.0-1.fc45.aarch64  100% |   0.0   B/s |   0.0   B |  00m00s\nRunning transaction\n[26/31] Installing atril-0:1.28.7-2.fc4 100% | 149.3 MiB/s |  14.3 MiB |  00m01s\n'
check dnf5-scriptlet 'Running scriptlet foo-1.0' '[ 8/45] Running scriptlet: foo-1.0\n'
check dnf4-install 'Installing bar-2.0-1.fc40.aarch64 1/45' '  Installing       : bar-2.0-1.fc40.aarch64     1/45\n'
check dnf5-download-name 'Downloading mathjax-vector-fonts-0:2.7.4-25' '[25/29] mathjax-vector-fonts-0:2.7.4-25 100% |   0.0   B/s |   0.0   B |  00m00s\n>>> Already downloaded\n'
check dnf5-total '' '[29/29] Total                           100% |   0.0   B/s |   0.0   B |  00m00s\n[ 1/31] Verify package files            100% |  80.0   B/s |  29.0   B |  00m00s\n[ 2/31] Prepare transaction             100% |  95.0   B/s |  29.0   B |  00m00s\n'
check dnf-download-meter '' '[1/45] foo-1.0 100% | 2.1 MiB/s | 1.2 MiB | 00m01s\n'
check dnf-redraw 'Downloading foo' 'Downloading foo\r[#####     ] 50%\r'
check pacman-install 'installing gtk4...' '(3/10) installing gtk4                  [######################] 100%\r(3/10) installing gtk4...\n'
check pacman-download 'downloading foo-1.0-1-aarch64.pkg.tar.xz...' ':: Retrieving packages...\ndownloading foo-1.0-1-aarch64.pkg.tar.xz...\n'
check pacman-warning '' 'warning: foo is up to date\n'
check apt-remove 'Removing vlc (3.0.21-1) ...' '(Reading database ... 35%\nRemoving vlc (3.0.21-1) ...\n'
check apt-remove-summary '' 'The following packages will be REMOVED:\n  vlc\n0 upgraded, 0 newly installed, 1 to remove\n'
check dnf5-remove 'Removing vlc-1:3.0.21-1.fc45.aarch64' 'Removing:\n vlc  aarch64\n[ 3/12] Removing vlc-1:3.0.21-1.fc45.aarch64 100% | 1.0 KiB/s | 2.0 KiB | 00m00s\n'
check dnf5-remove-header '' 'Removing dependent packages:\nRemoving unused dependencies:\n Removing 5 packages\n'
check dnf4-erase 'Erasing vlc-3.0.21-1.fc45.aarch64 1/5' '  Erasing          : vlc-3.0.21-1.fc45.aarch64     1/5\n'
check pacman-remove 'removing vlc...' '(2/3) removing vlc                       [######################] 100%\r(2/3) removing vlc...\n'
check pacman-remove-plain 'removing vlc...' 'checking dependencies...\nremoving vlc...\n'
check blank '' '\n\n   \n'
check control-chars 'Setting up abc ...' 'Setting up a\033[1mb\007c ...\n'
long=$(printf 'x%.0s' $(seq 1 300))
got=$(printf 'Unpacking %s\n' "$long" | pm_activity | tr -d "\n" | wc -c)
if [ "$got" -eq 200 ]; then echo "ok   cap-200"; else echo "FAIL cap-200: $got"; fail=1; fi

# the catalog of one request: resolved once (pin_catalog), then every step of the request reads that folder, whatever is switched
# in between; the next request reads the new one
eval "$(sed -n '/^# --- catalog pin/,/^# --- end catalog pin/p' "$src")"
CT=$(mktemp -d)
trap 'rm -rf "$CT"' EXIT
mkdir -p "$CT/store/1" "$CT/store/2" "$CT/builtin"
: > "$CT/store/1/ORDER"; : > "$CT/store/2/ORDER"
ln -s "$CT/store/1" "$CT/current"
catlink=$CT/current catbuiltin=$CT/builtin
printf '#!/bin/sh\necho "$KESTREL_APP_CATALOG" >> "$CT_LOG"\n' > "$CT/kestrel-app"; chmod 755 "$CT/kestrel-app"
CT_LOG=$CT/log; export CT_LOG
ALC=stale
pin_catalog                                  # request 1
if [ -z "$ALC" ]; then echo "ok   catalog-change-clears-list"; else echo "FAIL catalog-change-clears-list: '$ALC'"; fail=1; fi
want1=$(cd "$CT/store/1" && pwd -P); want2=$(cd "$CT/store/2" && pwd -P)
"$CT/kestrel-app"                            # step 1
ln -s "$CT/store/2" "$CT/current.new" && mv -T "$CT/current.new" "$CT/current" 2>/dev/null || { rm -f "$CT/current"; ln -s "$CT/store/2" "$CT/current"; }
( "$CT/kestrel-app" ) &                      # step 2 (a background step of the same request): after the switch
wait
pin_catalog                                  # request 2
"$CT/kestrel-app"
got=$(cat "$CT_LOG")
if [ "$got" = "$want1
$want1
$want2" ]; then echo "ok   catalog-pinned-per-request"; else echo "FAIL catalog-pinned-per-request: got '$got'"; fail=1; fi
rm -f "$CT/current"; ln -s "$CT/nowhere" "$CT/current"; pin_catalog
if [ "$KESTREL_APP_CATALOG" = "$CT/builtin" ]; then echo "ok   catalog-dangling-falls-back"; else echo "FAIL catalog-dangling-falls-back: '$KESTREL_APP_CATALOG'"; fail=1; fi
exit $fail
