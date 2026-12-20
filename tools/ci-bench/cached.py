"""Runs a Python script with its downloads kept on disk: the network here isn't GitHub's.

    python cached.py FOLDER script.py [args]
"""

import hashlib
import io
import runpy
import sys
import urllib.request
from pathlib import Path

folder = Path(sys.argv[1])
folder.mkdir(parents=True, exist_ok=True)
real = urllib.request.urlopen


def urlopen(url, *a, **kw):
    kept = folder / hashlib.sha256(url.encode()).hexdigest()[:16]
    if not kept.exists():
        with real(url, *a, **kw) as response:
            kept.write_bytes(response.read())
    return io.BytesIO(kept.read_bytes())


urllib.request.urlopen = urlopen
sys.argv = sys.argv[2:]
runpy.run_path(sys.argv[0], run_name="__main__")
