#!/usr/bin/env python3
"""
Load/availability + memory-retention check.

Usage:  python3 tests/stress.py [PID] [TOTAL] [CONCURRENCY] [PORT]
  PID          : server pid to sample RSS from (from srv.pid); 0 to skip RSS
  TOTAL        : number of requests (default 2000)
  CONCURRENCY  : parallel clients (default 50)
  PORT         : target port (default 8080)

Reports availability % (target >= 99.5% per the subject) and JVM RSS growth
as a crude leak signal. siege users can instead run:  siege -c50 -b -t30s http://127.0.0.1:8080/
"""
import concurrent.futures
import http.client
import os
import sys
import time

PID = int(sys.argv[1]) if len(sys.argv) > 1 else 0
TOTAL = int(sys.argv[2]) if len(sys.argv) > 2 else 2000
CONC = int(sys.argv[3]) if len(sys.argv) > 3 else 50
PORT = int(sys.argv[4]) if len(sys.argv) > 4 else 8080
HOST = "127.0.0.1"


def rss_kb(pid):
    try:
        with open(f"/proc/{pid}/status") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    return int(line.split()[1])
    except OSError:
        pass
    return 0


def hit(i):
    try:
        c = http.client.HTTPConnection(HOST, PORT, timeout=5)
        c.request("GET", "/")
        r = c.getresponse()
        r.read()
        c.close()
        return r.status
    except Exception:
        return 0


before = rss_kb(PID) if PID else 0
start = time.time()
ok = 0
with concurrent.futures.ThreadPoolExecutor(max_workers=CONC) as ex:
    for status in ex.map(hit, range(TOTAL)):
        if status == 200:
            ok += 1
elapsed = time.time() - start
after = rss_kb(PID) if PID else 0

avail = 100.0 * ok / TOTAL if TOTAL else 0
print(f"requests={TOTAL} ok={ok} availability={avail:.2f}% "
      f"throughput={TOTAL/elapsed:.0f} req/s over {elapsed:.2f}s")
if PID:
    print(f"JVM RSS before={before} KB after={after} KB delta={after-before} KB")
print("RESULT: " + ("PASS (>=99.5%)" if avail >= 99.5 else "BELOW TARGET"))
sys.exit(0 if avail >= 99.5 else 1)
