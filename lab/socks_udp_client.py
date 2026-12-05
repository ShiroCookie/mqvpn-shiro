#!/usr/bin/env python3
"""SOCKS5-UDP-Test: UDP ASSOCIATE am Proxy, dann COUNT Pakete à SIZE Byte mit
RATE Paketen/s an ein UDP-Echo (lab: `socks_udp_client.py echo` in netns li).
Gibt Verlust und Laufzeit (p50/p99) aus.

  socks_udp_client.py echo [port]
  socks_udp_client.py <proxy-ip> <proxy-port> <ziel-ip> <ziel-port> [COUNT SIZE RATE]
"""
import socket
import struct
import sys
import time


def echo(port):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("0.0.0.0", port))
    while True:
        d, a = s.recvfrom(65535)
        s.sendto(d, a)


def main():
    if sys.argv[1] == "echo":
        echo(int(sys.argv[2]) if len(sys.argv) > 2 else 9000)
        return
    px, pp, dst, dp = sys.argv[1], int(sys.argv[2]), sys.argv[3], int(sys.argv[4])
    count = int(sys.argv[5]) if len(sys.argv) > 5 else 1000
    size = int(sys.argv[6]) if len(sys.argv) > 6 else 160
    rate = float(sys.argv[7]) if len(sys.argv) > 7 else 50
    c = socket.create_connection((px, pp))
    c.sendall(b"\x05\x01\x00")
    assert c.recv(2) == b"\x05\x00"
    c.sendall(b"\x05\x03\x00\x01" + socket.inet_aton("0.0.0.0") + struct.pack(">H", 0))
    r = c.recv(10)
    assert r[1] == 0, r
    rip, rport = socket.inet_ntoa(r[4:8]), struct.unpack(">H", r[8:10])[0]
    if rip == "0.0.0.0":
        rip = px
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    u.setblocking(False)
    hdr = b"\x00\x00\x00\x01" + socket.inet_aton(dst) + struct.pack(">H", dp)
    sent, rtts = {}, []
    t0 = time.monotonic()
    i = 0
    deadline = None
    while True:
        now = time.monotonic()
        if i < count and now >= t0 + i / rate:
            sent[i] = now
            body = struct.pack(">Id", i, now).ljust(size, b"x")
            u.sendto(hdr + body, (rip, rport))
            i += 1
            if i == count:
                deadline = now + 2
        try:
            while True:
                d, _ = u.recvfrom(65535)
                if len(d) < 10 + 12 or d[3] != 1:
                    continue
                n, ts = struct.unpack(">Id", d[10:22])
                if n in sent:
                    rtts.append((time.monotonic() - sent.pop(n)) * 1000)
        except BlockingIOError:
            pass
        if deadline and (time.monotonic() > deadline or not sent):
            break
        time.sleep(0.0005)
    rtts.sort()
    q = lambda f: rtts[min(len(rtts) - 1, int(f * len(rtts)))] if rtts else float("nan")
    secs = count / rate
    print("UDP über SOCKS: %d Pakete à %d B (%.1f Mbit/s): Verlust %.2f %%, p50 %.1f ms, p99 %.1f ms"
          % (count, size, count * size * 8 / secs / 1e6, 100.0 * len(sent) / count, q(.5), q(.99)))


if __name__ == "__main__":
    main()
