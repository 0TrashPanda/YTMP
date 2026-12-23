from yt_dlp import YoutubeDL
from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP

from ytmp_ytm import playercache
import ytmp_ytm.core  # noqa: F401  (turns it on)


def test_prepared_players_stay_in_memory_only(tmp_path):
    assert EJSBaseJCP._ENABLE_PREPROCESSED_PLAYER_CACHE
    playercache.forget()
    cache = YoutubeDL({"cachedir": str(tmp_path), "quiet": True}).cache
    section = EJSBaseJCP._CACHE_SECTION
    for n in range(3):
        cache.store(section, f"player:https://p/{n}", f"prepared {n}")
    # The newest two; nothing on disk.
    assert cache.load(section, "player:https://p/0") is None
    assert cache.load(section, "player:https://p/2") == "prepared 2"
    assert cache.load(section, "player:https://p/1") == "prepared 1"
    assert not list(tmp_path.rglob("*"))
    # Anything else still goes where yt-dlp puts it.
    cache.store("other", "k", {"a": 1})
    assert cache.load("other", "k") == {"a": 1}


def test_no_cache_dir_still_works():
    playercache.forget()
    cache = YoutubeDL({"cachedir": False, "quiet": True}).cache
    section = EJSBaseJCP._CACHE_SECTION
    cache.store(section, "player:x", "p")
    assert cache.load(section, "player:x") == "p"
    assert cache.load(section, "player:y", default="d") == "d"
