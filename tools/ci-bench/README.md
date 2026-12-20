# Measuring the release build on your own PC

GitHub's runners vary too much to judge one change by one run (compiling our Rust app took
113 to 208 s for the same code). This measures the slow parts here and predicts a release's time.

    python tools/ci-bench/bench.py rust --prepare     # once: fills the caches
    python tools/ci-bench/bench.py rust --rounds 3    # our own crate again, dependencies ready
    python tools/ci-bench/bench.py host               # bundle_host.py: Gradle, jdeps and jlink apart
    python tools/ci-bench/bench.py overlap            # both at the same time
    python tools/ci-bench/score.py                    # the predicted release

- `baseline.json`: the time per step on GitHub (the middle of five releases) and here, both with
  the code as it was at the start.
- `plan.json`: how the workflows do the steps now, and the newest local times.
- Everything runs on 4 logical CPUs, like GitHub's free runners. Run one timing at a time.
- It uses its own Gradle home and Cargo target folders, in `.claude/hillclimb/ci-build/work`
  (`CI_BENCH_WORK` for another place).
- It needs `desktop/src-tauri/resources` (`bundle_module.py`) and `frontend/build`.
