#!/usr/bin/env bash
pkill -f "python3 -I .*udp_[d]elay_relay" 2>/dev/null
pkill -f "mqvpn --config [/]tmp/lat" 2>/dev/null
pkill -x boringtun-cli 2>/dev/null
pkill -f "iperf3 [-]s" 2>/dev/null
sleep 0.5
for n in lc lra lrb ls li; do ip netns del $n 2>/dev/null; done
rm -f /var/run/wireguard/wgc.sock /var/run/wireguard/wgs.sock
true
