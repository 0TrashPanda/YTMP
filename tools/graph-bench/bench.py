"""The song graph's bench: one command that measures its sizes and times, and says pass or fail.

    python tools/graph-bench/bench.py                 sizes, gates and memory against the baseline
    python tools/graph-bench/bench.py --times         then the times (of that same run)
    python tools/graph-bench/bench.py --sizes         only the sizes and the score (seconds)
    python tools/graph-bench/bench.py --full          also the gates and the rebuild on all of it
    python tools/graph-bench/bench.py --data holdout  another data set (main, holdout, or a real copy's name)
    python tools/graph-bench/bench.py --baseline      measure the start, one run at a time (5, for the noise)
    python tools/graph-bench/bench.py --make          make the data sets (with the code as it is)

See README.md next to this file.
"""
import argparse, concurrent.futures, hashlib, json, os, pathlib, shutil, statistics, subprocess, sys, time

ROOT = pathlib.Path(__file__).resolve().parents[2]
HOME = pathlib.Path(os.environ.get("GRAPH_BENCH_HOME") or ROOT / "build" / "graph-bench")
JAVA_HOME = os.environ.get("JAVA_HOME", "")
WINDOWS = os.name == "nt"
SEEDS = {"main": 1, "holdout": 2, "small": 3}

# The tables that aren't the song graph's (Database.kt): everything else counts as it, new tables too.
OTHERS = {
    "rooms", "accounts", "sessions", "invites", "settings", "account_data", "plays", "room_copies", "episode_progress",
    "audit_log", "history_imports", "friends", "friend_requests", "friend_groups", "friend_group_members", "shares",
    "share_recipients", "share_home_hidden", "schema_version", "sqlite_schema", "sqlite_sequence",
}
# A time may be this much above the slowest of the baseline's runs, memory this much.
SLOWER = 1.10
MORE_MEMORY = 1.03
SERVER = ["-Xmx1g"]
DESKTOP = ["-XX:+UseSerialGC", "-Xss512k", "-XX:TieredStopAtLevel=1", "-Xmx256m"]


def java_path():
    return str(pathlib.Path(JAVA_HOME) / "bin" / ("java.exe" if WINDOWS else "java")) if JAVA_HOME else "java"


def gradle(*tasks):
    return subprocess.run([str(ROOT / ("gradlew.bat" if WINDOWS else "gradlew")), *tasks, "--console=plain", "-q"], cwd=ROOT, capture_output=True, text=True, encoding="utf-8", errors="replace")


def build():
    done = gradle(":server:graphBenchClasspath", ":host:testClasses")
    if done.returncode:
        sys.exit("Doesn't compile:\n" + done.stdout + done.stderr)
    cp = (ROOT / "server/build/graph-bench.classpath").read_text().replace("\\", "/")
    cp += os.pathsep + (ROOT / "host/build/classes/kotlin/test").as_posix()
    (HOME / "classpath.txt").write_text(f'-cp "{cp}"')


# No part takes this long: it hangs then, and that's a failure, not something to wait for (seconds).
TOO_LONG = 120


def part(flags, *args, limit=TOO_LONG, main="GraphBenchKt"):
    """Runs a part of GraphBench.kt; its `name<TAB>value` lines."""
    try:
        run = subprocess.run([java_path(), *flags, "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", f"@{(HOME / 'classpath.txt').as_posix()}", f"dev.trashpanda.ytmp.{main if '.' in main else 'server.' + main}", *map(str, args)], capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=limit)
    except subprocess.TimeoutExpired:
        raise RuntimeError(f"{args[0]} took more than {limit} s")
    if run.returncode:
        raise RuntimeError(f"{args[0]} failed:\n{run.stdout[-1500:]}\n{run.stderr[-3000:]}")
    # Warnings are shown, with what comes after. (SQLite's library logs one when several start at the same time.)
    for line in run.stdout.splitlines():
        if " WARN " in line or " ERROR " in line:
            print(f"  {args[0]}: {line}", flush=True)
    return dict(line.split("\t", 1) for line in run.stdout.splitlines() if "\t" in line and not line.startswith("\t"))


def sizes(db):
    """Bytes of the graph's tables and indexes, and of the other tables."""
    rows = subprocess.run(["sqlite3", "-readonly", "-separator", "\t", str(db), "SELECT d.name, COALESCE(s.tbl_name, d.name), SUM(d.pgsize) FROM dbstat d LEFT JOIN sqlite_schema s ON s.name = d.name GROUP BY 1, 2"], capture_output=True, text=True, check=True).stdout
    graph, others = {}, 0
    for line in rows.splitlines():
        name, table, size = line.split("\t")
        if table in OTHERS:
            others += int(size)
        else:
            graph[name] = int(size)
    return graph, others


def fresh(work, data, name):
    """A copy of [data] for one part: nothing else uses it."""
    to = work / f"{name}.db"
    shutil.copyfile(data, to)
    return to


def file_hash(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()[:32]


def tests():
    """The graph's tests, without the two memory tests: those are [memory_test], side by side with these."""
    done = gradle(
        ":core:test", "--tests", "*GraphRankTest*", ":host:test", "--tests", "*GraphCopyStoreTest*", ":server:test", "--tests", "*SongGraphTest*", "--tests", "*StreamedJsonTest*", "--tests", "*PackedSongsTest*",
    )
    return "pass" if done.returncode == 0 else "FAIL " + (done.stdout + done.stderr)[-1500:]


def memory_test(flags, main, work):
    """What GraphCopyMemoryTest and GraphCopyServerMemoryTest start: the same main, with the same flags."""
    folder = work / main
    folder.mkdir()
    part([*flags, "-XX:+ExitOnOutOfMemoryError"], folder, main=main)
    return "pass"


def measure(data, only_sizes=False, full=False, run_tests=True, gates=True, sizes_too=True):
    began = time.time()
    out = {"gates": {}, "bytes": {}, "times": {}, "notes": {}}
    work = HOME / "work"
    shutil.rmtree(work, ignore_errors=True)
    work.mkdir(parents=True)
    ready = fresh(work, HOME / "data" / f"{data}.db", "ready")
    rebuilt_from = ready if full or data != "main" else fresh(work, HOME / "data" / "small.db", "small")

    with concurrent.futures.ThreadPoolExecutor(8) as pool:
        first = [pool.submit(part, SERVER, "prepare", p) for p in {ready, rebuilt_from}]
        out["notes"]["migrate ms"] = first[0].result()["migrate ms"]
        for f in first:
            f.result()
        graph, others = sizes(ready)
        out["tables"] = graph
        out["bytes"]["database"] = sum(graph.values())
        out["bytes"]["other tables"] = others

        def run(flags, name, data_from, *args):
            return pool.submit(lambda: part(flags, name, fresh(work, data_from, name), *args))

        jobs = {}
        if sizes_too or gates:
            jobs["copy"] = run(["-Xmx2g"], "gate-copy", ready, work / "graph-copy.json", work / "copy.txt")
        else:
            for end in ("", ".answer"):
                shutil.copyfile(HOME / f"kept-copy{end}", work / f"graph-copy.json{end}")
        if not only_sizes and gates:
            jobs["graph"] = run(["-Xmx2g"], "gate-graph", ready, work / "graph.txt")
            jobs["rebuild"] = run(["-Xmx2g"], "gate-rebuild", rebuilt_from, work / "rebuild.txt")
            jobs["learn"] = run(["-Xmx2g"], "gate-learn", rebuilt_from)
            if run_tests:
                jobs["tests"] = pool.submit(tests)
                jobs["memory test, server"] = pool.submit(memory_test, SERVER, "server.GraphCopyServerMemoryTestKt", work)
                jobs["memory test, desktop"] = pool.submit(memory_test, DESKTOP, "host.GraphCopyMemoryTestKt", work)
        for name, job in jobs.items():
            try:
                got = job.result()
            except RuntimeError as e:
                out["gates"][name] = f"FAIL {e}"
                continue
            if isinstance(got, str):
                out["gates"][name] = got
                continue
            print(f"  {name} done", flush=True)
            for key, value in got.items():
                if key.endswith(" bytes"):
                    out["bytes"][key.removesuffix(" bytes")] = int(value)
                else:
                    out["gates"][key] = value
        for name in ("graph", "rebuild", "copy"):
            if (work / f"{name}.txt").exists():
                out["gates"][f"{name}: answers"] = file_hash(work / f"{name}.txt")
        print(f"  gates done, {time.time() - began:.0f} s", flush=True)
        if sizes_too or gates:
            for end in ("", ".answer"):
                shutil.copyfile(work / f"graph-copy.json{end}", HOME / f"kept-copy{end}")
        # Memory: after the copy is there to load.
        if not only_sizes:
            # The middle of three: one reading depends on when it happens to look.
            memory = [pool.submit(part, DESKTOP, "memory-load", work / "graph-copy.json") for _ in range(3)]
            memory += [pool.submit(lambda n: part(["-XX:+UseSerialGC", "-Xmx1g"], "memory-make", fresh(work, ready, f"memory-{n}")), n) for n in range(3)]
            got = [job.result() for job in memory]
            for key in ("memory load", "memory make"):
                out["bytes"][key] = int(statistics.median(int(g[f"{key} bytes"]) for g in got if f"{key} bytes" in g))
    out["rebuilt from"] = rebuilt_from.name
    if not only_sizes:
        print(f"  memory done, {time.time() - began:.0f} s", flush=True)
    return out


def measure_times(out, full=False):
    """The times of what [measure] left in the work folder, on their own: nothing else runs now."""
    work = HOME / "work"
    ready = work / "ready.db"
    got = part(SERVER, "time", fresh(work, ready, "time"))
    got |= part(SERVER, "time-rebuild", fresh(work, work / out["rebuilt from"], "time-rebuild"), *(["once"] if full else []))
    got |= part(["-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xmx1g"], "time-copy", work / "graph-copy.json.answer", work / "time-copy.json")
    for key, value in got.items():
        times = sorted(map(float, value.split()))
        out["times"][key.removeprefix("time ")] = [statistics.median(times), times[min(len(times) - 1, int(len(times) * 0.95))]]
    return out


def score(now, start):
    return 0.5 * now["bytes"]["database"] / start["bytes"]["database"] + 0.5 * now["bytes"]["copy"] / start["bytes"]["copy"]


def compare(now, start):
    """What's worse than at the start, and the lines to show."""
    bad, lines = [], []
    for key, value in now["gates"].items():
        want = start["gates"].get(key)
        if value != want:
            bad.append(f"{key}: {value}, at the start {want}")
    limits = {k: max(r["bytes"].get(k, 0) for r in start["runs"]) for k in now["bytes"] if k in start["runs"][0]["bytes"]}
    for key, value in now["bytes"].items():
        limit = limits.get(key)
        if limit and key.startswith("memory") and value > limit * MORE_MEMORY:
            bad.append(f"{key}: {value / 1e6:.1f} MB, at the start at most {limit / 1e6:.1f}")
        if limit and key in ("download", "other tables") and value > limit:
            bad.append(f"{key}: {value} bytes, at the start {limit}")
        lines.append(f"  {key:<14} {value / 1e6:8.2f} MB   start {start['bytes'].get(key, 0) / 1e6:8.2f}")
    for key, (median, slow) in now["times"].items():
        runs = [r["times"][key] for r in start["runs"] if key in r["times"]]
        if not runs:
            continue
        most = [max(r[i] for r in runs) * SLOWER for i in (0, 1)]
        lines.append(f"  {key:<14} {median:8.1f} ms, slowest 5% {slow:8.1f}   start {start['times'][key][0]:8.1f}, {start['times'][key][1]:8.1f}   at most {most[0]:.1f}, {most[1]:.1f}")
        if median > most[0] or slow > most[1]:
            bad.append(f"{key} is slower: {median:.1f} ms (at most {most[0]:.1f}), slowest 5% {slow:.1f} (at most {most[1]:.1f})")
    return bad, lines


def show_tables(now, start):
    for name in sorted(set(now["tables"]) | set(start["tables"]), key=lambda n: -max(now["tables"].get(n, 0), start["tables"].get(n, 0))):
        print(f"  {name:<38} {now['tables'].get(name, 0) / 1e6:8.2f} MB   start {start['tables'].get(name, 0) / 1e6:8.2f}")


def main():
    ask = argparse.ArgumentParser()
    ask.add_argument("--data", default="main")
    ask.add_argument("--sizes", action="store_true")
    ask.add_argument("--times", action="store_true")
    ask.add_argument("--full", action="store_true")
    ask.add_argument("--baseline", action="store_true")
    ask.add_argument("--make", action="store_true")
    ask.add_argument("--no-tests", action="store_true")
    a = ask.parse_args()
    began = time.time()
    (HOME / "data").mkdir(parents=True, exist_ok=True)
    build()
    if a.make:
        with concurrent.futures.ThreadPoolExecutor(3) as pool:
            list(pool.map(lambda d: part(["-Xmx4g"], "make", HOME / "data" / f"{d}.db", SEEDS[d], d, limit=400), SEEDS))
        return
    base_file = HOME / f"baseline-{a.data}{'-full' if a.full else ''}.json"
    if a.baseline:
        # One run each time it's asked: the first with everything, the later ones for the noise.
        runs = json.loads(base_file.read_text())["runs"] if base_file.exists() else []
        runs.append(measure_times(measure(a.data, full=a.full, run_tests=not runs, gates=len(runs) < 2, sizes_too=not runs), a.full))
        start = dict(runs[0], runs=runs)
        start["times"] = {k: [statistics.median(r["times"][k][i] for r in runs) for i in (0, 1)] for k in runs[0]["times"]}
        for k, v in runs[-1]["gates"].items():
            if start["gates"].get(k) != v:
                sys.exit(f"The same code gives another answer: {k}: {v} and {start['gates'].get(k)}")
        base_file.write_text(json.dumps(start, indent=1))
        print(f"baseline run {len(runs)} kept")
    start = json.loads(base_file.read_text())
    if a.baseline:
        now = start
    elif a.times:
        now = measure_times(json.loads((HOME / "last.json").read_text()), a.full)
    else:
        now = measure(a.data, a.sizes, a.full, not a.no_tests)
    bad, lines = compare(now, start)
    (HOME / "last.json").write_text(json.dumps(now, indent=1))
    show_tables(now, start)
    print("\n".join(lines))
    for b in bad:
        print("FAIL", b)
    print(f"migration {now['notes']['migrate ms']} ms   took {time.time() - began:.0f} s")
    print(f"score {score(now, start):.4f}   {'FAIL' if bad else 'pass'}")
    sys.exit(1 if bad else 0)


if __name__ == "__main__":
    main()
