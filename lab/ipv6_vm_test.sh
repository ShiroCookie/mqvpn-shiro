#!/bin/bash
# ipv6_vm_test.sh DIR SCENARIO...: the Linux client with the server's IPv4 and IPv6
# address, in a VM (for hosts without IPv6). Needs virtme-ng, qemu-system-x86, a
# linux-image package and a terminal (else: script -qec "..." /dev/null).
# DIR must be empty or from an earlier run and gets the certificate.
#   MQVPN=build/mqvpn    the binary to test
#   OLD=/path/to/mqvpn   an older one, for no6old and v4srvold
#   KERNEL=/boot/vmlinuz-...
# Scenarios: both no6 no6old v4srv v4srvold no4 mixed only6 only4 ks readd lose6
if [ "${1:-}" != --in-vm ]; then
    HERE=$(cd "$(dirname "$0")" && pwd); D=$(realpath "$1"); shift
    # the VM sees DIR, but its own /tmp: run copies
    cp "${MQVPN:-$HERE/../build/mqvpn}" "$D/new"; cp "$0" "$D/in-vm.sh"
    [ -z "${OLD:-}" ] || cp "$OLD" "$D/old"
    [ -f "$D/c.pem" ] || openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 \
        -keyout "$D/k.pem" -out "$D/c.pem" -days 30 -nodes -subj /CN=t 2>/dev/null
    exec vng -r "${KERNEL:-$(ls /boot/vmlinuz-* | tail -1)}" --disable-kvm --user root --cpus 1 \
        --memory 1G --rwdir="$D" --exec "bash $D/in-vm.sh --in-vm $D $*"
fi
W=$2 NEW=$2/new OLD=$2/old; shift 2; KS=
declare -A N
mount -t tmpfs t /run 2>/dev/null; mkdir -p /run/netns
modprobe -a tun veth ip_tables ip6_tables iptable_filter ip6table_filter xt_comment 2>/dev/null
for n in C S; do ip netns add $n; ip -n $n link set lo up; done
for l in a b; do
  ip link add c$l type veth peer name s$l; ip link set c$l netns C; ip link set s$l netns S
  ip netns exec C sysctl -qw net.ipv6.conf.c$l.accept_dad=0; ip netns exec S sysctl -qw net.ipv6.conf.s$l.accept_dad=0
  ip -n C link set c$l up; ip -n S link set s$l up
done
N[1]=a; N[2]=b
addr() { # line, 4|6 : give the client line that family
  local i=1; [ $1 = b ] && i=2
  if [ $2 = 4 ]; then ip -n C addr add 192.168.$i.1/24 dev c$1; ip -n C route add default via 192.168.$i.254 dev c$1 metric ${i}00
  else ip -n C -6 addr add fd0$i::1/64 dev c$1 nodad; ip -n C -6 route add default via fd0$i::254 dev c$1 metric ${i}00; fi; }
noaddr() { ip -n C addr flush dev ca scope global; ip -n C addr flush dev cb scope global; ip -n C route flush default 2>/dev/null; ip -n C -6 route flush default 2>/dev/null; }
for i in 1 2; do l=${N[$i]}; ip -n S addr add 192.168.$i.254/24 dev s$l; ip -n S -6 addr add fd0$i::254/64 dev s$l nodad; done
ip -n S addr add 10.9.9.9/32 dev lo; ip -n S -6 addr add fd99::9/128 dev lo
ip netns exec S sysctl -qw net.ipv4.ip_forward=1
echo '127.0.0.1 localhost
fd99::9 vpn.test
10.9.9.9 vpn.test' > /run/hosts; mount --bind /run/hosts /etc/hosts
PSK=$($NEW --genkey)
srv() { printf "[Interface]\nTunName = mq0\nListen = $1:4433\nSubnet = 10.0.0.0/24\nLogLevel = info\n[TLS]\nCert = $W/c.pem\nKey = $W/k.pem\n[Auth]\nKey = $PSK\n[Multipath]\nScheduler = wlb\n" > /run/s.conf
  ip netns exec S $NEW --config /run/s.conf > /run/s.log 2>&1 & SP=$!; sleep 2; }
cli() { local b=$1; shift; { printf "[Server]\nAddress = vpn.test:4433\nInsecure = true\n[Auth]\nKey = $PSK\n[Interface]\nLogLevel = info\n$KS\n[Multipath]\nScheduler = wlb\n"; for p; do echo "Path = $p"; done; } > /run/c.conf
  ip netns exec C $b --config /run/c.conf > /run/c.log 2>&1 & CP=$!; T0=$(date +%s%N); }
up() { local i; for ((i=0;i<${1:-60};i++)); do t=$(ip -n C -o link show type tun | awk -F": " "NR==1{print \$2}") && [ -n "$t" ] && ip netns exec C ping -I $t -c1 -W1 -q 10.0.0.1 >/dev/null 2>&1 && { echo "  Tunnel steht nach $(( ($(date +%s%N)-T0)/1000000 )) ms"; return 0; }; sleep 0.2; done; echo "  KEIN Tunnel nach $(( ($(date +%s%N)-T0)/1000000 )) ms"; return 1; }
cnt() { local l; for l in a b; do echo "  Server empfing auf $l: v4 $(ip netns exec S iptables -nvxL INPUT | awk -v d=s$l '$6==d && /dpt:4433/ && $3=="ACCEPT"{print $1}')  v6 $(ip netns exec S ip6tables -nvxL INPUT | awk '/dpt:4433/ && /ACCEPT/' | awk -v d=s$l '$0 ~ d {print $1}')"; done; }
fw() { ip netns exec S iptables -F; ip netns exec S ip6tables -F; for l in a b; do
  if [ "$1" != no4 ]; then ip netns exec S iptables -A INPUT -i s$l -p udp --dport 4433 -j ACCEPT; else ip netns exec S iptables -A INPUT -p udp --dport 4433 -j DROP; fi
  if [ "$1" != no6 ]; then ip netns exec S ip6tables -A INPUT -i s$l -p udp --dport 4433 -j ACCEPT; else ip netns exec S ip6tables -A INPUT -p udp --dport 4433 -j DROP; fi; done; }
logs() { grep -E "path |server:|unusable|kill|ERR|WRN" /run/c.log | grep -v "path_mgr: path" | cut -c1-170 | head -${1:-12} | sed 's/^/    /'; }
stop() { kill -0 $CP || { echo "  client gone:"; tail -5 /run/c.log; }; kill $CP; wait $CP 2>/dev/null; kill $SP; wait $SP 2>/dev/null; noaddr; KS=; }
for s in "$@"; do echo "== $s"; noaddr; case $s in
  both)    fw; addr a 4; addr a 6; addr b 4; addr b 6; srv '[::]'; cli $NEW ca cb; up; sleep 3; cnt; logs; stop;;
  no6)     fw no6; addr a 4; addr a 6; srv '[::]'; cli $NEW ca; up; sleep 1; cnt; logs; stop;;
  no6old)  fw no6; addr a 4; addr a 6; srv '[::]'; cli $OLD ca; up 40; cnt; logs; stop;;
  v4srv)   fw; addr a 4; addr a 6; srv 0.0.0.0; cli $NEW ca; up; cnt; logs; stop;;
  v4srvold) fw; addr a 4; addr a 6; srv 0.0.0.0; cli $OLD ca; up 40; cnt; logs; stop;;
  no4)     fw no4; addr a 4; addr a 6; srv '[::]'; cli $NEW ca; up; cnt; logs; stop;;
  mixed)   fw; addr a 4; addr b 6; srv '[::]'; cli $NEW ca cb; up; sleep 4; cnt; logs; stop;;
  only6)   fw; addr a 6; srv '[::]'; cli $NEW ca; up; cnt; logs; stop;;
  only4)   fw; addr a 4; srv '[::]'; cli $NEW ca; up; cnt; logs; stop;;
  ks)      fw; KS='KillSwitch = true'; addr a 4; addr a 6; srv '[::]'; cli $NEW ca; up; cnt; ip netns exec C ip6tables -S | grep 4433; ip netns exec C iptables -S | grep 4433; logs; stop;;
  readd)   fw; addr a 4; addr b 4; addr b 6; srv '[::]'; cli $NEW ca cb; up; sleep 3; cnt
           ip -n C link set cb down; sleep 2; ip -n C link set cb up; ip -n C -6 addr add fd02::1/64 dev cb nodad 2>/dev/null; ip -n C route replace default via 192.168.2.254 dev cb metric 200; ip -n C -6 route replace default via fd02::254 dev cb metric 200
           sleep 9; echo "  nach Trennen und Wiederkommen von b:"; cnt; logs 20; stop;;
  lose6)   fw; addr a 4; addr b 4; addr b 6; srv '[::]'; cli $NEW ca cb; up; sleep 3; cnt
           ip -n C -6 addr del fd02::1/64 dev cb; sleep 9; echo "  nach Wegfall von IPv6 auf b:"; cnt; logs 20; stop;;
esac; done
echo FERTIG
