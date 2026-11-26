# VS Code: one definition read by kestrel-app and by the Kestrel app
name	VS Code
line	Code editor · from Microsoft's repository
source	Microsoft
letter	V
icon	icons/vscode.png
category	development
pkgs.debian	code
pkgs.ubuntu	code
pkgs.fedora	code
installed	/usr/share/code/code
patched	/var/lib/kestrel/apps/vscode.patched
launchers	com.microsoft.VSCode code com.microsoft.VSCode.UrlHandler code-url-handler
cmds	code
repo.debian	microsoft
repo.ubuntu	microsoft
repo.fedora	microsoft
patch.debian	wrapper
patch.ubuntu	wrapper
patch.fedora	wrapper
# approx.*: whole megabytes of download, added to a selection's size while the source is not set up. Measured on the tablet on 18 Nov 2026
# (kestrel-desktopd size app:ID after __repo-setup, on Debian 13, Ubuntu 26.04 and Fedora 45; arm64).
approx.debian	263
approx.ubuntu	263
approx.fedora	383
