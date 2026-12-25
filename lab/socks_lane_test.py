#!/usr/bin/env python3
"""Grenzfälle des Proxys im C-Kern (socks_lane_probe), durch das Labor:

  socks_lane_test.py sink [port]      Ziel in netns li: sendet bzw. zählt Bytes
  socks_lane_test.py run <ziel-ip> [upload|slow]   in netns lc, Proxy auf 127.0.0.1:1080

upload: große Uploads müssen fertig werden (Puffer voll am Ende einer Runde → Hänger).
slow:   der Client schließt nur seine Senderichtung und liest langsam; auch die letzten
        Bytes müssen ankommen, nachdem der Server fertig ist.
"""
import hashlib
import socket
import struct
import sys
import threading
import time


def exact(s, n):
    b = b""
    while len(b) < n:
        d = s.recv(n - len(b))
        if not d:
            raise EOFError
        b += d
    return b


def serve(c):
    with c:
        up, down = struct.unpack(">QQ", exact(c, 16))
        h = hashlib.sha256()
        while up:
            d = c.recv(min(up, 1 << 20))
            if not d:
                return
            h.update(d)
            up -= len(d)
        while c.recv(4096):  # the client's half-close
            pass
        c.sendall(b"D" * down + h.digest())


def sink(port):
    s = socket.create_server(("0.0.0.0", port), backlog=64)
    while True:
        threading.Thread(target=serve, args=(s.accept()[0],), daemon=True).start()


def dial(dst, port, rcvbuf=0):
    c = socket.socket()
    if rcvbuf:
        c.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, rcvbuf)
    c.settimeout(20)
    c.connect(("127.0.0.1", 1080))
    c.sendall(b"\x05\x01\x00")
    exact(c, 2)
    c.sendall(b"\x05\x01\x00\x01" + socket.inet_aton(dst) + struct.pack(">H", port))
    if exact(c, 10)[1]:
        raise OSError("refused")
    return c


def one(dst, port, up, down, slow):
    try:
        with dial(dst, port, 32768 if slow else 0) as c:
            data = bytes(range(256)) * (up // 256)
            c.sendall(struct.pack(">QQ", len(data), down) + data)
            c.shutdown(socket.SHUT_WR)
            if slow:
                time.sleep(1)
            got = 0
            tail = b""
            while True:
                d = c.recv(65536)
                if not d:
                    break
                got += len(d)
                tail = (tail + d)[-32:]
                if slow:
                    time.sleep(0.001)
            ok = got == down + 32 and tail == hashlib.sha256(data).digest()
            return ok, f"{got} von {down + 32} Bytes"
    except OSError as e:
        return False, f"{type(e).__name__} {e}"


def main():
    if sys.argv[1] == "sink":
        return sink(int(sys.argv[2]) if len(sys.argv) > 2 else 9100)
    only = sys.argv[3:]
    for name, n, args in (("upload", 24, (24 << 20, 0, False)), ("slow", 12, (256, 16 << 20, True))):
        if only and name not in only:
            continue
        res = []
        ts = [threading.Thread(target=lambda: res.append(one(sys.argv[2], 9100, *args))) for _ in range(n)]
        for i in range(0, n, 4):
            for t in ts[i:i + 4]:
                t.start()
            for t in ts[i:i + 4]:
                t.join()
        bad = [m for ok, m in res if not ok]
        print(f"{name}: {n - len(bad)}/{n} ok", *(["|", bad[0]] if bad else []), flush=True)


main()
