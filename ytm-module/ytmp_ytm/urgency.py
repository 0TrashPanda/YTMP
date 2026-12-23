"""How urgent a stream lookup is: the scale in docs/implementation/architecture.md#urgency.

A lookup's urgency can rise while it runs (the next song, looked up early, is suddenly the one
playing), so it's an object the lookup and anyone waiting for it share, not a number.
"""

from __future__ import annotations

import contextvars
import threading

# Most urgent first.
NOW = 1          # a song someone is waiting to hear
LOOKING = 2      # what someone is looking at: search, a page, lyrics, likes
SOON = 3         # the next song, looked up early
BACKGROUND = 4   # nobody waits: filling the song cache, radio crawl, imports

NAMES = {"now": NOW, "looking": LOOKING, "soon": SOON, "background": BACKGROUND}


def parse(name: str | None) -> int:
    """'soon' -> SOON; anything else (an older host sends nothing) -> NOW."""
    return NAMES.get((name or "").lower(), NOW)


class Urgency:
    """One lookup's urgency, which a more urgent caller of the same lookup raises."""

    def __init__(self, level: int = NOW):
        self._lock = threading.Lock()
        self.level = level

    def raise_to(self, level: int) -> None:
        with self._lock:
            self.level = min(self.level, level)


# The urgency of the lookup this thread works for (deno.py's queue reads it).
current: contextvars.ContextVar[Urgency | None] = contextvars.ContextVar("urgency", default=None)


def level() -> int:
    u = current.get()
    return u.level if u else NOW
