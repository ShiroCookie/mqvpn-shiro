#!/usr/bin/env python3
"""Videocall-Simulation (UDP, beide Richtungen) für das Labor.

  callsim.py reflect PORT SECS OUT.json      # in li: spiegelt jedes Paket zurück
  callsim.py call HOST PORT KBPS SECS        # in lc: sendet, misst, gibt JSON aus

Der Anrufer schickt KBPS kbit/s in 1000-Byte-Paketen (CALL_PKT=…) (Zeitstempel + Nummer), der
Reflektor stempelt den Empfang und schickt das Paket sofort zurück (gleiche Rate
nach unten). Alle Namespaces teilen sich die Uhr der Maschine, also sind
Einweg-Verzögerungen direkt messbar.

Ausgabe je Richtung: Verlust %, Verzögerung p50/p95/p99 (ms), Jitter (mittlere
Differenz aufeinanderfolgender Verzögerungen, ms), umsortierte Pakete und
„zu spät“ % = Verzögerung > Minimum + 150 ms (ein typischer Jitter-Puffer eines
Videocalls verwirft solche Pakete; sie sind für das Bild verloren).
"""
import json
import os
import socket
import struct
import sys
import time

HDR = struct.Struct("!Idd")  # seq, t_send, t_reflect
PKT = int(os.environ.get("CALL_PKT", "1000"))  # CALL_PKT=160: Sprachanruf
LATE_MS = 150


def stats(delays, sent):
    """delays: list of (seq, delay_ms) in arrival order; duplicates (redundant
    mode) count once, the first copy wins - like a receiver would use it."""
    seen = set()
    first = []
    for sq, x in delays:
        if sq not in seen:
            seen.add(sq)
            first.append((sq, x))
    delays = first
    got = len(delays)
    if not got:
        return {"loss": 100.0}
    d = sorted(x for _, x in delays)
    q = lambda p: round(d[min(len(d) - 1, int(p * len(d)))], 1)
    base = d[0]
    seqs = [s for s, _ in delays]
    reorder = sum(1 for a, b in zip(seqs, seqs[1:]) if b < a)
    jit = [abs(b[1] - a[1]) for a, b in zip(delays, delays[1:])]
    late = sum(1 for _, x in delays if x > base + LATE_MS)
    return {
        "loss": round(100.0 * (sent - got) / sent, 2) if sent else 0.0,
        "p50": q(0.50), "p95": q(0.95), "p99": q(0.99),
        "jitter": round(sum(jit) / len(jit), 1) if jit else 0.0,
        "reorder": reorder,
        "late": round(100.0 * late / sent, 2) if sent else 0.0,
    }


def reflect(port, secs, out):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("0.0.0.0", port))
    s.settimeout(0.5)
    up = []
    maxseq = -1
    end = time.time() + secs
    while time.time() < end:
        try:
            data, addr = s.recvfrom(4096)
        except socket.timeout:
            continue
        now = time.time()
        seq, t_send, _ = HDR.unpack_from(data)
        up.append((seq, (now - t_send) * 1000))
        maxseq = max(maxseq, seq)
        s.sendto(HDR.pack(seq, t_send, now) + data[HDR.size:], addr)
    json.dump({"up_delays": up, "maxseq": maxseq}, open(out, "w"))


def call(host, port, kbps, secs):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setblocking(False)
    pps = kbps * 1000 / 8 / PKT
    interval = 1.0 / pps
    pad = b"\0" * (PKT - HDR.size)
    down = []
    seq = 0
    t0 = time.time()
    nxt = t0
    end = t0 + secs
    while True:
        now = time.time()
        if now >= end + 1.0:
            break
        if now < end and now >= nxt:
            s.sendto(HDR.pack(seq, now, 0.0) + pad, (host, port))
            seq += 1
            nxt += interval
        try:
            while True:
                data = s.recv(4096)
                r = time.time()
                sq, _, t_ref = HDR.unpack_from(data)
                down.append((sq, (r - t_ref) * 1000))
        except BlockingIOError:
            pass
        time.sleep(min(0.0005, max(0.0, nxt - time.time())))
    return seq, down


if __name__ == "__main__":
    if sys.argv[1] == "reflect":
        reflect(int(sys.argv[2]), float(sys.argv[3]), sys.argv[4])
    else:
        host, port, kbps, secs = sys.argv[2], int(sys.argv[3]), float(sys.argv[4]), float(sys.argv[5])
        sent, down = call(host, port, kbps, secs)
        out = sys.argv[6] if len(sys.argv) > 6 else None
        res = {"sent": sent, "down_delays": down}
        if out:
            json.dump(res, open(out, "w"))
        else:
            print(json.dumps(res))
