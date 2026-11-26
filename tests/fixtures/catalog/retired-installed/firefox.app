# Firefox, retired: an app that is commonly installed, for the installed case (tests/fixtures/catalog/retired-installed)
# its marker is a file this fixture's test makes in the fake root; the entry stays listed, as installed, only while it is there
name	Firefox
line	Web browser
letter	F
icon	icons/firefox.png
category	internet
pkgs.debian	firefox-esr
pkgs.ubuntu	firefox
pkgs.fedora	firefox
pkgs.arch	firefox
installed.debian	/usr/lib/firefox-esr/firefox-esr
installed.ubuntu	/usr/lib/firefox/firefox
installed.fedora	/usr/lib64/firefox/firefox
installed.arch	/usr/lib/firefox/firefox
launchers.debian	firefox-esr
launchers.ubuntu	firefox
launchers.fedora	org.mozilla.firefox
launchers.arch	firefox
retired	1
