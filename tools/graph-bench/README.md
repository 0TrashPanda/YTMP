# The song graph's bench

Measures how much space the [song graph](../../docs/implementation/storage.md#song-graph) takes, and
checks that a change to how it's stored changes nothing else. Each command takes about a minute:

```
python tools/graph-bench/bench.py --make       # once: the made-up data
python tools/graph-bench/bench.py --baseline   # five times, with the code to compare with
python tools/graph-bench/bench.py              # after a change: sizes, gates, memory, pass or fail
python tools/graph-bench/bench.py --times      # and when those pass: the times
```

Needs a JDK 21 (`JAVA_HOME`), Python and the `sqlite3` command (with `dbstat`). Data, baselines and
results are in `build/graph-bench`, or the folder in `GRAPH_BENCH_HOME`.

- **Data** (`GraphData.kt`, fixed seeds, database of the version it's made with): `main` (50,000
  songs, 800,000 links, four accounts), `small` (the same kind at a sixth: a rebuild of `main` takes
  a minute, so every run rebuilds and learns on this one; `--full` does it on all of it) and
  `holdout` (10,000 songs, mostly imported, one account). A copy of a real database goes in `data/`
  under its own name. It's private: it stays out of git.
- **Score** (lower is better): half the bytes of the graph's tables and indexes after `VACUUM`,
  half those of a phone's copy, each against the start.
- **Gates**: the same songs, radios kept, links and groups, read through the code (also after a
  rebuild and after learning new plays and radios); the same radios in the same order for 200 start
  songs (`similar`, `hints`, the copy's); no action more than 10% slower than the slowest run of the
  start; no more memory; no bigger download; the graph's tests.

Timings run on their own, the rest side by side. `--times` uses what the run before it left: to run
another `--data` too, do that one first.

With `YTMP_TEST_POSTGRES` set, the parts of `GraphBench.kt` use that PostgreSQL database instead of
a file: only a throwaway one, they write to it.
