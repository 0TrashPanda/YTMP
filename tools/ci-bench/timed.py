"""Runs a Python script and writes down how long each program it starts takes.

    python timed.py out.json script.py [args]
"""

import json
import runpy
import subprocess
import sys
import time
from pathlib import Path

out, script = sys.argv[1:3]
times: dict[str, float] = {}


class Timed(subprocess.Popen):
    def __init__(self, args, *a, **kw):
        self._name = Path(args[0] if isinstance(args, (list, tuple)) else args).stem
        self._start = time.perf_counter()
        super().__init__(args, *a, **kw)

    def wait(self, timeout=None):
        code = super().wait(timeout)
        if self._start is not None:
            times[self._name] = times.get(self._name, 0) + time.perf_counter() - self._start
            self._start = None
        return code


subprocess.Popen = Timed
sys.argv = sys.argv[2:]
try:
    runpy.run_path(script, run_name="__main__")
finally:
    Path(out).write_text(json.dumps(times))
