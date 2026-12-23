"""Keeps YouTube's player script, already prepared for the challenge solver, in memory.

Every song that needs its JavaScript challenges solved (the TV player's links) sent the whole
~3 MB player script to the JavaScript engine, which then parsed and rewrote it before solving
anything: most of the time that step takes (about 0.3-0.6 s a song on a server, 1-2 s on a
phone; docs/implementation/sources/ytm-module.md). yt-dlp can keep the prepared script and
hand that over instead, but leaves it off because it would pile up on disk (a new player every
few days). Here it's kept in memory: the newest few players, nothing written anywhere.
"""

from __future__ import annotations

import collections
import threading

from yt_dlp.cache import Cache
from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP

_SECTION = getattr(EJSBaseJCP, "_CACHE_SECTION", "challenge-solver")
# A player is ~3 MB; YouTube changes it every few days, and links can come from two at once.
_KEEP = 2

_players: collections.OrderedDict[str, object] = collections.OrderedDict()
_lock = threading.Lock()
_original_load = Cache.load
_original_store = Cache.store


def _ours(section, key) -> bool:
    return section == _SECTION and isinstance(key, str) and key.startswith("player:")


def _load(self, section, key, *args, **kwargs):
    if not _ours(section, key):
        return _original_load(self, section, key, *args, **kwargs)
    with _lock:
        if key in _players:
            _players.move_to_end(key)
            return _players[key]
    return kwargs.get("default", args[1] if len(args) > 1 else None)


def _store(self, section, key, data, *args, **kwargs):
    if not _ours(section, key):
        return _original_store(self, section, key, data, *args, **kwargs)
    with _lock:
        _players[key] = data
        _players.move_to_end(key)
        while len(_players) > _KEEP:
            _players.popitem(last=False)


def install() -> None:
    """Turns it on (once is enough; an updated yt-dlp without the switch just goes on as before)."""
    if not hasattr(EJSBaseJCP, "_ENABLE_PREPROCESSED_PLAYER_CACHE"):
        return
    EJSBaseJCP._ENABLE_PREPROCESSED_PLAYER_CACHE = True
    Cache.load = _load
    Cache.store = _store


def forget() -> None:
    with _lock:
        _players.clear()
