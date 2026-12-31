"""Measure loopback connection setup in the opt-in TestStartBenchmark test."""
import argparse
import os
import re
import statistics
import subprocess
import time
from pathlib import Path
import psutil

def run(binary, mode):
    child = subprocess.Popen(
        [str(binary), "-test.run", "^TestStartBenchmark$", "-test.v"],
        env={**os.environ, "VRAY_BENCH":mode},
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
    )
    parent = psutil.Process(child.pid)
    peak, seen = 0, set()
    while child.poll() is None:
        try:
            procs = [parent] + parent.children(recursive=True)
            total = 0
            for proc in procs:
                total += proc.memory_info().rss
                if proc.name().lower().removesuffix(".exe") == "xray":
                    seen.add(proc.pid)
            peak = max(peak,total)
        except psutil.Error:
            pass
        time.sleep(0.005)
    text = child.stdout.read().decode()
    if child.returncode:
        raise RuntimeError(text)
    return int(re.search(r"elapsed_ms (\d+)", text)[1]),round(peak/1048576,1),len(seen)

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("binary",type=Path)
    parser.add_argument("--runs",type=int,default=5)
    opts = parser.parse_args()
    if not os.getenv("VRAY_TEST_ENGINE") or opts.runs < 1:
        parser.error("Set VRAY_TEST_ENGINE and use at least one run.")
    for mode in ("manual","auto","mixed"):
        results=[run(opts.binary.resolve(),mode) for _ in range(opts.runs)]
        print(mode,"ms, peak RSS in MiB, Xray starts",results,
              "medians",list(map(statistics.median,zip(*results))))
