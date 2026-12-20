"""Measures the parts of the release build on this PC (see README.md).

    python tools/ci-bench/bench.py rust|host|nsis|files|overlap [--rounds N] [--prepare]

Every part runs on 4 logical CPUs, what a free GitHub runner has. Each round's time is added to
WORK/times.tsv. --prepare does the part once without writing down its time (fills the caches).
"""

from __future__ import annotations

import argparse
import ctypes
import hashlib
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TAURI = ROOT / "desktop" / "src-tauri"
WORK = Path(os.environ.get("CI_BENCH_WORK") or ROOT.parents[2] / ".claude" / "hillclimb" / "ci-build" / "work")
MINGW = r"C:\Program Files\Vagrant\embedded\mingw64\bin"
JDK = r"C:\Program Files\Java\jdk-21"
HOST_MODULES = ["protocol", "core", "cast", "host", "desktop/host"]


def four_cpus() -> None:
    """This process and everything it starts: 4 logical CPUs (2 cores with SMT, like a runner)."""
    if os.name == "nt":
        k = ctypes.windll.kernel32
        k.GetCurrentProcess.restype = ctypes.c_void_p
        if not k.SetProcessAffinityMask(ctypes.c_void_p(k.GetCurrentProcess()), ctypes.c_size_t(0xF)):
            sys.exit("could not limit the CPUs")
    else:
        os.sched_setaffinity(0, {0, 1, 2, 3})


def env() -> dict[str, str]:
    e = dict(os.environ)
    e["PATH"] = os.pathsep.join([str(Path.home() / ".cargo" / "bin"), MINGW, e["PATH"]])
    e["RUSTFLAGS"] = "-C link-args=-Wl,--stack,16777216"
    e["CARGO_INCREMENTAL"] = "0"
    e["CARGO_BUILD_JOBS"] = "4"  # Cargo counts the whole PC's CPUs
    e["JAVA_HOME"] = JDK
    # Its own Gradle home: its own daemon, so stopping it leaves other sessions' alone.
    e["GRADLE_USER_HOME"] = str(WORK / "gradle-home")
    return e


def run(cmd: list[str], log: str, **kw) -> float:
    (WORK / "logs").mkdir(parents=True, exist_ok=True)
    start = time.perf_counter()
    with open(WORK / "logs" / log, "w", encoding="utf8") as out:
        code = subprocess.run(cmd, stdout=out, stderr=subprocess.STDOUT, env=kw.pop("env", env()), **kw).returncode
    if code:
        raise RuntimeError(f"{cmd[0]} failed ({code}): {WORK / 'logs' / log}")
    return time.perf_counter() - start


def target_dir() -> Path:
    """One folder per release profile, so switching between them keeps the dependencies."""
    toml = (TAURI / "Cargo.toml").read_text(encoding="utf8")
    profile = "".join(re.findall(r"^\[profile\.release.*?(?=^\[(?!profile)|\Z)", toml, re.S | re.M))
    return WORK / ("target-" + hashlib.sha256(profile.encode()).hexdigest()[:8])


def rust(lane: str = "") -> dict[str, float]:
    """Only our own crate again, its dependencies already compiled, as with GitHub's cache."""
    target = target_dir()
    for f in (TAURI / "src").glob("main.rs"):
        os.utime(f)
    # Without the bundled files, as release.yml compiles it: they're being made at that moment.
    e = env() | {"CARGO_TARGET_DIR": str(target), "TAURI_CONFIG": '{"bundle":{"resources":[]}}'}
    t = run(["cargo", "build", "--locked", "--bins", "--features", "tauri/custom-protocol", "--release"],
            f"rust{lane}.log", cwd=TAURI, env=e, shell=os.name == "nt")
    exe = target / "release" / ("ytmp-desktop.exe" if os.name == "nt" else "ytmp-desktop")
    return {"rust": t, "exe_mb": exe.stat().st_size / 1e6}


def clean_host(e: dict[str, str]) -> None:
    subprocess.run([str(ROOT / "gradlew.bat"), "--stop"], cwd=ROOT, env=e, capture_output=True)
    for m in HOST_MODULES:
        shutil.rmtree(ROOT / m / "build", ignore_errors=True)
    for made in ("java", "host", "web"):
        if (TAURI / "resources" / made).exists():
            shutil.rmtree(TAURI / "resources" / made)
    # A release has new code: nothing of it in Gradle's build cache.
    shutil.rmtree(WORK / "gradle-home" / "caches" / "build-cache-1", ignore_errors=True)


def host(lane: str = "") -> dict[str, float]:
    """bundle_host.py from a clean checkout with a cold Gradle daemon, its programs timed apart."""
    e = env()
    clean_host(e)
    marks = WORK / "logs" / f"host{lane}.json"
    t = run([sys.executable, str(Path(__file__).with_name("timed.py")), str(marks),
             str(ROOT / "desktop" / "scripts" / "bundle_host.py")], f"host{lane}.log", cwd=ROOT, env=e)
    return {"host": t} | {"host." + k: v for k, v in json.loads(marks.read_text()).items()}


def nsis() -> dict[str, float]:
    """The installer, made by Tauri with its own NSIS from the app that `rust` compiled."""
    target = target_dir()
    shutil.copy2(target / "release" / "ytmp-desktop.exe", target / "release" / "ytmp.exe")
    (ROOT / "desktop" / "release.conf.json").write_text('{"version":"0.0.1"}')
    e = env() | {"CARGO_TARGET_DIR": str(target)}
    t = run(["pnpm", "tauri", "bundle", "--bundles", "nsis", "--config", "release.conf.json"],
            "nsis.log", cwd=ROOT / "desktop", env=e, shell=True)
    setup = target / "release" / "bundle" / "nsis" / "YTMP_0.0.1_x64-setup.exe"
    return {"nsis": t, "setup_mb": setup.stat().st_size / 1e6}


def files() -> dict[str, float]:
    """The bundled files as release.yml makes them: the module | the web app and Gradle, then
    bundle_host.py. From a clean checkout, like `host`."""
    e = env()
    clean_host(e)
    e["CI"] = "1"
    got: dict[str, float] = {}

    def module() -> None:
        got["files.module"] = run([sys.executable, "tools/ci-bench/cached.py", str(WORK / "downloads"), "desktop/scripts/bundle_module.py"],
                                  "files-module.log", cwd=ROOT, env=e)

    def web() -> None:
        got["files.web"] = run(["pnpm", "build"], "files-web.log", cwd=ROOT / "frontend", env=e, shell=os.name == "nt")

    def gradle() -> None:
        got["files.gradle"] = run([str(ROOT / "gradlew.bat"), ":desktop-host:installDist", "-q"], "files-gradle.log", cwd=ROOT, env=e)

    def web_and_host() -> None:
        together(web, gradle)
        web_and_host_rest()

    def web_and_host_rest() -> None:
        got["files.host"] = run([sys.executable, "desktop/scripts/bundle_host.py"], "files-host.log", cwd=ROOT, env=e)

    start = time.perf_counter()
    if os.environ.get("LANES") == "1":  # one after another, to compare
        module(), web(), gradle(), web_and_host_rest()
    else:
        together(module, web_and_host)
    return {"files": time.perf_counter() - start} | got


def together(*lanes) -> None:
    with ThreadPoolExecutor(len(lanes)) as pool:
        for lane in [pool.submit(f) for f in lanes]:
            lane.result()


def overlap() -> dict[str, float]:
    """Compiling the app while the bundled files are made, on the same 4 CPUs."""
    got: dict[str, float] = {}
    start = time.perf_counter()
    together(lambda: got.update(rust("-overlap")), lambda: got.update(files()))
    return {"overlap": time.perf_counter() - start, "overlap.rust": got["rust"]} | {"overlap." + k: v for k, v in got.items() if k.startswith("files")}


PARTS = {"rust": rust, "host": host, "nsis": nsis, "files": files, "overlap": overlap}


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("part", choices=PARTS)
    p.add_argument("--rounds", type=int, default=1)
    p.add_argument("--prepare", action="store_true")
    p.add_argument("--note", default="")
    a = p.parse_args()
    WORK.mkdir(parents=True, exist_ok=True)
    # One at a time: two runs change each other's files, not only their times.
    lock = open(WORK / "lock", "w")
    try:
        if os.name == "nt":
            import msvcrt
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
    except OSError:
        sys.exit("Another bench run is busy")
    if a.prepare:
        PARTS[a.part]()
        print(a.part, "prepared")
        return
    four_cpus()
    rows: dict[str, list[float]] = {}
    for _ in range(a.rounds):
        for k, v in PARTS[a.part]().items():
            rows.setdefault(k, []).append(v)
            with open(WORK / "times.tsv", "a", encoding="utf8") as f:
                f.write(f"{time.strftime('%Y-%m-%d %H:%M:%S')}\t{k}\t{v:.1f}\t{a.note}\n")
    for k, v in rows.items():
        print(f"{k:16} {statistics.median(v):7.1f}   {' '.join(f'{x:.1f}' for x in v)}")


if __name__ == "__main__":
    main()
