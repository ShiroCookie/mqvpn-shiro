#!/bin/sh
# Installiert mqvpn-gui nach /usr/local/bin, mit Startmenü-Eintrag und polkit-Regel.
# Aufruf: sudo ./install.sh [pfad/zu/mqvpn-gui]   (Standard: target/release/mqvpn-gui)
# Im Release-Paket liegen mqvpn-gui und mqvpn (Client) neben diesem Script; beide werden installiert.
set -eu
D=$(cd "$(dirname "$0")" && pwd)
if [ -x "$D/mqvpn-gui" ]; then DEF=$D/mqvpn-gui; else DEF=$D/target/release/mqvpn-gui; fi
BIN=${1:-$DEF}
[ "$(id -u)" = 0 ] || { echo "bitte mit sudo ausführen"; exit 1; }
[ -x "$BIN" ] || { echo "$BIN fehlt – erst bauen: cargo build --release"; exit 1; }
install -o root -g root -m 755 "$BIN" /usr/local/bin/mqvpn-gui
[ -x "$D/mqvpn" ] && install -o root -g root -m 755 "$D/mqvpn" /usr/local/bin/mqvpn
install -o root -g root -m 644 "$D/dist/mqvpn-gui.desktop" /usr/share/applications/mqvpn-gui.desktop
install -o root -g root -m 644 "$D/dist/org.mqvpn.gui.policy" /usr/share/polkit-1/actions/org.mqvpn.gui.policy
command -v pkexec >/dev/null || echo "Hinweis: pkexec fehlt (Paket polkitd/pkexec bzw. polkit installieren)"
command -v mqvpn >/dev/null || [ -x /usr/local/bin/mqvpn ] || echo "Hinweis: mqvpn-Client nicht gefunden – im Repo-Wurzelverzeichnis ./build.sh && sudo install -m 755 build/mqvpn /usr/local/bin/"
echo "fertig: Startmenü → mqvpn, oder mqvpn-gui im Terminal"
