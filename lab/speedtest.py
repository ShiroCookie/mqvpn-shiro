#!/usr/bin/env python3
"""Speed test against the server's built-in one (src/hybrid/tcp_egress.h), through a
running tunnel with TCP boost, on any machine: speedtest.py [seconds] [streams]"""
import socket
import sys
import threading
import time

IP, DOWN, UP = "240.0.0.1", 48101, 48102
WARMUP = 2.0


def run(port, secs, streams):
    got = [0] * streams
    end = time.monotonic() + WARMUP + secs

    def one(i):
        try:
            s = socket.create_connection((IP, port), 5)
        except OSError as e:
            print("stream", i, e)
            return
        s.settimeout(3)

        def push():
            try:
                while time.monotonic() < end:
                    s.sendall(bytes(65536))
            except OSError:
                pass

        if port == UP:
            threading.Thread(target=push, daemon=True).start()
        buf, rest = bytearray(1 << 18), b""
        try:
            while time.monotonic() < end:
                n = s.recv_into(buf)
                if not n:
                    break
                if port == DOWN:
                    got[i] += n
                else:  # the server's count, 8 bytes each
                    rest += buf[:n]
                    whole = len(rest) // 8 * 8
                    if whole:
                        got[i] = int.from_bytes(rest[whole - 8 : whole], "big")
                        rest = rest[whole:]
        except OSError as e:
            print("stream", i, e)
        s.close()

    ts = [threading.Thread(target=one, args=(i,)) for i in range(streams)]
    [t.start() for t in ts]
    time.sleep(WARMUP)
    b0, t0 = sum(got), time.monotonic()
    time.sleep(end - time.monotonic() - 0.1)
    b1, t1 = sum(got), time.monotonic()
    [t.join() for t in ts]
    return (b1 - b0) * 8 / (t1 - t0) / 1e6


secs = float(sys.argv[1]) if len(sys.argv) > 1 else 8
n = int(sys.argv[2]) if len(sys.argv) > 2 else 8
print(f"down {run(DOWN, secs, n):.1f} Mbit/s")
print(f"up   {run(UP, secs, n):.1f} Mbit/s")
