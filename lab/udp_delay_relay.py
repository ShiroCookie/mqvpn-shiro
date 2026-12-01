#!/usr/bin/env python3
"""UDP delay relay for a router netns (netem replacement).

Client packets to SERVER:PORT are REDIRECTed (iptables nat PREROUTING) to a local
listen port. The relay forwards them to the real server from its own socket, one
upstream socket per client address, and sends replies back through the listen
socket (conntrack rewrites the source back to SERVER:PORT). Each direction gets
DELAY ms one-way plus uniform 0..JITTER ms, FIFO (no reordering), optional loss.

usage: udp_delay_relay.py DELAY_MS JITTER_MS LOSS_PCT [UPJ=ms] [UPL=pct]
                          [FLAKY=good_s,bad_s,bad_jitter_ms,bad_loss_pct] LPORT=HOST:PORT [...]

FLAKY imitates hotel Wi-Fi under evening load: phases of good_s seconds as
configured alternate with bad_s seconds where both directions get up to
bad_jitter_ms extra delay (queueing; FIFO, so it shows as RTT spikes) and
bad_loss_pct loss.
"""
import collections
import random
import select
import socket
import sys
import time

delay = float(sys.argv[1]) / 1000
jitter = float(sys.argv[2]) / 1000
loss = float(sys.argv[3]) / 100
# optional asymmetric uplink: UPJ=<ms> UPL=<pct> (client->server direction)
up_jitter, up_loss = jitter, loss
flaky = None
args = []
for a in sys.argv[4:]:
    if a.startswith("FLAKY="):
        g, b, bj, bl = (float(x) for x in a[6:].split(","))
        flaky = (g, b, bj / 1000, bl / 100)
        continue
    if a.startswith("UPJ="):
        up_jitter = float(a[4:]) / 1000
    elif a.startswith("UPL="):
        up_loss = float(a[4:]) / 100
    else:
        args.append(a)
maps = []
for m in args:
    lp, dst = m.split("=")
    h, p = dst.rsplit(":", 1)
    maps.append((int(lp), (h, int(p))))

listen = {}  # fd -> (sock, upstream_addr)
up = {}      # fd -> (sock, listen_sock, client_addr)
by_client = {}
for lp, dst in maps:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 8 << 20)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 8 << 20)
    s.bind(("0.0.0.0", lp))
    s.setblocking(False)
    listen[s.fileno()] = (s, dst)

qd = {"up": collections.deque(), "down": collections.deque()}
last_due = {"up": 0.0, "down": 0.0}


T0 = time.monotonic()


def bad_phase(now):
    if not flaky:
        return False
    g, b, _, _ = flaky
    return (now - T0) % (g + b) >= g


def enqueue(direction, sock, data, addr):
    l, j = (up_loss, up_jitter) if direction == "up" else (loss, jitter)
    if bad_phase(time.monotonic()):
        j, l = j + flaky[2], max(l, flaky[3])
    if l and random.random() < l:
        return
    now = time.monotonic()
    due = max(now + delay + (random.random() * j if j else 0), last_due[direction])
    last_due[direction] = due
    qd[direction].append((due, sock, data, addr))


while True:
    now = time.monotonic()
    for d in ("up", "down"):
        dq = qd[d]
        while dq and dq[0][0] <= now:
            _, s, data, addr = dq.popleft()
            try:
                s.send(data) if addr is None else s.sendto(data, addr)
            except (BlockingIOError, OSError):
                pass
    nxt = min((dq[0][0] for dq in qd.values() if dq), default=now + 0.05)
    timeout = max(0.0, nxt - time.monotonic())
    r, _, _ = select.select(list(listen) + list(up), [], [], timeout)
    for fd in r:
        if fd in listen:
            ls, dst = listen[fd]
            for _ in range(64):
                try:
                    data, caddr = ls.recvfrom(65535)
                except BlockingIOError:
                    break
                key = (fd, caddr)
                u = by_client.get(key)
                if u is None:
                    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                    u.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 8 << 20)
                    u.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 8 << 20)
                    u.setblocking(False)
                    by_client[key] = u
                    up[u.fileno()] = (u, ls, caddr)
                enqueue("up", u, data, dst)
        else:
            u, ls, caddr = up[fd]
            for _ in range(64):
                try:
                    data, _src = u.recvfrom(65535)
                except BlockingIOError:
                    break
                except OSError:
                    break
                enqueue("down", ls, data, caddr)
