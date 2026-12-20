"""Checks that what users download stays as good (README.md).

    python tools/ci-bench/gates.py list FOLDER OUT.txt       # every file in it, with its size
    python tools/ci-bench/gates.py same START.txt NOW.txt    # the same files?
    python tools/ci-bench/gates.py size START_BYTES FILE     # at most 5% bigger?
"""

import sys
from pathlib import Path


def names(path: str) -> dict[str, int]:
    rows = (line.rsplit("\t", 1) for line in Path(path).read_text(encoding="utf8").splitlines())
    return {name: int(size) for name, size in rows}


def main() -> int:
    what, a, b = sys.argv[1:4]
    if what == "list":
        root = Path(a)
        files = sorted((f.relative_to(root).as_posix(), f.stat().st_size) for f in root.rglob("*") if f.is_file())
        Path(b).write_text("".join(f"{n}\t{s}\n" for n, s in files), encoding="utf8")
        print(len(files), "files")
        return 0
    if what == "same":
        start, now = names(a), names(b)
        gone, new = sorted(start.keys() - now.keys()), sorted(now.keys() - start.keys())
        for mark, some in (("missing", gone), ("new", new)):
            for n in some[:20]:
                print(f"{mark}: {n}")
        print(f"{len(gone)} missing, {len(new)} new, {len(now)} files: {'FAIL' if gone or new else 'ok'}")
        return bool(gone or new)
    if what == "size":
        start, now = int(a), Path(b).stat().st_size
        more = now / start - 1
        print(f"{now / 1e6:.1f} MB, {more:+.1%}: {'FAIL' if more > 0.05 else 'ok'}")
        return more > 0.05
    sys.exit(__doc__)


if __name__ == "__main__":
    sys.exit(main())
