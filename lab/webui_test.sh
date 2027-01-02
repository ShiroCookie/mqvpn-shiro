#!/usr/bin/env bash
# Die WebUI gegen einen echten Server: wer darf zugreifen, Clients anlegen und
# verbinden, neuer Schlüssel, Löschen, Neustart, Bedienung im echten Browser.
#   lab/webui_test.sh [Ordner für Bilder]      QR_PY=python-mit-zxingcpp  prüft den QR-Code
set -u
D=$(cd "$(dirname "$0")" && pwd); R=$(dirname "$D")
M=${MQVPN_BIN:-$R/build/mqvpn}; W=${WEBUI_BIN:-$R/webui/target/debug/mqvpn-webui}
SHOTS=${1:-}; T=$(mktemp -d /tmp/webui_lab.XXXX); chmod 711 "$T"; PIDS=(); CPID=""
trap 'kill "${PIDS[@]}" $CPID 2>/dev/null; sleep 0.3; "$D/teardown.sh" 2>/dev/null; rm -rf "$T"' EXIT
FAIL=0
ok() { if [ "$1" = "$2" ]; then echo "ok   $3"; else echo "FAIL $3: $1, erwartet $2"; FAIL=1; fi; }
up() { "$@" >/dev/null 2>&1 && echo ja || echo nein; }

"$D/setup.sh" >/dev/null
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -keyout "$T/k" -out "$T/c" -days 2 -nodes -subj /CN=t 2>/dev/null
mkdir "$T/ui" "$T/conf"; cp "$T/k" "$T/c" "$T/ui/"
cat > "$T/conf/server.conf" <<EOF
# mein Server
[Interface]
Listen = 10.9.9.9:4433
TunName = mqvpns
Subnet = 10.0.0.0/24
[TLS]
Cert = $T/c
Key = $T/k
[Auth]
; alle zusammen
Key = gemeinsam
[Control]
Listen = 127.0.0.1:9090
[Hybrid]
Enabled = true
EgressAllow = 192.168.50.0/24
EOF
printf '%s\n' '[Server]' 'Address = 10.9.9.9:4433' 'Insecure = true' '[Auth]' 'Key = gemeinsam' '[Multipath]' 'Path = ca' \
    '[Hybrid]' 'Enabled = true' 'Tcp = stream' > "$T/boost.conf"
chmod 640 "$T/conf/server.conf"; cp "$T/conf/server.conf" "$T/before"
server() { ip netns exec ls "$M" --config "$T/conf/server.conf" --mode server > "$T/server.log" 2>&1 & SPID=$!; PIDS+=($SPID); sleep 1; }
server
echo "geheimes Passwort" | "$W" set-password --state "$T/ui"
chown -R nobody "$T/ui"
ip netns exec ls "$W" helper --user nobody --config "$T/conf/server.conf" --mqvpn "$M" --socket "$T/h.sock" --work "$T/work" 2> "$T/helper.log" & PIDS+=($!)
sleep 0.3; chmod 666 "$T/h.sock"
ip netns exec ls setpriv --reuid=65534 --regid=65534 --clear-groups "$W" serve --state "$T/ui" --cert "$T/ui/c" --key "$T/ui/k" --helper "$T/h.sock" 2> "$T/web.log" & WPID=$!; PIDS+=($WPID)
sleep 0.5

J=$T/jar; CSRF=""
# call NETNS HOST PATH [BODY]
call() {
    local a=(-sk -m 8 -b "$J" -c "$J"); [ -z "${4:-}" ] || a+=(-H "Origin: https://$2:8444" -H 'Content-Type: application/json' -H "X-CSRF: $CSRF" -d "$4")
    ip netns exec "$1" curl "${a[@]}" "https://$2:8444/api/$3"
}
field() { python3 -I -c 'import json,sys; v=json.load(sys.stdin); print(eval(sys.argv[1], {"v": v}))' "$1" 2>/dev/null; }
reach() { ip netns exec "$1" curl -sk -m 3 -o /dev/null -w '%{http_code}' "https://$2:8444/"; }
connect() { ip netns exec lc "$M" "$@" --tun-name mqvpn0 --path ca > "$T/client.log" 2>&1 & CPID=$!; for _ in $(seq 40); do ip -n lc addr show mqvpn0 2>/dev/null | grep -q "inet " && break; sleep 0.2; done; sleep 0.5; }
hang() { kill $CPID 2>/dev/null; wait $CPID 2>/dev/null; CPID=""; }

echo "== wer kommt überhaupt hin"
ok "$(reach ls 127.0.0.1)" 200 "der Server selbst"
ok "$(reach li 192.168.50.1)" 200 "Gerät im Heimnetz"
ok "$(reach li 45.10.0.1)" 000 "Gerät mit öffentlicher Adresse"
ok "$(reach lc 172.16.10.2)" 000 "Gerät hinter einem Router"

# Tunnel eines fremden VPN-Anbieters auf demselben Server
python3 -I - <<'PY' &
import fcntl, os, select, struct
f = []
for ns in ("ls", "li"):
    n = os.open(f"/var/run/netns/{ns}", os.O_RDONLY); os.setns(n, os.CLONE_NEWNET)
    t = os.open("/dev/net/tun", os.O_RDWR); fcntl.ioctl(t, 0x400454CA, struct.pack("16sH22x", b"prov", 0x1001)); f.append(t)
while True:
    for t in select.select(f, [], [])[0]: os.write(f[1 - f.index(t)], os.read(t, 2000))
PY
PROV=$!; PIDS+=($PROV); sleep 0.5
for x in ls:10.8.0.5 li:10.8.3.9; do ip -n ${x%:*} addr add ${x#*:}/16 dev prov; ip -n ${x%:*} link set prov up; done
ok "$(up ip netns exec li ping -c1 -W2 10.8.0.5)" ja "fremder Tunnel steht"
ok "$(reach li 10.8.0.5)" 000 "Gerät in einem fremden Tunnel"
kill $PROV

# 40 Verbindungen, die den TLS-Anfang byteweise schicken
ip netns exec li python3 -I - > "$T/slow" <<'PY' &
import socket, time
c = []
for i in range(40):
    s = socket.create_connection(("192.168.50.1", 8444), 3); s.settimeout(0.01); c.append(s)
hello = bytes.fromhex("16030100c8010000c40303") + bytes(190)
t = time.time(); alive = len(c)
for b in hello:
    for s in c[:]:
        try:
            s.send(bytes([b]))
            if s.recv(1) == b"": raise OSError
        except TimeoutError: pass
        except OSError: c.remove(s)
    if time.time() - t < 1.5: first = len(c)
    if not c or time.time() - t > 25: break
    time.sleep(0.5)
print(first, len(c), round(time.time() - t))
PY
SLOW=$!; sleep 3
ok "$(reach ls 127.0.0.1)" 200 "ein Gerät blockiert, andere kommen hinein"

echo "== Clients"
CSRF=$(call ls 127.0.0.1 login '{"password":"geheimes Passwort"}' | field 'v["csrf"]')
ok "${#CSRF}" 64 "angemeldet"
ok "$(call ls 127.0.0.1 settings '{"link_host":"10.9.9.9:4433"}')" "{}" "Adresse gesetzt"
ok "$(call ls 127.0.0.1 clients/add '{"name":"Müllers Handy","ip":"10.0.0.77"}' | field 'v["live"]')" True "angelegt"
L=$(call ls 127.0.0.1 clients/link '{"name":"Müllers Handy"}' | field 'v["link"]')
ok "${L:0:8}" mqvpn:// "Link"
connect --connect "$L"
ok "$(up ip netns exec lc ping -c1 -W2 -I mqvpn0 10.0.0.1)" ja "Client mit dem Link im Tunnel"
ok "$(call ls 127.0.0.1 overview | field 'v["clients"][0]["user"]+" "+v["clients"][0]["vpn_ip"]')" "Müllers Handy 10.0.0.77" "steht in der Übersicht"
ok "$(reach lc 10.0.0.1)" 200 "WebUI durch den Tunnel"
# eine Verbindung, die beim Abschalten schon offen ist
ip netns exec lc timeout 10 python3 -I - > "$T/open" <<'PY' &
import http.client, ssl, time
c = http.client.HTTPSConnection("10.0.0.1", 8444, context=ssl._create_unverified_context(), timeout=5)
c.request("GET", "/"); r = c.getresponse(); r.read(); print(r.status, flush=True)
time.sleep(2)
try: c.auto_open = 0; c.request("GET", "/"); print(c.getresponse().status)
except (http.client.HTTPException, OSError): print("zu")
PY
OPEN=$!; sleep 1
call ls 127.0.0.1 settings '{"allow_tunnel":false}' >/dev/null; wait $OPEN
ok "$(paste -sd' ' "$T/open")" "200 zu" "offene Verbindung aus dem Tunnel endet beim Abschalten"
ok "$(reach lc 10.0.0.1)" 000 "durch den Tunnel, abgeschaltet"
ok "$(reach lc 192.168.50.1)" 000 "durch den Tunnel über die Heimnetz-Adresse, abgeschaltet"
# TCP boost: der Server selbst baut die Verbindung auf, Absender ist seine eigene Adresse
hang; connect --config "$T/boost.conf"
ok "$(reach lc 192.168.50.1)" 000 "dasselbe mit TCP boost"
ok "$(call ls 127.0.0.1 overview | field 'v["stats"]["tcp_flows_total"] > 0')" True "TCP boost war dabei wirklich an"
hang; connect --connect "$L"
call ls 127.0.0.1 settings '{"allow_tunnel":true}' >/dev/null

[ -z "${SHORT:-}" ] || { tail -n 4 "$T/client.log"; exit $FAIL; }

echo "== neuer Schlüssel, Löschen, Neustart"
call ls 127.0.0.1 clients/renew '{"name":"Müllers Handy"}' >/dev/null; sleep 1
ok "$(call ls 127.0.0.1 overview | field 'len(v["clients"])')" 0 "alte Verbindung sofort weg"
hang; connect --connect "$L"
ok "$(up ip netns exec lc ping -c1 -W1 -I mqvpn0 10.0.0.1)" nein "alter Link geht nicht mehr"
hang; L2=$(call ls 127.0.0.1 clients/link '{"name":"Müllers Handy"}' | field 'v["link"]'); connect --connect "$L2"
ok "$(up ip netns exec lc ping -c1 -W2 -I mqvpn0 10.0.0.1)" ja "neuer Link geht"
hang; kill $SPID; wait $SPID 2>/dev/null
ok "$(call ls 127.0.0.1 overview | field '"läuft nicht" in v["error"]')" True "Server steht: klare Meldung"
ok "$(call ls 127.0.0.1 clients/add '{"name":"offline"}' | field 'v["live"]')" False "anlegen ohne Server"
server; connect --connect "$L2"
ok "$(up ip netns exec lc ping -c1 -W2 -I mqvpn0 10.0.0.1)" ja "nach dem Neustart noch gültig"
call ls 127.0.0.1 clients/remove '{"name":"Müllers Handy"}' >/dev/null; call ls 127.0.0.1 clients/remove '{"name":"offline"}' >/dev/null; sleep 1
ok "$(call ls 127.0.0.1 overview | field 'len(v["clients"])')" 0 "gelöscht = getrennt"
ok "$(up cmp "$T/before" "$T/conf/server.conf")" ja "INI wieder wie am Anfang"
ok "$(stat -c %a "$T/conf/server.conf")" 640 "Rechte der INI"
hang

wait $SLOW; read -r a b c < "$T/slow"
ok "$a $b" "12 0" "höchstens 12 Verbindungen je Gerät, langsame nach ${c} s getrennt"

echo "== Browser"
SH=$(call ls 127.0.0.1 clients/link '{"name":null}' | field 'v["link"]'); connect --connect "$SH"
ip netns exec ls node "$D/webui_browser.js" "geheimes Passwort" "${SHOTS:-$T}" || FAIL=1
if [ -n "${QR_PY:-}" ]; then
    ok "$("$QR_PY" -I -c 'import sys,zxingcpp;from PIL import Image; print(zxingcpp.read_barcodes(Image.open(sys.argv[1]))[0].text)' "${SHOTS:-$T}/qr.png")" "$(cat "${SHOTS:-$T}/qr.txt")" "QR-Code = Link"
fi
hang
ok "$(grep -c "gemeinsam\|mqvpn://" "$T/web.log" "$T/helper.log" | grep -vc ":0")" 0 "kein Schlüssel in den Logs"

echo "== Aufwand"
c() { awk '{print $14+$15}' /proc/$WPID/stat; }; a=$(c); sleep 10
echo "     Web-Teil ohne offene Seite: $(( $(c) - a )) CPU-Ticks in 10 s, $(awk '/VmRSS/{print $2}' /proc/$WPID/status) KB RAM"
s() { awk '{print $14+$15}' /proc/$SPID/stat; }; a=$(c); a2=$(s); for _ in 1 2 3 4 5; do call ls 127.0.0.1 overview >/dev/null; sleep 2; done
echo "     mit offener Übersicht (5 Abfragen in 10 s): Web-Teil $(( $(c) - a )), Server $(( $(s) - a2 )) CPU-Ticks"
[ $FAIL = 0 ] && echo "alles ok" || { echo "FEHLER"; tail -n 5 "$T/web.log" "$T/helper.log" "$T/server.log" "$T/client.log"; }
exit $FAIL
