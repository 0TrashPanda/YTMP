"""jsc.py: yt-dlp's challenge scripts in the phone's JavaScript engine.

The phone's engine (the WebView's JavaScriptSandbox) is bare V8: no `structuredClone`, `URL`
or other web and Deno built-ins, and it runs the script as strict code. Node's `vm` with
"use strict" in front comes close, so these tests run there (skipped without Node).
"""

import json
import shutil
import subprocess
from types import SimpleNamespace

import pytest
from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP
from yt_dlp.extractor.youtube.jsc.provider import JsChallengeProviderError

from ytmp_ytm import jsc

NODE = shutil.which("node")

# Runs the script from stdin in a new, empty V8 context as strict code; prints its value.
_RUN = (
    'const vm = require("node:vm"); let s = "";'
    'process.stdin.on("data", (d) => (s += d)).on("end", () => {'
    '  try { console.log(String(vm.runInNewContext(s, {}))); } catch (e) { console.log("ERROR " + e); }'
    "});"
)


class _BareStrictV8:
    """Like the phone's engine: run(code) -> the value of the last line."""

    def run(self, code: str) -> str:
        done = subprocess.run([NODE, "-e", _RUN], input='"use strict";' + code, capture_output=True, text=True, encoding="utf-8", timeout=60)
        return done.stdout.strip()


def _stdin(lib: str, core: str) -> str:
    """What yt-dlp hands the engine: its own wrapper around the solver's lib and core scripts."""
    scripts = SimpleNamespace(_lib_script=SimpleNamespace(code=lib), _core_script=SimpleNamespace(code=core))
    return EJSBaseJCP._construct_stdin(scripts, "", False, [])


@pytest.mark.skipif(NODE is None, reason="needs Node")
def test_the_solver_can_use_structured_clone(monkeypatch):
    # yt-dlp-ejs 0.9.0 (yt-dlp 2026.12.06) clones parts of the player with structuredClone.
    # yt-dlp's own fallback is a function declared inside an `if`: in strict code that stays in
    # the block, and every challenge failed on the phone with "structuredClone is not defined".
    monkeypatch.setattr(jsc, "_engine", _BareStrictV8())
    # Called as jsc(…) by older yt-dlp, jsc.default(…) by newer.
    core = "var jsc = (data) => structuredClone({type: data.type, list: [1, {a: 'b'}]}); jsc.default = jsc;"
    out = EmbeddedJCPForTest()._run_js_runtime(_stdin("var lib = {};", core))
    assert not out.startswith("ERROR"), out
    assert json.loads(out) =={"type": "player", "list": [1, {"a": "b"}]}


def test_an_engine_error_is_told_in_one_short_line(monkeypatch):
    class Failing:
        def run(self, code):
            raise RuntimeError("Uncaught ReferenceError: x is not defined\n" + "minified;" * 10_000)

    monkeypatch.setattr(jsc, "_engine", Failing())
    with pytest.raises(JsChallengeProviderError) as e:
        EmbeddedJCPForTest()._run_js_runtime("x")
    assert str(e.value) == "JavaScript engine failed: Uncaught ReferenceError: x is not defined"


class EmbeddedJCPForTest(jsc.EmbeddedJCP):
    """The provider without yt-dlp's setup (only _run_js_runtime is used)."""

    def __init__(self):
        pass
