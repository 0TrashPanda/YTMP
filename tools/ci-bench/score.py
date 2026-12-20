"""The predicted release time on GitHub (README.md): python tools/ci-bench/score.py

step = its time on GitHub at the start x (local now / local at the start)
score = the slowest of windows, linux and android + publish. Docker is apart.
Steps that run at the same time count as the slowest lane, x `slower_together` (measured with
`bench.py overlap`: the lanes share 4 CPUs).
"""

import json
from pathlib import Path

HERE = Path(__file__).parent
base = json.loads((HERE / "baseline.json").read_text(encoding="utf8"))
plan = json.loads((HERE / "plan.json").read_text(encoding="utf8"))


def step(job: str, name: str) -> float:
    start = base["github"][job][name][0]
    key = f"{job}.{name}"
    if key not in plan["local"]:
        return start
    return start * plan["local"][key] / base["local"][key]


def total(job: str, steps: list) -> tuple[float, list[str]]:
    time, text = 0.0, []
    for s in steps:
        if isinstance(s, str):
            t = step(job, s)
            text.append(f"{s} {t:.0f}")
        else:
            lanes = [total(job, lane) for lane in s]
            t = max(x for x, _ in lanes) * plan["slower_together"]
            text.append("{" + " | ".join(" ".join(x) for _, x in lanes) + f"}} {t:.0f}")
        time += t
    return time, text


jobs = {job: total(job, steps) for job, steps in plan["jobs"].items()}
for job, (time, text) in jobs.items():
    print(f"{job:8} {time:5.0f} s   {' + '.join(text)}")
slowest = max(("windows", "linux", "android"), key=lambda j: jobs[j][0])
print(f"\nSCORE    {jobs[slowest][0] + jobs['publish'][0]:5.0f} s  (slowest: {slowest})    docker {jobs['docker'][0]:.0f} s")
