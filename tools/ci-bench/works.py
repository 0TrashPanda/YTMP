"""Does what's inside an installer work? Starts the module and the host as the app does
(desktop/src-tauri/src/module.rs), asks for their health and times the host's start.

    python tools/ci-bench/works.py RESOURCES_FOLDER [ROUNDS]
"""

import os
import socket
import statistics
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

resources = Path(sys.argv[1]).resolve()
rounds = int(sys.argv[2]) if len(sys.argv) > 2 else 5
windows = os.name == "nt"
java = resources / "java" / "bin" / ("java.exe" if windows else "java")
python = resources / "python" / ("python.exe" if windows else "bin/python3.13")
deno = resources / "deno" / ("deno.exe" if windows else "deno")


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def start(command: list, env: dict, url: str) -> float:
    begin = time.perf_counter()
    program = subprocess.Popen(command, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    try:
        while time.perf_counter() - begin < 60:
            try:
                with urllib.request.urlopen(url, timeout=2) as answer:
                    if answer.status == 200:
                        return time.perf_counter() - begin
            except OSError:
                pass
            if program.poll() is not None:
                sys.exit(f"FAIL: {command[0]} stopped:\n{program.stdout.read().decode(errors='replace')[-2000:]}")
            time.sleep(0.02)
        sys.exit(f"FAIL: no answer from {url}")
    finally:
        program.kill()
        program.wait()


def main() -> None:
    print("deno:", subprocess.run([deno, "eval", "console.log('works', Deno.version.deno)"], check=True, capture_output=True, text=True).stdout.strip())
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as data:
        env = dict(os.environ) | {"PYTHONNOUSERSITE": "1", "PYTHONPYCACHEPREFIX": str(Path(data) / "pycache"), "YTMP_MODULE_KEY": "test",
                                  "YTMP_YTM_HOST": "127.0.0.1", "YTMP_YTM_UPDATE_DIR": str(Path(data) / "updates"), "YTMP_YTM_JS_RUNTIME": "deno"}
        for name in ("PYTHONHOME", "PYTHONPATH", "JAVA_TOOL_OPTIONS"):
            env.pop(name, None)
        env["PATH"] = str(deno.parent) + os.pathsep + env["PATH"]
        port = free_port()
        print(f"module: healthy in {start([python, '-m', 'ytmp_ytm.http'], env | {'YTMP_YTM_PORT': str(port)}, f'http://127.0.0.1:{port}/health'):.2f} s")
        times = []
        for _ in range(rounds):
            port = free_port()
            times.append(start([java, "-XX:+UseSerialGC", "-Xss512k", "-XX:TieredStopAtLevel=1", "-Xmx256m", "-XX:+ExitOnOutOfMemoryError", "-Xshare:auto",
                                "-cp", str(resources / "host" / "lib" / "*"), "dev.trashpanda.ytmp.desktop.DesktopHostKt"],
                               env | {"YTMP_HOST_PORT": str(port), "YTMP_HOST_KEY": "test", "YTMP_HOST_DIR": str(Path(data) / "host"),
                                      "YTMP_HOST_WINDOW_BASE": "http://ytmp.localhost", "YTMP_MODULE_URL": "http://127.0.0.1:1", "YTMP_DEVICE": "test",
                                      "YTMP_HOST_WEB": str(resources / "web")}, f"http://127.0.0.1:{port}/api/health"))
        print(f"host: healthy in {statistics.median(times):.2f} s ({' '.join(f'{t:.2f}' for t in times)})")
    archive = subprocess.run([java, "-Xshare:on", "-Xmx256m", "-XX:+UseSerialGC", "-version"], capture_output=True, text=True)
    print("java's class archive:", "used" if archive.returncode == 0 else "NOT USED: " + archive.stdout + archive.stderr)


if __name__ == "__main__":
    main()
