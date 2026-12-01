#!/usr/bin/env python3
"""Fasst callsim-Ergebnisse zusammen: callsum.py reflector.json caller.json"""
import json, sys
sys.path.insert(0, __import__("os").path.dirname(__file__))
from callsim import stats
r = json.load(open(sys.argv[1])); c = json.load(open(sys.argv[2]))
up = stats(r["up_delays"], c["sent"])
down = stats(c["down_delays"], len({s for s, _ in r["up_delays"]}))
f = lambda d: ("Verlust %5.2f%%  zu spät %5.2f%%  Verz. p50 %5s p95 %5s p99 %5s ms  Jitter %4s ms  umsortiert %d"
               % (d.get("loss", 100), d.get("late", 0), d.get("p50", "-"), d.get("p95", "-"), d.get("p99", "-"),
                  d.get("jitter", "-"), d.get("reorder", 0)))
print("  hoch:   " + f(up)); print("  runter: " + f(down))
