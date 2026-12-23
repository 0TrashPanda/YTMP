"""Stops a module that hangs, so Docker starts it again (the server's Watchdog.kt does the same).

Two things must keep answering: the event loop (every request goes through it) and the thread
pool the lookups run in (all its threads stuck on YouTube calls that never return: every search
and song waits forever). When one hasn't answered for STUCK_S, the module writes down what each
thread was doing and exits.

Why 10 minutes: a wrong restart costs a few seconds of lookups (the module starts quickly; a song
that's playing streams on). Staying hung costs every song and search until someone notices. No
lookup takes minutes on purpose: yt-dlp's calls time out well before that.
"""

from __future__ import annotations

import asyncio
import faulthandler
import logging
import os
import sys
import threading
import time

from fastapi.concurrency import run_in_threadpool

log = logging.getLogger("ytmp_ytm.watchdog")

STUCK_S = 600.0
CHECK_S = 60.0


def wanted() -> bool:
    """On in Docker (which starts it again), elsewhere only with YTMP_YTM_WATCHDOG=on."""
    value = os.environ.get("YTMP_YTM_WATCHDOG", "").lower()
    if value in ("on", "true", "1"):
        return True
    if value in ("off", "false", "0"):
        return False
    return os.path.exists("/.dockerenv")


class Watchdog:
    def __init__(self, stuck_s: float = STUCK_S, check_s: float = CHECK_S, stop=None, clock=time.monotonic):
        self.stuck_s = stuck_s
        self.check_s = check_s
        self.clock = clock
        self.stop = stop or (lambda: os._exit(1))
        now = clock()
        self.loop_at = now
        self.pool_at = now
        self._asking_pool = False

    async def beat(self) -> None:
        """Runs on the event loop for good: notes that the loop and the thread pool still answer."""
        while True:
            self.loop_at = self.clock()
            if not self._asking_pool:
                self._asking_pool = True
                asyncio.get_running_loop().create_task(self._ask_pool())
            await asyncio.sleep(self.check_s)

    async def _ask_pool(self) -> None:
        try:
            await run_in_threadpool(lambda: None)
            self.pool_at = self.clock()
        finally:
            self._asking_pool = False

    def check(self) -> bool:
        """True when something is stuck (and the module has been stopped)."""
        now = self.clock()
        for name, at in (("the event loop", self.loop_at), ("the lookup threads", self.pool_at)):
            if now - at > self.stuck_s:
                log.error("Watchdog: %s hasn't answered for %d minutes: restarting. What every thread was doing:", name, (now - at) // 60)
                faulthandler.dump_traceback(file=sys.stderr, all_threads=True)
                self.stop()
                return True
        return False

    def start(self) -> None:
        """The checking thread (its own, so it runs when the loop is stuck). Call beat() on the loop too."""
        def run() -> None:
            while True:
                time.sleep(self.check_s)
                try:
                    if self.check():
                        return
                except Exception as e:  # never let the watchdog itself end the module
                    log.warning("Watchdog: %s", e)

        threading.Thread(target=run, name="watchdog", daemon=True).start()
        log.info("Watchdog on: the module restarts itself when it hangs for %d minutes", self.stuck_s // 60)
