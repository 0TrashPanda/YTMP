"""YouTube Music logic as plain functions, with no HTTP.

The server wraps this in http.py; on Android, Chaquopy will call it directly.
See docs/implementation/sources/module-api.md.
"""

from __future__ import annotations

import contextlib
import functools
import copy
import logging
import queue
import re
import threading
import time
from concurrent.futures import Future, ThreadPoolExecutor
import urllib.parse
from dataclasses import dataclass, field

import requests
import yt_dlp
import ytmusicapi.mixins.browsing
import ytmusicapi.mixins.playlists
import ytmusicapi.mixins.watch
import ytmusicapi.parsers.search
from ytmusicapi import LikeStatus, YTMusic
from ytmusicapi.continuations import CONTINUATION_ITEMS, get_continuation_token
from ytmusicapi.helpers import initialize_headers
from ytmusicapi.navigation import NAVIGATION_BROWSE_ID, SECTION_LIST, SINGLE_COLUMN_TAB, TAB_CONTENT, TITLE, TWO_COLUMN_RENDERER, nav
from ytmusicapi.parsers.playlists import parse_playlist_items

from . import deno, keep, parse, playercache, pot, update, urgency
from .parse import MODULE_ID

deno.limit()

# The player script, prepared for the challenge solver, kept between songs (playercache.py).
playercache.install()

_PREFIXES = ("ytm:", "yt:")
_ARTIST_SONGS = 20
# Playlists come in parts (YouTube's, ~100 songs): the page shows the first right away and asks
# for more as you scroll, so a long one opens as fast as a short one. Without ytmusicapi's
# parts (see _first_part_only), public ones load whole, up to this many songs.
_PLAYLIST_SONGS = 1000
_HOME_SECTIONS = 12
# YTM's own names for these rows on Home; made from your history when YouTube leaves them out.
_LISTEN_AGAIN = "Listen again"
_QUICK_PICKS = "Quick picks"
_FROM_HISTORY = 20
# Listen again made from your history: the songs played in this many days.
_LISTEN_AGAIN_DAYS = 30
_GENRES_KEPT_S = 24 * 3600
_LIBRARY_ITEMS = 200
_YTM_ORIGIN = "https://music.youtube.com"
# Search types (the chips above the results) -> ytmusicapi's search filter.
SEARCH_TYPES = {
    "songs": "songs",
    "videos": "videos",
    "albums": "albums",
    "artists": "artists",
    "community_playlists": "community_playlists",
    "featured_playlists": "featured_playlists",
    "podcasts": "podcasts",
    "episodes": "episodes",
}
# Re-resolve stream URLs this long before YouTube says they expire.
_EXPIRY_MARGIN_S = 10 * 60
# A stream lookup taking longer than this gets yt-dlp's steps in the log, like a failed one.
_SLOW_RESOLVE_S = 8.0
# With PO tokens, yt-dlp also asks as YouTube's mobile web player (what yt-dlp's PO Token
# Guide recommends), with a token for its player request too. That player's links come with
# an ad and only work once it's over, so the usual player (no ads) goes first: the mobile web
# player is there for when YouTube's bot check turns the usual one away.
_PO_TOKEN_ARGS = {"player_client": ["visionos", "mweb"], "fetch_pot": ["always"], "skip": ["hls"]}
# yt-dlp's "initial data" is the watch page's other half (chapters, comments, heatmap): a
# request of ~0.8 s for every song whose answer we never use.
_PLAYER_SKIP = {"player_skip": ["initial_data"]}
# Without PO tokens the usual player (no ads) goes first too: yt-dlp's own order asks the TV
# player first, whose links come with an ad, so every song waited ~5 s for its link (the
# desktop app). yt-dlp's other players stay behind it for songs it can't play.
_PLAYER_CLIENTS = {"player_client": ["visionos", "default"]}
# Since 2026-11 YouTube often cuts the usual player's links off after their first MB (403 for
# any later range, a fresh link the same): it wants a PO token there too now, which yt-dlp can't
# give that player. A refused link turns that player off for a while; the TV player (no token,
# yt-dlp's own first choice; its links can come with a few seconds' ad wait) stands in. With
# tokens it stands in alone: the mobile web player behind it never gave a link there (YouTube
# streams it only the new way, SABR, which yt-dlp can't play: 0 of ~80 lookups on 2026-12-22)
# and cost ~1 s a song (its settings page, its player request).
# Ten minutes, not longer: a refused try costs little (its link still plays the first MB,
# about a minute, while the TV player's link is looked up), and the TV player costs ~5 s on
# every song (owner's call, 2026-12-23).
_CUT_OFF_PAUSE_S = 10 * 60
_CUT_OFF_CLIENTS = {"player_client": ["tv_samsung", "default", "-visionos"]}
_CUT_OFF_PO_TOKEN_CLIENTS = {"player_client": ["tv_samsung"]}
# The usual player alone: what races the TV player while the usual one counts as cut off.
_USUAL_CLIENTS = {"player_client": ["visionos"]}
# A lookup someone is waiting for (urgency NOW or LOOKING) that has no link after this long:
# the other player (TV or usual) is asked at the same time, and the first working link plays.
# It costs one more lookup (one or two requests), only for slow ones; the loser's link is kept
# for when the winner's is cut off (see _take_spare). Next-song and background lookups don't race.
_RACE_AFTER_S = 2.0
# Waiting longer than this for an ad to end is not worth it: the song fails instead.
_MAX_AD_WAIT_S = 60
# After YouTube's bot check, playback tries again after this long, never longer (owner's call,
# 2026-12-23): a refused try is one request, every minute of pause is a minute without music.
# Doubling pauses (up to 30 min) were a guess no log backed up.
_BOT_CHECK_PAUSE_S = 2 * 60
# The bot check covers the whole network: after any bot check, background lookups (the song
# cache filling) stop this long, so they can't bring it back for everyone at home. Their own
# bot check doesn't pause playback, which finds out with one try of its own.
_BACKGROUND_BOT_CHECK_PAUSE_S = 2 * 3600
_BOT_CHECK = "YouTube is blocking requests from this network for now (bot check)."

log = logging.getLogger("ytmp_ytm")

# New episodes on Home: at most this many.
_NEW_EPISODES = 10
# The podcast of an episode whose podcast couldn't be looked up: still an episode (no music radio after it).
_UNKNOWN_PODCAST = {"id": "", "name": "Podcast"}
# YouTube Music's New episodes: an automatic list of the newest episodes of your podcasts.
NEW_EPISODES = "RDPN"
# What YouTube Music calls a podcast episode in a watch playlist.
_EPISODE = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"
# Albums as playlists (album links: music.youtube.com/playlist?list=OLAK5uy_…).
_ALBUM_PLAYLIST = "OLAK5uy_"
# Which podcast an episode is from (video ID -> {id, name}), shared by all accounts: it never changes.
_podcast_of_episode: dict[str, dict | None] = {}
_podcast_lock = threading.Lock()


def log_to(sink) -> None:
    """Sends this module's log to [sink].log(level, logger name, text): on Android, the app's log (Chaquopy)."""

    class _Handler(logging.Handler):
        def emit(self, record: logging.LogRecord) -> None:
            try:
                text = record.getMessage()
                if record.exc_info:
                    text += "\n" + logging.Formatter().formatException(record.exc_info)
                sink.log(record.levelno, record.name, text)
            except Exception:
                pass

    log.addHandler(_Handler())
    log.setLevel(logging.INFO)
    log.propagate = False


class NotFound(Exception):
    pass


class Unavailable(Exception):
    pass


class Blocked(Unavailable):
    """YouTube's bot check: no lookups from this network for a while. The song itself is fine."""

    def __init__(self, message: str, retry_at: float | None = None):
        super().__init__(message)
        # When lookups go again (epoch seconds).
        self.retry_at = retry_at


class NotSignedIn(Exception):
    pass


@dataclass
class StreamInfo:
    url: str
    expires_at: float
    mime_type: str
    bitrate: float | None
    # Exact, unlike some listings (podcasts say "3 hr 36 min"); the host uses it to end the song.
    duration_ms: int | None = None
    http_headers: dict[str, str] = field(default_factory=dict)
    # The YouTube player the link is for (its `c`, e.g. "visionos").
    client: str = ""
    resolved_at: float = field(default_factory=time.time)

    def to_json(self) -> dict:
        return {
            "url": self.url,
            "expiresAt": int(self.expires_at * 1000),
            "mimeType": self.mime_type,
            "bitrate": self.bitrate,
            "loudnessDb": None,
            "durationMs": self.duration_ms,
        }


def video_id(song_id: str) -> str:
    """'ytm:abc' -> 'abc'. Plain IDs are accepted too."""
    for prefix in _PREFIXES:
        if song_id.startswith(prefix):
            return song_id[len(prefix):]
    return song_id


class YtmCore:
    def __init__(self, language: str = "en", location: str = "BE", js_runtime: str | None = None,
                 pot_url: str | None = None):
        """[pot_url]: a bgutil PO token server (http://host:4416), for PO tokens on a server.
        On the phone, the app hands pot.py a WebView instead."""
        self._ytm = YTMusic(language=language, location=location)
        keep.record(self._ytm)
        _search_without_titles(self._ytm)
        self._ydl_opts = {
            "format": "bestaudio[ext=m4a]/bestaudio",
            "noplaylist": True,
        }
        if js_runtime:
            self._ydl_opts["js_runtimes"] = {js_runtime: {}}
        self._pot_url = pot_url
        self._ydl_opts["extractor_args"] = {"youtube": {**_PLAYER_SKIP, **_PLAYER_CLIENTS}}
        if pot_url:
            self._ydl_opts["extractor_args"]["youtubepot-bgutilhttp"] = {"base_url": [pot_url]}
        self._bot_check = _BotCheck()
        self._cut_off = _CutOff()
        self._streams: dict[str, StreamInfo] = {}
        self._lock = threading.Lock()
        # A lock per song being looked up: see stream().
        self._resolving: dict[str, tuple[threading.Lock, urgency.Urgency]] = {}
        # Links of the player that lost a race (see _RACE_AFTER_S), for when the winner's is cut off.
        self._spares: dict[str, Future] = {}
        self._ydls = _YdlPool()
        # (when, answer) of genres(): kept for a day.
        self._genres: tuple[float, dict] | None = None
        self._language = language
        self._location = location
        # The signed-in YouTube Music account (the phone owner's), next to the anonymous one
        # that everything shared (search, rooms) keeps using.
        self._user: YTMusic | None = None
        for level, note in update.take_notes():
            log.log(level, "%s", note)
        log.info("yt-dlp %s, ytmusicapi %s", update.describe(), _version("ytmusicapi"))

    def warm_up(self) -> None:
        """Gets YouTube Music's visitor ID now, in the background: the first search or page needs
        it, and would otherwise wait for it (a 650 KB page, ~1 s), once per request made at
        the same time."""

        def visit() -> None:
            try:
                _ = self._ytm.base_headers
            except Exception as e:  # offline: the first request tries again
                log.info("No visitor ID yet: %s", e)

        threading.Thread(target=visit, name="ytm-warm-up", daemon=True).start()

    def sign_in(self, cookie: str) -> dict:
        """Uses the cookies of a signed-in music.youtube.com session for personal pages.

        Raises NotSignedIn when they don't belong to a signed-in session (any more).
        Returns the account (see account()).
        """
        if "__Secure-3PAPISID=" not in cookie:
            raise NotSignedIn("Not signed in to YouTube Music")
        headers = initialize_headers()
        headers.update({"cookie": cookie, "x-goog-authuser": "0", "x-origin": _YTM_ORIGIN, "origin": _YTM_ORIGIN, "authorization": "SAPISIDHASH 0"})
        user = YTMusic(auth=dict(headers), language=self._language, location=self._location)
        keep.record(user)
        _search_without_titles(user)
        account = _account(user)
        self._user = user
        return account

    def sign_out(self) -> None:
        self._user = None

    def signed_in_as(self, cookie: str) -> "YtmCore":
        """This core for one signed-in account (a server serves several): the same anonymous
        YouTube Music and stream cache, with [cookie]'s account for the personal pages.

        Raises NotSignedIn when the cookies aren't (or no longer) signed in.
        """
        view = copy.copy(self)
        view._user = None
        view.sign_in(cookie)
        return view

    def account(self) -> dict | None:
        """The signed-in account: {name, handle, photoUrl}, or None."""
        return _account(self._user) if self._user else None

    def _signed_in(self) -> YTMusic:
        if not self._user:
            raise NotSignedIn("Not signed in to YouTube Music")
        return self._user

    def library(self) -> dict:
        """The signed-in account's playlists (Liked music first) and podcasts, as home sections."""
        user = self._signed_in()
        with ThreadPoolExecutor(2) as pool:
            playlists = pool.submit(user.get_library_playlists, limit=_LIBRARY_ITEMS)
            podcasts = pool.submit(user.get_library_podcasts, limit=_LIBRARY_ITEMS)
            sections = [
                {"title": "Playlists", "items": parse.once([item for p in playlists.result() if (item := parse.library_playlist(p))], parse.item_key)},
                {"title": "Podcasts", "items": parse.once([item for p in podcasts.result() if (item := parse.library_podcast(p))], parse.item_key)},
            ]
        return {"sections": sections}

    def search(self, query: str, type: str = "all", limit: int = 20, personal: bool = False) -> dict:
        """Search results as sections (see SearchPage in protocol/Catalog.kt).

        One type gives one section; "all" gives YTM's mixed results, grouped like YTM does.
        With [personal], as the signed-in account (results fit its taste, like in YTM).
        """
        ytm = self._signed_in() if personal else self._ytm

        def spelled(q: str, **kwargs) -> tuple[list[dict], str | None]:
            """_spelled_search as [ytm]. Signed in, YouTube didn't say "Did you mean" for
            "Karmachameleon" (signed out it does), so the same search signed out runs alongside,
            only for its suggestion: one more request, no extra wait."""
            if ytm is self._ytm:
                return _spelled_search(ytm, q, **kwargs)
            with ThreadPoolExecutor(2) as pool:
                mine = pool.submit(_spelled_search, ytm, q, **kwargs)
                anonymous = pool.submit(_spelled_search, self._ytm, q, **kwargs)
                results, corrected = mine.result()
                if not corrected:
                    with contextlib.suppress(Exception):  # only a hint: the results are what count
                        corrected = anonymous.result()[1]
                return results, corrected

        if type == "all":
            # YTM's mixed results mostly lack song durations (and sometimes artists), so the
            # songs and videos come from their own searches, run at the same time.
            def all_three(q: str, first: bool) -> tuple[list, list, list, str | None]:
                with ThreadPoolExecutor(3) as pool:
                    mixed = pool.submit(spelled, q) if first else pool.submit(_spelled_search, ytm, q)
                    songs = pool.submit(_spelled_search, ytm, q, filter="songs", limit=parse.ALL_LIMITS["songs"])
                    videos = pool.submit(_spelled_search, ytm, q, filter="videos", limit=parse.ALL_LIMITS["videos"])
                    (m, fix), (s, _), (v, _) = mixed.result(), songs.result(), videos.result()
                    return m, s, v, fix

            mixed, songs, videos, corrected = all_three(query, first=True)
            if corrected:
                # YTM's "Did you mean" (not its "Showing results for", which already corrects):
                # the results are for the misspelling ("karmachameleon" has no Culture Club), and
                # YTM's own app shows the corrected search. Costs one more round of searches
                # (~0.5 s) only when YTM thinks it's misspelled; not doing it costs retyping.
                mixed, songs, videos, _ = all_three(corrected, first=False)
            return {"sections": parse.sections_from_all(mixed, songs, videos)}
        if type not in SEARCH_TYPES:
            raise NotFound(f"Unknown search type: {type}")
        results, corrected = spelled(query, filter=SEARCH_TYPES[type], limit=limit)
        if corrected:  # as above
            results, _ = _spelled_search(ytm, corrected, filter=SEARCH_TYPES[type], limit=limit)
        # ytmusicapi treats limit as a minimum, so cut the list ourselves.
        items = parse.once([item for r in results if (item := parse.search_item(r))], parse.item_key)[:limit]
        return {"sections": [{"title": parse.SECTION_TITLES[type], "type": type, "items": items}]}

    def suggestions(self, query: str, personal: bool = False) -> list[str]:
        """What YTM suggests while typing [query], e.g. "daft p" -> "daft punk one more time".

        With [personal], as the signed-in account.
        """
        if not query.strip():
            return []
        ytm = self._signed_in() if personal else self._ytm
        return [s for s in ytm.get_search_suggestions(query) if isinstance(s, str)]

    def radio(self, seed_id: str, limit: int = 50, personal: bool = False) -> list[dict]:
        """YTM's radio for a song: similar songs, usually starting with the song itself.

        With [personal], as the signed-in account (it fits its taste, like in YTM).
        """
        ytm = self._signed_in() if personal else self._ytm
        try:
            playlist = ytm.get_watch_playlist(videoId=video_id(seed_id), radio=True, limit=limit)
        except Exception as e:  # ytmusicapi raises plain exceptions for unknown IDs
            raise NotFound(str(e)) from e
        return parse.once([song for t in playlist.get("tracks") or [] if (song := parse.song_from_watch(t))])[:limit]

    def song(self, song_id: str) -> dict:
        """One song (or episode) by its ID, for a link to it: what it is, by whom, how long."""
        vid = video_id(song_id)
        try:
            tracks = self._ytm.get_watch_playlist(videoId=vid, limit=1).get("tracks") or []
        except Exception as e:  # ytmusicapi raises plain exceptions for unknown IDs
            raise NotFound(str(e)) from e
        track = next((t for t in tracks if t.get("videoId") == vid), None)
        song = parse.song_from_watch(track) if track else None
        if not song:
            raise NotFound("YouTube Music doesn't have that song")
        if track.get("videoType") == _EPISODE:
            # An episode plays as one (resumed, at the room's speed) with its podcast.
            song["podcast"] = self._podcast_of(vid) or _UNKNOWN_PODCAST
        return song

    def artist(self, artist_id: str) -> dict:
        """An artist page: their top songs, albums and singles, videos and playlists."""
        try:
            a = self._ytm.get_artist(artist_id)
        except Exception as e:
            # YouTube sends some visitors another page layout (no musicImmersiveHeaderRenderer), and
            # some artists have a section ytmusicapi can't read (a carousel without a title): read
            # the page ourselves then, the way ytmusicapi does, with whichever header it has.
            try:
                a = _artist_any_header(self._ytm, artist_id)
            except Exception:
                a = None
            if not a:
                raise NotFound(str(e)) from e
            log.info("Artist %s read without ytmusicapi (%s)", artist_id, e)
            keep.save("artist", artist_id, e, note="read with the fallback for another header")
        songs_section = a.get("songs") or {}
        # The top songs on the page (5, like YTM shows them). All their songs are a playlist
        # (songsPlaylistId): the page loads it when it needs more, so it opens a request sooner.
        songs = parse.once([s for t in songs_section.get("results") or [] if (s := parse.song_from_search(t))])
        return {
            "id": artist_id,
            "name": a.get("name") or "",
            "thumbnails": parse.thumbnails(a.get("thumbnails") or []),
            "description": a.get("description"),
            "songs": songs[:_ARTIST_SONGS],
            "albums": parse.once([parse.album_summary(x, "Album") for x in (a.get("albums") or {}).get("results") or [] if x.get("browseId")]),
            "singles": parse.once([parse.album_summary(x, "Single") for x in (a.get("singles") or {}).get("results") or [] if x.get("browseId")]),
            "songsPlaylistId": (songs_section.get("browseId") or "").removeprefix("VL") or None,
            # A channel opened as an artist has only these (lofi channels, podcast makers).
            "videos": parse.once([s for v in (a.get("videos") or {}).get("results") or [] if (s := parse.song_from_search(v))]),
            "playlists": parse.once([p for x in (a.get("playlists") or {}).get("results") or [] if (p := parse.channel_playlist(x))]),
        }

    def album(self, album_id: str) -> dict:
        """An album with its songs (they use the album's art). Also by its playlist ID (OLAK5uy_…), as album links have it."""
        try:
            if album_id.startswith(_ALBUM_PLAYLIST):
                album_id = self._ytm.get_album_browse_id(album_id) or album_id
            alb = self._ytm.get_album(album_id)
        except Exception as e:
            raise NotFound(str(e)) from e
        thumbnails = parse.thumbnails(alb.get("thumbnails") or [])
        album_ref = {"id": album_id, "name": alb.get("title") or ""}
        songs = []
        for t in alb.get("tracks") or []:
            if not t.get("videoId"):
                continue
            songs.append({
                "id": f"{MODULE_ID}:{t['videoId']}",
                "title": t.get("title") or "",
                "artists": [{"id": a.get("id"), "name": a.get("name", "")} for a in t.get("artists") or []],
                "album": album_ref,
                "durationMs": int((t.get("duration_seconds") or 0) * 1000) or parse.parse_length(t.get("duration")),
                "thumbnails": thumbnails,
                "explicit": bool(t.get("isExplicit")),
            })
        return {
            "id": album_id,
            "title": alb.get("title") or "",
            "kind": alb.get("type") or "Album",
            "year": alb.get("year"),
            "artists": [{"id": a.get("id"), "name": a.get("name", "")} for a in alb.get("artists") or []],
            "thumbnails": thumbnails,
            "songs": songs,
        }

    def playlist(self, playlist_id: str, personal: bool = False, more: str | None = None) -> dict:
        """A playlist with its songs: a public one, or with [personal] also the signed-in account's own (Liked music is "LM").

        It comes in parts: the first, then [more] (the page's "more") asks for the next songs only.
        """
        if playlist_id == NEW_EPISODES:
            return self._new_episodes_list()
        ytm = self._signed_in() if personal else self._ytm
        if more:
            return self._more_of_playlist(ytm, playlist_id, more, places=personal)
        try:
            if _first_part_only:
                p, token = _first_part_of(ytm, playlist_id)
            else:
                p, token = ytm.get_playlist(playlist_id, limit=None if personal else _PLAYLIST_SONGS), None
        except Exception as e:
            # ytmusicapi's message is about YouTube's page layout: keep it for the log only.
            log.info("playlist %s: %s", playlist_id, e)
            raise NotFound("Couldn't find this playlist (it may be private)") from e
        author = p.get("author")
        owned = bool(personal and p.get("owned"))
        count = p.get("trackCount")
        return {
            "id": playlist_id,
            "title": p.get("title") or "",
            "author": (author.get("name") if isinstance(author, dict) else author) or None,
            "description": p.get("description"),
            "thumbnails": parse.thumbnails(p.get("thumbnails") or []),
            **parse.playlist_songs(p.get("tracks") or [], places=personal),
            "owned": owned,
            "more": token,
            "songCount": count if isinstance(count, int) else None,
        }

    def _more_of_playlist(self, ytm: YTMusic, playlist_id: str, token: str, places: bool) -> dict:
        """The next part of a playlist: only its songs (and the token for the part after it).
        [places]: your own, with each song's place in it."""
        try:
            response = ytm._send_request("browse", {"continuation": token})
            items = nav(response, CONTINUATION_ITEMS, True) or []
            tracks = parse_playlist_items(items)
            following = get_continuation_token(items) if items else None
        except Exception as e:
            log.info("playlist %s, more: %s", playlist_id, e)
            raise NotFound("Couldn't load more songs of this playlist") from e
        # Only the songs count: the page adds them to the part(s) it has.
        return {
            "id": playlist_id,
            "title": "",
            "author": None,
            "description": None,
            "thumbnails": [],
            **parse.playlist_songs(tracks, places=places),
            "more": following if tracks else None,
        }

    def podcast(self, podcast_id: str, personal: bool = False) -> dict:
        """A podcast with its episodes, newest first. [personal]: as the signed-in account, so it says whether it's in its library."""
        ytm = self._signed_in() if personal else self._ytm
        try:
            p = ytm.get_podcast(podcast_id)
        except Exception as e:
            raise NotFound(str(e)) from e
        ref = {"id": podcast_id, "name": p.get("title") or ""}
        author = p.get("author")
        return {
            "id": podcast_id,
            "title": ref["name"],
            "author": (author.get("name") if isinstance(author, dict) else author) or None,
            "description": p.get("description"),
            "thumbnails": parse.thumbnails(p.get("thumbnails") or []),
            "episodes": parse.once([
                {"song": song, "date": parse.episode_date(e.get("date")), "description": e.get("description")}
                for e in p.get("episodes") or []
                if (song := parse.episode_song(e, ref))
            ], lambda e: e["song"]["id"]),
            "saved": bool(p.get("saved")) if personal else None,
        }

    def set_podcast_saved(self, podcast_id: str, saved: bool) -> None:
        """Subscribes to a podcast (adds it to the account's library), or unsubscribes."""
        playlist_id = podcast_id.removeprefix("MPSP")
        self._signed_in().rate_playlist(playlist_id, LikeStatus.LIKE if saved else LikeStatus.INDIFFERENT)

    def new_episodes(self, limit: int = _NEW_EPISODES) -> list[dict]:
        """The newest episodes of the podcasts in the account's library (YouTube Music's New episodes), as songs."""
        return self._new_episodes_songs(self._new_episodes_page(), limit)

    def _new_episodes_page(self) -> dict:
        """YouTube Music's New episodes as ytmusicapi reads it, or with no episodes when there are none."""
        user = self._signed_in()
        try:
            return user.get_episodes_playlist(NEW_EPISODES)
        except KeyError:
            # Without new episodes YouTube sends a page with no contents (and no header) at all.
            if "contents" not in user._send_request("browse", {"browseId": "VL" + NEW_EPISODES}):
                return {}
            raise

    def _new_episodes_songs(self, found: dict, limit: int) -> list[dict]:
        """The episodes of a New episodes page as songs, each with its podcast for the first [limit]."""
        episodes = parse.once([e for e in found.get("episodes") or [] if e.get("videoId")], lambda e: e["videoId"])
        # That list doesn't say which podcast an episode is from; the episode's own page does
        # (one request each, remembered). Past [limit] the songs are still episodes, with the
        # podcast unknown: looking up 50 would keep a list waiting for seconds.
        with ThreadPoolExecutor(4) as pool:
            podcasts = list(pool.map(self._podcast_of, [e.get("videoId") for e in episodes[:limit]]))
        podcasts += [None] * (len(episodes) - len(podcasts))
        return [song for e, podcast in zip(episodes, podcasts) if (song := parse.episode_song(e, podcast or _UNKNOWN_PODCAST))]

    def _new_episodes_list(self) -> dict:
        """New episodes opened as a list (from the library, or kept offline): YouTube's page for it
        isn't a playlist's, so get_playlist can't read it."""
        try:
            found = self._new_episodes_page()
        except (NotSignedIn, requests.RequestException):
            raise
        except Exception as e:
            log.info("new episodes: %s", e)
            raise NotFound("Couldn't open New episodes") from e
        songs = self._new_episodes_songs(found, _NEW_EPISODES)
        return {
            "id": NEW_EPISODES,
            "title": found.get("title") or "New episodes",
            "author": None,
            "description": None,
            "thumbnails": parse.thumbnails(found.get("thumbnails") or []),
            "songs": songs,
            "itemIds": [],
            "owned": False,
            "more": None,
            "songCount": len(songs),
        }

    def _podcast_of(self, video_id: str | None) -> dict | None:
        """The podcast an episode is from ({id, name}), looked up once."""
        if not video_id:
            return None
        with _podcast_lock:
            if video_id in _podcast_of_episode:
                return _podcast_of_episode[video_id]
        try:
            author = self._ytm.get_episode(video_id).get("author") or {}
        except Exception as e:
            log.info("No podcast for episode %s: %s", video_id, e)
            return None
        podcast = {"id": author["id"], "name": author.get("name") or ""} if author.get("id") else None
        with _podcast_lock:
            if len(_podcast_of_episode) > 2000:
                _podcast_of_episode.clear()
            _podcast_of_episode[video_id] = podcast
        return podcast

    def lyrics(self, song_id: str) -> dict:
        """The song's lyrics in YouTube Music: {plain, synced: [{timeMs, text}] or None, source}.

        Synced (each line with its start) when YouTube Music has them timed. NotFound when it
        has none.
        """
        vid = video_id(song_id)
        try:
            browse_id = self._ytm.get_watch_playlist(videoId=vid, limit=1).get("lyrics")
            found = self._ytm.get_lyrics(browse_id, timestamps=True) if browse_id else None
        except Exception as e:
            log.info("lyrics %s: %s", vid, e)
            raise NotFound("No lyrics for this song") from e
        if not found or not found.get("lyrics"):
            raise NotFound("No lyrics for this song")
        # "Source: LyricFind": who YouTube Music has them from.
        provider = str(found.get("source") or "").removeprefix("Source:").strip()
        source = f"YouTube Music ({provider})" if provider else "YouTube Music"
        if found.get("hasTimestamps"):
            synced = [{"timeMs": int(line.start_time), "text": line.text} for line in found["lyrics"]]
            return {"plain": "\n".join(line["text"] for line in synced), "synced": synced, "source": source}
        return {"plain": str(found["lyrics"]), "synced": None, "source": source}

    def rating(self, song_id: str) -> str:
        """The signed-in account's thumbs on this song: "like", "dislike" or "none"."""
        vid = video_id(song_id)
        tracks = self._signed_in().get_watch_playlist(videoId=vid, limit=1).get("tracks") or []
        status = next((t.get("likeStatus") for t in tracks[:1] if t.get("videoId") == vid), None)
        return {"LIKE": "like", "DISLIKE": "dislike"}.get(status or "", "none")

    def set_rating(self, song_id: str, rating: str) -> None:
        status = {"like": LikeStatus.LIKE, "dislike": LikeStatus.DISLIKE}.get(rating, LikeStatus.INDIFFERENT)
        self._signed_in().rate_song(video_id(song_id), status)

    def liked(self, song_id: str) -> bool:
        """Whether the signed-in account likes this song (thumbs up)."""
        return self.rating(song_id) == "like"

    def set_liked(self, song_id: str, liked: bool) -> None:
        self.set_rating(song_id, "like" if liked else "none")

    # Your own playlists: items are songs with their place in the playlist ({songId, itemId}).

    def remove_from_playlist(self, playlist_id: str, items: list[dict]) -> None:
        videos = [{"videoId": video_id(str(i["songId"])), "setVideoId": str(i["itemId"])} for i in items if i.get("itemId")]
        if not videos:
            return
        if self._signed_in().remove_playlist_items(playlist_id, videos) != "STATUS_SUCCEEDED":
            raise Unavailable("Couldn't remove it from the playlist")

    def move_in_playlist(self, playlist_id: str, item_id: str, before_item_id: str | None) -> None:
        move = (item_id, before_item_id) if before_item_id else item_id
        if self._signed_in().edit_playlist(playlist_id, moveItem=move) != "STATUS_SUCCEEDED":
            raise Unavailable("Couldn't move it")

    def rename_playlist(self, playlist_id: str, title: str) -> None:
        title = title.replace("<", "").replace(">", "").strip()
        if not title:
            raise Unavailable("A playlist needs a name")
        if self._signed_in().edit_playlist(playlist_id, title=title) != "STATUS_SUCCEEDED":
            raise Unavailable("Couldn't rename the playlist")

    def delete_playlist(self, playlist_id: str) -> None:
        if self._signed_in().delete_playlist(playlist_id) != "STATUS_SUCCEEDED":
            raise Unavailable("Couldn't delete the playlist")

    def add_to_history(self, song_id: str) -> None:
        """Tells YouTube Music the signed-in account played this song (its history, and so its suggestions)."""
        user = self._signed_in()
        status = user.add_history_item(user.get_song(video_id(song_id))).status_code
        if status != 204:
            raise Unavailable(f"YouTube Music didn't take the play ({status})")

    def history(self) -> list[dict]:
        """The signed-in account's YouTube Music history, newest first: {song, daysAgo}.

        YouTube Music lists about the last 200 songs, in groups by day ("Today", "Yesterday",
        "Monday", "Last week", "March 2026"); daysAgo is about how long ago that was (None: unknown).
        """
        try:
            tracks = self._signed_in().get_history()
        except NotSignedIn:
            raise
        except Exception as e:
            log.info("history: %s", e)
            raise Unavailable("Couldn't load your YouTube Music history") from e
        today = time.localtime()
        out = []
        for t in tracks:
            song = parse.song_from_search(t)
            if song:
                out.append({"song": song, "daysAgo": parse.days_ago(t.get("played"), today)})
        return out

    def own_playlists(self) -> list[dict]:
        """The signed-in account's own playlists (the ones songs can be saved to): {id, title, thumbnails}.

        YouTube Music can list a playlist twice (its pages overlap): each is in here once.
        """
        out, seen = [], set()
        for p in self._signed_in().get_library_playlists(limit=_LIBRARY_ITEMS):
            pid = p.get("playlistId")
            if not p.get("owned") or not pid or pid in ("LM", "SE") or pid in seen:
                continue
            seen.add(pid)
            out.append({"id": pid, "title": p.get("title") or "", "thumbnails": parse.thumbnails(p.get("thumbnails") or [])})
        return out

    def add_to_playlist(self, playlist_id: str, song_ids: list[str]) -> None:
        result = self._signed_in().add_playlist_items(playlist_id, [video_id(s) for s in song_ids])
        if not isinstance(result, dict) or result.get("status") != "STATUS_SUCCEEDED":
            # YouTube asks to confirm duplicates instead of adding them.
            raise Unavailable("Already in this playlist" if "duplicate" in str(result).lower() else "Couldn't add it to the playlist")

    def create_playlist(self, title: str, song_ids: list[str]) -> str:
        """A new private playlist with these songs; returns its ID."""
        result = self._signed_in().create_playlist(title.replace("<", "").replace(">", ""), "", video_ids=[video_id(s) for s in song_ids])
        if not isinstance(result, str):
            raise Unavailable("Couldn't make the playlist")
        return result

    def home(self, personal: bool = False) -> dict:
        """YTM's home page: quick picks, new releases, mixes and playlists.

        [personal]: the signed-in account's own home, instead of the one without an account.
        """
        ytm = self._signed_in() if personal else self._ytm
        sections = []
        with ThreadPoolExecutor(2) as pool:
            # At the same time: the new episodes take a lookup per podcast, and your history is
            # there for the rows YouTube leaves out. Home itself is asked on this thread, so a
            # Home page that can't be read is kept ([keep] records per thread).
            episodes = pool.submit(self.new_episodes) if personal else None
            history = pool.submit(lambda: ytm.get_history()) if personal else None
            home_sections = ytm.get_home(limit=_HOME_SECTIONS)
            if episodes:
                # New episodes of your podcasts first, like YouTube Music shows them to podcast listeners.
                try:
                    if found := episodes.result():
                        sections.append({"title": "New episodes", "items": [{"kind": "song", "song": s, "video": False} for s in found]})
                except Exception as e:
                    log.info("No new episodes on Home: %s", e)
            played = []
            if history:
                try:
                    played = history.result() or []
                except Exception as e:
                    log.info("No history for Home: %s", e)
        titles = {s.get("title") for s in home_sections}
        if played:
            sections += self._from_history(played, ytm, listen_again=_LISTEN_AGAIN not in titles, quick_picks=_QUICK_PICKS not in titles)
        for s in home_sections:
            items = parse.once([item for c in s.get("contents") or [] if (item := parse.home_item(c))], parse.item_key)
            if items:
                sections.append({"title": s.get("title") or "", "strapline": s.get("strapline"), "items": items})
        return {"sections": sections}

    def _from_history(self, played: list[dict], ytm: YTMusic, listen_again: bool, quick_picks: bool) -> list[dict]:
        """Listen again and Quick picks made from your history, for when YouTube's Home leaves
        them out (it does for some accounts): Listen again, the songs you played lately, most
        played first, then the newest; Quick picks, the radio of the newest one without those.

        YouTube Music's history lists a song you replay once (it moves to the top), so mostly
        there's nothing to count: pages replace this Listen again with the one from your YTMP
        history, which has every play (madeHere)."""
        counts: dict[str, int] = {}
        items: dict[str, dict] = {}
        today = time.localtime()
        for t in played:
            item = parse.home_item(t)
            # Episodes have no radio and aren't music to pick from.
            if not item or item["kind"] != "song" or "PODCAST" in str(t.get("videoType")):
                continue
            key = item["song"]["id"]
            items.setdefault(key, item)
            # A play counts when it was lately (or when the history doesn't say when, in another language).
            days = parse.days_ago(t.get("played"), today)
            if days is None or days <= _LISTEN_AGAIN_DAYS:
                counts[key] = counts.get(key, 0) + 1
        if not items:
            return []
        newest = list(items)
        lately = [k for k in newest if k in counts]
        often = sorted(lately, key=lambda k: (-counts[k], newest.index(k)))[:_FROM_HISTORY]
        out = []
        if listen_again and often:
            out.append({"title": _LISTEN_AGAIN, "items": [items[k] for k in often], "madeHere": True})
        if quick_picks:
            try:
                skip = set(often) if listen_again else set()
                radio = ytm.get_watch_playlist(videoId=video_id(newest[0]), radio=True, limit=_FROM_HISTORY * 2)
                picks = [
                    {"kind": "song", "song": s, "video": t.get("videoType") not in (None, "MUSIC_VIDEO_TYPE_ATV")}
                    for t in radio.get("tracks") or []
                    if (s := parse.song_from_watch(t)) and s["id"] not in skip and s["id"] != newest[0]
                ]
                if picks:
                    out.append({"title": _QUICK_PICKS, "items": parse.once(picks, parse.item_key)[:_FROM_HISTORY], "madeHere": True})
            except Exception as e:
                log.info("No Quick picks from history: %s", e)
        return out

    def genres(self) -> dict:
        """YouTube Music's genres (Explore → Moods & genres): {genres: [{id, title}]}, the id for [genre].

        Kept for a day: they hardly change."""
        with self._lock:
            kept = self._genres
        if kept and kept[0] > time.time() - _GENRES_KEPT_S:
            return kept[1]
        categories = self._ytm.get_mood_categories() or {}
        # The section called "Genres" (in the module's language); else all of them.
        named = [items for title, items in categories.items() if "genre" in str(title).lower()]
        found = []
        for items in named or list(categories.values()):
            for c in items or []:
                if isinstance(c, dict) and c.get("params") and c.get("title"):
                    found.append({"id": c["params"], "title": c["title"]})
        answer = {"genres": parse.once(found)}
        with self._lock:
            self._genres = (time.time(), answer)
        return answer

    def genre(self, genre_id: str) -> dict:
        """A genre's page, as Home-like rows: songs, featured and community playlists, music videos,
        albums. NotFound when it has none.

        Read like Home, not with ytmusicapi's get_mood_playlists: that one only knows playlists
        and breaks on the songs these pages have now."""
        try:
            response = self._ytm._send_request("browse", {"browseId": "FEmusic_moods_and_genres_category", "params": genre_id})
        except Exception as e:
            log.info("genre %s: %s", genre_id, e)
            raise NotFound("No page for this genre") from e
        sections = []
        for row in nav(response, SINGLE_COLUMN_TAB + SECTION_LIST, True) or []:
            try:
                parsed = _with_straplines([row])
            except Exception as e:
                # A row it doesn't know: the page goes on without it.
                log.info("genre %s: a row: %s", genre_id, e)
                continue
            for s in parsed:
                items = parse.once([item for c in s.get("contents") or [] if (item := parse.home_item(c))], parse.item_key)
                if items:
                    sections.append({"title": s.get("title") or "", "items": items})
        if not sections:
            raise NotFound("No page for this genre")
        return {"sections": sections}

    def stream(self, song_id: str, fresh: bool = False, level: int = urgency.NOW, retry: bool = False,
               refused: int | None = None) -> StreamInfo:
        """Direct stream URL, resolved on demand and cached until shortly before it expires.

        [fresh] skips the cache, for when a cached URL stopped working before its expiry
        (YouTube sometimes revokes them early, or cuts them off after their first MB).
        [level]: how urgent it is (urgency.py). [retry]: someone asked to try again now, also
        while lookups are paused after YouTube's bot check. [refused]: the `expiresAt` of the link
        a player got from here and YouTube refused: like [fresh], unless that link is gone already
        (someone else hit the refusal first: they get the new one).
        """
        vid = video_id(song_id)
        if refused is not None and (cached := self._cached_stream(vid)) and cached.to_json()["expiresAt"] == refused:
            fresh = True
        if not fresh and (cached := self._cached_stream(vid)):
            return cached
        if fresh:
            # Out of the cache at once: whoever else asks meanwhile (the player, on its own) waits
            # for the new link instead of getting the refused one.
            with self._lock:
                refused = self._streams.pop(vid, None)
            if refused and refused.client == "visionos" and self._cut_off.seen():
                log.warning("stream %s: YouTube refused the usual player's link: the TV player for %d min",
                            vid, _CUT_OFF_PAUSE_S // 60)
            if spare := self._take_spare(vid, refused):
                return spare
        # The same song asked for twice at once (the room warming up its next song while the
        # phone fetches it into its song cache): one lookup, the other waits for its answer, and
        # makes it as urgent as itself (the next song, looked up early, now has to play).
        with self._lock:
            entry = self._resolving.get(vid)
            if entry is None:
                entry = self._resolving[vid] = (threading.Lock(), urgency.Urgency(level))
            else:
                entry[1].raise_to(level)
        resolving, who = entry
        asked = time.time()
        with resolving:
            try:
                if (cached := self._cached_stream(vid)) and (not fresh or cached.resolved_at >= asked):
                    # Also when fresh: it was looked up while this call waited for that lookup.
                    return cached
                return self._resolve(vid, who, retry)
            finally:
                with self._lock:
                    if self._resolving.get(vid) is entry:
                        del self._resolving[vid]

    def _cached_stream(self, vid: str) -> StreamInfo | None:
        with self._lock:
            cached = self._streams.get(vid)
        return cached if cached and cached.expires_at - _EXPIRY_MARGIN_S > time.time() else None

    def _take_spare(self, vid: str, refused: StreamInfo | None) -> StreamInfo | None:
        """The link of the player that lost the race, when the winner's was refused: the song
        goes on without a new lookup (a cut-off usual link after its first MB, say)."""
        with self._lock:
            waiting = self._spares.pop(vid, None)
        if waiting is None:
            return None
        try:
            spare = waiting.result(timeout=60)
        except Exception:
            return None
        if spare is None or (refused and spare.client == refused.client) or spare.expires_at - _EXPIRY_MARGIN_S < time.time():
            return None
        log.info("stream %s: the %s link looked up alongside takes over", vid, spare.client or "other")
        with self._lock:
            self._streams[vid] = spare
        return spare

    def _resolve(self, vid: str, who: urgency.Urgency, retry: bool = False) -> StreamInfo:
        self._bot_check.check(who.level, retry)
        tokens = bool(self._pot_url or pot.available())
        stand_in = self._cut_off.active()
        if stand_in:
            first, other = (_CUT_OFF_PO_TOKEN_CLIENTS if tokens else _CUT_OFF_CLIENTS), _USUAL_CLIENTS
        else:
            first, other = None, (_CUT_OFF_PO_TOKEN_CLIENTS if tokens else _CUT_OFF_CLIENTS)
        try:
            # The TV player can't play it (or can't here: no JavaScript engine): the usual
            # player's link at least plays its first minute.
            stream = self._race(vid, self._opts(tokens, first), self._opts(tokens, other), who, fallback=stand_in)
        except yt_dlp.utils.DownloadError as e:
            if _is_bot_check(e):
                until = self._bot_check.seen(who.level)
                minutes = max(1, round((until - time.time()) / 60))
                log.warning("stream %s: YouTube's bot check: no %slookups for %d min", vid,
                            "background " if who.level >= urgency.BACKGROUND else "", minutes)
                raise Blocked(f"{_BOT_CHECK} Try again in {minutes} min.", retry_at=until) from e
            update.lookup_failed()
            raise Unavailable(_clean_error(str(e))) from e
        except Unavailable:
            raise
        except Exception:
            update.lookup_failed()
            raise
        with self._lock:
            self._streams[vid] = stream
        return stream

    def _opts(self, tokens: bool, clients: dict | None) -> dict:
        """yt-dlp's options for a lookup, with [clients] as its players (None: the usual order)."""
        opts = dict(self._ydl_opts)
        if tokens:
            opts["extractor_args"] = dict(opts.get("extractor_args") or {}, youtube={**_PLAYER_SKIP, **_PO_TOKEN_ARGS})
        if clients:
            youtube = (opts.get("extractor_args") or {}).get("youtube") or {}
            opts["extractor_args"] = dict(opts.get("extractor_args") or {}, youtube={**youtube, **clients})
        return opts

    def _race(self, vid: str, first: dict, other: dict, who: urgency.Urgency, fallback: bool) -> StreamInfo:
        """Looks [vid] up with [first]; when someone waits for it and it has no link after
        _RACE_AFTER_S, with [other] at the same time, and the first link wins. [fallback]: also
        [other] when [first] fails. Raises the bot check if either saw it and none had a link,
        else [first]'s error."""
        results: queue.Queue = queue.Queue()

        def start(opts: dict, name: str) -> None:
            def work():
                urgency.current.set(who)
                try:
                    results.put((name, self._lookup(vid, opts), None))
                except BaseException as e:
                    results.put((name, None, e))
            threading.Thread(target=work, name=f"lookup {vid} {name}", daemon=True).start()

        start(first, "first")
        running, other_started = 1, False
        race_at = time.monotonic() + _RACE_AFTER_S
        errors: dict[str, BaseException] = {}
        while True:
            now = time.monotonic()
            if not other_started and now >= race_at and who.level <= urgency.LOOKING:
                log.info("stream %s: no link after %.0f s, asking the other player too", vid, now - race_at + _RACE_AFTER_S)
                start(other, "other")
                running, other_started = running + 1, True
            # Until the race starts, looked at again and again: the lookup can become urgent.
            wait = None if other_started else (0.5 if now >= race_at else race_at - now)
            try:
                name, stream, error = results.get(timeout=wait)
            except queue.Empty:
                continue
            running -= 1
            if stream is not None:
                if running:
                    self._keep_spare(vid, results)
                if errors:
                    log.info("stream %s: the %s player's link plays (the other failed: %s)", vid, name, next(iter(errors.values())))
                return stream
            errors[name] = error
            if name == "first" and fallback and not other_started and not _is_bot_check(error):
                log.warning("stream %s: the TV player failed, the usual player after all", vid)
                start(other, "other")
                running, other_started = running + 1, True
            if not running:
                raise next((e for e in errors.values() if _is_bot_check(e)), errors.get("first") or errors["other"])

    def _keep_spare(self, vid: str, results: queue.Queue) -> None:
        """The losing lookup goes on; its link is kept for _take_spare."""
        waiting: Future = Future()

        def wait():
            try:
                _, stream, _ = results.get(timeout=120)
            except queue.Empty:
                stream = None
            waiting.set_result(stream)

        threading.Thread(target=wait, name=f"spare {vid}", daemon=True).start()
        with self._lock:
            self._spares[vid] = waiting
            while len(self._spares) > 50:
                del self._spares[next(iter(self._spares))]

    def _lookup(self, vid: str, opts: dict) -> StreamInfo:
        """One yt-dlp lookup with [opts], and its ad wait."""
        steps = _YdlLog(vid)
        opts = dict(opts, logger=steps)
        started = time.monotonic()
        try:
            with self._ydls.get(opts) as ydl:
                info = ydl.extract_info(f"https://music.youtube.com/watch?v={vid}", download=False)
        except yt_dlp.utils.DownloadError as e:
            log.warning("stream %s: yt-dlp failed after %.1f s: %s\n%s", vid, time.monotonic() - started, e, steps.text())
            raise
        except Exception:
            log.exception("stream %s: yt-dlp crashed after %.1f s\n%s", vid, time.monotonic() - started, steps.text())
            raise
        update.lookup_ok()

        url = info["url"]
        query = urllib.parse.parse_qs(urllib.parse.urlparse(url).query)
        # A link that comes with an ad works once the ad would be over (in a race, the other
        # player's link may come first).
        if (wait := (info.get("available_at") or 0) - time.time()) > 0:
            if wait > _MAX_AD_WAIT_S:
                raise Unavailable(f"YouTube wants an ad of {round(wait)} s first")
            log.info("stream %s: waiting %.0f s for YouTube's link (it comes with an ad)", vid, wait)
            time.sleep(wait)
        expires = query.get("expire", [None])[0]
        stream = StreamInfo(
            url=url,
            expires_at=float(expires) if expires else time.time() + 3600,
            mime_type="audio/mp4" if info.get("ext") == "m4a" else f"audio/{info.get('ext', 'webm')}",
            bitrate=info.get("abr"),
            duration_ms=_exact_length(query, info),
            http_headers=dict(info.get("http_headers") or {}),
            client=query.get("c", [""])[0].lower(),
        )
        took = time.monotonic() - started
        log.info(
            "stream %s: resolved in %.1f s, format %s (%s, %s kbps, %s), host %s, expires in %d min%s",
            vid, took, info.get("format_id"), info.get("ext"),
            round(info["abr"]) if info.get("abr") else "?", stream.client or "?",
            urllib.parse.urlparse(url).hostname,
            (stream.expires_at - time.time()) // 60, f"\n{steps.text()}" if took > _SLOW_RESOLVE_S else "",
        )
        return stream

    def forget_stream(self, song_id: str) -> None:
        """Drops a cached stream URL that stopped working, so the next lookup resolves it again."""
        with self._lock:
            self._streams.pop(video_id(song_id), None)


class _YdlPool:
    """yt-dlp, kept between lookups: a new one starts over (YouTube's player code, its own
    settings), which makes each song ~0.5 s slower to look up on a phone. One lookup per
    instance at a time; an instance is dropped after a failure, and renewed after a while."""

    _MAX_AGE_S = 30 * 60
    _MAX_IDLE = 4

    def __init__(self):
        self._lock = threading.Lock()
        self._idle: list[tuple[str, float, yt_dlp.YoutubeDL]] = []

    @contextlib.contextmanager
    def get(self, opts: dict):
        """An instance for [opts] (its logger is this lookup's)."""
        key = repr(sorted((k, repr(v)) for k, v in opts.items() if k != "logger"))
        now = time.monotonic()
        found = None
        with self._lock:
            for i, (k, at, ydl) in enumerate(self._idle):
                if k == key and now - at < self._MAX_AGE_S:
                    found = self._idle.pop(i)
                    break
        key, at, ydl = found or (key, now, yt_dlp.YoutubeDL(opts))
        ydl.params["logger"] = opts.get("logger")
        try:
            yield ydl
        except BaseException:
            ydl.close()
            raise
        with self._lock:
            if now - at < self._MAX_AGE_S and len(self._idle) < self._MAX_IDLE:
                self._idle.append((key, at, ydl))
                return
        ydl.close()


_REPEAT_WARNING_S = 3600
_warned: dict[str, float] = {}
_warned_lock = threading.Lock()


class _YdlLog:
    """yt-dlp's logger for one lookup: warnings go to the log right away; its steps are kept,
    and only logged when the lookup fails or is slow (they'd fill the log otherwise)."""

    _MAX_STEPS = 60

    def __init__(self, vid: str):
        self._vid = vid
        self._steps: list[str] = []
        self._started = time.monotonic()

    def _keep(self, message: str) -> None:
        if len(self._steps) < self._MAX_STEPS:
            self._steps.append(f"  +{time.monotonic() - self._started:5.1f}s {message}")

    def debug(self, message: str) -> None:
        self._keep(message)

    def info(self, message: str) -> None:
        self._keep(message)

    def warning(self, message: str) -> None:
        self._keep(f"WARNING: {message}")
        # The same warning comes with every lookup (like the missing JavaScript runtime): once an hour is enough.
        key = message.replace(self._vid, "<id>")
        now = time.monotonic()
        with _warned_lock:
            if now - _warned.get(key, -_REPEAT_WARNING_S) < _REPEAT_WARNING_S:
                return
            _warned[key] = now
        log.warning("stream %s: yt-dlp: %s", self._vid, message)

    def error(self, message: str) -> None:
        # The DownloadError that follows is logged with all steps.
        self._keep(message)

    def text(self) -> str:
        return "\n".join(self._steps) or "  (yt-dlp said nothing)"


def _version(package: str) -> str:
    try:
        from importlib.metadata import version
        return version(package)
    except Exception:
        return "?"


# Playlists in parts: ytmusicapi loads the parts after the first itself (get_playlist's
# limit), and doesn't say how to ask for the next one. With limit 0 it stops after the first
# part, and this keeps that part's token (per thread). If a new ytmusicapi works differently,
# they're loaded whole, as before.
_first_part = threading.local()
_load_parts = getattr(ytmusicapi.mixins.playlists, "get_continuations_2025", None)


def _first_part_of(ytm: YTMusic, playlist_id: str) -> tuple[dict, str | None]:
    """A playlist with only its first part of songs, and the token for the next part (None: no more).

    ytmusicapi's own limit doesn't count the first part: limit=20 loads a second part anyway.
    Only with [_first_part_only].
    """
    _first_part.token = None
    p = ytm.get_playlist(playlist_id, limit=0)
    return p, _first_part.token


def _first_part_then_token(results, limit, request_func, parse_func):
    if limit == 0:
        _first_part.token = get_continuation_token(results.get("contents") or [])
        return []
    return _load_parts(results, limit, request_func, parse_func)


_first_part_only = _load_parts is not None
if _first_part_only:
    ytmusicapi.mixins.playlists.get_continuations_2025 = _first_part_then_token


# This module loaded again (update.py, tests): ytmusicapi's own, not the one below around itself.
_parse_search_result = getattr(ytmusicapi.parsers.search.parse_search_result, "original", ytmusicapi.parsers.search.parse_search_result)


def _with_playlist_detail(data, result_type, *args, **kwargs):
    """ytmusicapi's parse_search_result, keeping a playlist's views (parse.playlist_detail)."""
    result = _parse_search_result(data, result_type, *args, **kwargs)
    if result.get("resultType") == "playlist":
        result.update(parse.playlist_detail(data, mixed=not result_type))
    return result


_with_playlist_detail.original = _parse_search_result
ytmusicapi.parsers.search.parse_search_result = _with_playlist_detail


def _with_straplines(rows: list) -> list:
    """ytmusicapi's parse_mixed_content, keeping each row's strapline: the small line YouTube Music
    shows above a row's title ("Similar to" over "Dr. Peacock", "More from" over an artist)."""
    out = []
    for row in rows:
        parsed = _parse_mixed_content([row])
        strap = nav(row, ["musicCarouselShelfRenderer", "header", "musicCarouselShelfBasicHeaderRenderer", "strapline", "runs"], True)
        for section in parsed:
            if strap:
                section["strapline"] = "".join(r.get("text", "") for r in strap)
        out.extend(parsed)
    return out


# This file can load twice in one process (update.py falls back to the bundled yt-dlp): take
# ytmusicapi's own function, not the wrapper from the first time.
_parse_mixed_content = ytmusicapi.mixins.browsing.parse_mixed_content
_parse_mixed_content = getattr(_parse_mixed_content, "_ytmp_original", _parse_mixed_content)
_with_straplines._ytmp_original = _parse_mixed_content
ytmusicapi.mixins.browsing.parse_mixed_content = _with_straplines


def _playable_rows(results: list) -> list:
    """ytmusicapi's parse_watch_playlist, leaving out the rows without a song in them: YouTube
    sometimes puts a few in a radio (seen: 5 of 50, Dec 2026), and ytmusicapi then failed the
    whole radio on the first one (KeyError 'videoId')."""
    def playable(row: dict) -> bool:
        if "playlistPanelVideoWrapperRenderer" in row:
            row = row["playlistPanelVideoWrapperRenderer"].get("primaryRenderer") or {}
        panel = row.get("playlistPanelVideoRenderer")
        return panel is None or "unplayableText" in panel or bool(panel.get("videoId"))
    return _parse_watch_playlist([row for row in results if not isinstance(row, dict) or playable(row)])


_parse_watch_playlist = ytmusicapi.mixins.watch.parse_watch_playlist
_parse_watch_playlist = getattr(_parse_watch_playlist, "_ytmp_original", _parse_watch_playlist)
_playable_rows._ytmp_original = _parse_watch_playlist
ytmusicapi.mixins.watch.parse_watch_playlist = _playable_rows


def _account(user: YTMusic) -> dict:
    try:
        info = user.get_account_info()
    except requests.RequestException:
        raise  # offline: that says nothing about the sign-in
    except Exception as e:  # expired or signed out: YouTube answers without an account
        raise NotSignedIn(f"Not signed in to YouTube Music ({e})") from e
    return {"name": info.get("accountName") or "", "handle": info.get("channelHandle"), "photoUrl": info.get("accountPhotoUrl")}


# Fetch YouTube audio in pieces with an explicit range: requests without one (or with a huge
# one) are throttled. The first piece is 1 MB (about a minute of music, there quickly, and
# what YouTube still serves when it stops a link after its first MB); the rest 10 MB, what
# yt-dlp asks for. 1 MB pieces all the way took 10x the requests, each waiting for its first
# byte: a 4 MB song came in 1.4 s instead of 1.0 s, a 40 MB episode in 14.5 s instead of 9.1 s
# (measured against a local server with a 150 ms wait per request at 5 MB/s).
CHUNK_SIZE = 1024 * 1024
LATER_CHUNK_SIZE = 10 * 1024 * 1024
_OPEN_END = 1 << 62


def parse_range(header: str | None) -> tuple[int, int]:
    """'bytes=100-' -> (100, open end); no header -> the whole file. Suffix ranges aren't supported."""
    match = re.fullmatch(r"bytes=(\d+)-(\d*)", (header or "").strip())
    if not match:
        return 0, _OPEN_END
    return int(match.group(1)), int(match.group(2)) if match.group(2) else _OPEN_END


def total_size(content_range: str | None) -> int | None:
    """'bytes 0-1023/5000' -> 5000."""
    match = re.search(r"/(\d+)$", content_range or "")
    return int(match.group(1)) if match else None


class _BotCheck:
    """Until when lookups are paused after YouTube's bot check, for playback and for background
    work (see _BOT_CHECK_PAUSE_S); shared by a core's signed-in views."""

    def __init__(self):
        self._lock = threading.Lock()
        self._until = 0.0
        self._background_until = 0.0

    def check(self, level: int = urgency.NOW, retry: bool = False) -> None:
        """Raises Blocked while lookups of [level] are paused. [retry]: someone asked to try
        now, which playback may (background work waits for playback's pause too)."""
        with self._lock:
            if level >= urgency.BACKGROUND:
                until = max(self._until, self._background_until)
            else:
                until = 0.0 if retry else self._until
        if (left := until - time.time()) > 0:
            raise Blocked(f"{_BOT_CHECK} Try again in {max(1, round(left / 60))} min.", retry_at=until)

    def seen(self, level: int = urgency.NOW) -> float:
        """Pauses lookups; returns until when lookups of [level] are paused."""
        now = time.time()
        with self._lock:
            self._background_until = now + _BACKGROUND_BOT_CHECK_PAUSE_S
            if level >= urgency.BACKGROUND:
                return self._background_until
            self._until = now + _BOT_CHECK_PAUSE_S
            return self._until


def _is_bot_check(e: BaseException) -> bool:
    return isinstance(e, yt_dlp.utils.DownloadError) and "confirm you" in str(e) and "not a bot" in str(e)


class _CutOff:
    """Until when the usual player's links count as cut off (see _CUT_OFF_PAUSE_S); shared by
    a core's signed-in views."""

    def __init__(self):
        self._lock = threading.Lock()
        self._until = 0.0

    def seen(self) -> bool:
        """Turns the usual player off for a while; whether it was on."""
        with self._lock:
            was_on = self._until <= time.time()
            self._until = time.time() + _CUT_OFF_PAUSE_S
        return was_on

    def active(self) -> bool:
        with self._lock:
            return self._until > time.time()


def _exact_length(query: dict, info: dict) -> int | None:
    """The audio's length in ms: exact from the link (its `dur`, e.g. 2103.426), else yt-dlp's
    whole seconds, which can be shorter than the audio (the room then ended an episode up to
    a second early)."""
    try:
        exact = float(query.get("dur", [""])[0])
        if exact > 0:
            return round(exact * 1000)
    except ValueError:
        pass
    return int(info["duration"] * 1000) if info.get("duration") else None


def _clean_error(message: str) -> str:
    return re.sub(r"^ERROR: (\[[^\]]+\] )?([\w-]+: )?", "", message).strip()


def _header_of(response: dict) -> dict:
    """The page's header, whatever its renderer is called (the first *HeaderRenderer in it)."""
    def find(node, depth=0):
        if depth > 6:
            return None
        if isinstance(node, dict):
            for key, value in node.items():
                if key.endswith("HeaderRenderer") and isinstance(value, dict):
                    return value
            for value in node.values():
                if (found := find(value, depth + 1)) is not None:
                    return found
        elif isinstance(node, list):
            for value in node:
                if (found := find(value, depth + 1)) is not None:
                    return found
        return None
    return find(response.get("header") or {}) or find(response) or {}


def _first_thumbnails(node, depth=0) -> list:
    if depth > 8:
        return []
    if isinstance(node, dict):
        if isinstance(node.get("thumbnails"), list) and node["thumbnails"]:
            return node["thumbnails"]
        values = node.values()
    elif isinstance(node, list):
        values = node
    else:
        return []
    for value in values:
        if found := _first_thumbnails(value, depth + 1):
            return found
    return []


def _artist_any_header(ytm: YTMusic, artist_id: str) -> dict | None:
    """An artist page like YTMusic.get_artist gives it (name, thumbnails, songs, albums, singles), from any header."""
    response = ytm._send_request("browse", {"browseId": artist_id.removeprefix("MPLA")})
    results = nav(response, SINGLE_COLUMN_TAB + SECTION_LIST, True) or nav(response, [*TWO_COLUMN_RENDERER, *TAB_CONTENT, *SECTION_LIST], True)
    if not results:
        return None
    # Sections ytmusicapi can't read are left out: a carousel without a title, like the
    # "Watch the new music video" one some artists have on top.
    results = [r for r in results if not (isinstance(r, dict) and "header" not in r.get("musicCarouselShelfRenderer", {"header": 1}))]
    header = _header_of(response)
    artist: dict = {
        "name": "".join(r.get("text", "") for r in (header.get("title") or {}).get("runs") or []),
        "thumbnails": _first_thumbnails(header.get("thumbnail") or header.get("foregroundThumbnail") or header),
        "description": None,
        "songs": {"browseId": None},
    }
    shelf = next((r["musicShelfRenderer"] for r in results if isinstance(r, dict) and "musicShelfRenderer" in r), None)
    if shelf:
        if "navigationEndpoint" in (nav(shelf, TITLE, True) or {}):
            artist["songs"]["browseId"] = nav(shelf, TITLE + NAVIGATION_BROWSE_ID, True)
        artist["songs"]["results"] = parse_playlist_items(shelf.get("contents") or [])
    artist.update(ytm.parser.parse_channel_contents(results))
    return artist


def _search_without_titles(ytm: YTMusic) -> None:
    """Makes [ytm]'s searches independent of the page's language.

    ytmusicapi reads a search page by its shelves' titles, which are in the page's language:
    a filtered search keeps a shelf only when its title contains the English filter name
    ("song"; 1.12.4 translates it, which misses Hindi's गाने), and the top result's label is
    the only thing that says it is one. So before ytmusicapi reads it, the first shelf of a
    filtered search (the one asked for; later ones are YouTube's padding) loses its title, and
    the top result's label becomes parse.TOP_RESULT, whatever language the page is in.
    """
    send = ytm._send_request

    def search(endpoint, body, *args, **kwargs):
        response = send(endpoint, body, *args, **kwargs)
        # A continuation (more of a shelf) has no titles; only the first page does.
        if endpoint != "search" or args or kwargs or not isinstance(response, dict):
            return response
        _spelling.corrected = _did_you_mean(response)
        return _untitled(response, filtered=bool(body.get("params")))

    ytm._send_request = search


# What YTM's last search on this thread suggested instead ("Did you mean"), set by the hook above.
_spelling = threading.local()


def _spelled_search(ytm: YTMusic, query: str, **kwargs) -> tuple[list[dict], str | None]:
    """ytm.search, and the spelling YTM suggests instead if it says "Did you mean" (else None)."""
    _spelling.corrected = None
    results = ytm.search(query, **kwargs)
    corrected = getattr(_spelling, "corrected", None)
    return results, corrected if corrected and corrected.strip().lower() != query.strip().lower() else None


def _did_you_mean(response) -> str | None:
    """The corrected search in a search page's "Did you mean: …" (didYouMeanRenderer), wherever
    on the page it is (signed in, pages are laid out differently)."""
    if isinstance(response, dict):
        renderer = response.get("didYouMeanRenderer")
        if isinstance(renderer, dict):
            query = nav(renderer, ["correctedQueryEndpoint", "searchEndpoint", "query"], True)
            if not query:
                query = "".join(r.get("text", "") for r in nav(renderer, ["correctedQuery", "runs"], True) or [])
            return query or None
        children = response.values()
    elif isinstance(response, list):
        children = response
    else:
        return None
    for child in children:
        if isinstance(child, (dict, list)) and (query := _did_you_mean(child)):
            return query
    return None


def _untitled(response: dict, filtered: bool) -> dict:
    """A copy of a search page with the titles ytmusicapi depends on taken care of (keep.py
    keeps the page as YouTube sent it)."""
    response = copy.deepcopy(response)
    for tab in nav(response, ["contents", "tabbedSearchResultsRenderer", "tabs"], True) or []:
        sections = nav(tab, ["tabRenderer", "content", "sectionListRenderer", "contents"], True) or []
        first_shelf = True
        for section in sections:
            card = section.get("musicCardShelfRenderer") if isinstance(section, dict) else None
            runs = nav(card or {}, ["header", "musicCardShelfHeaderBasicRenderer", "title", "runs"], True)
            if runs:
                card["header"]["musicCardShelfHeaderBasicRenderer"]["title"]["runs"] = [{"text": parse.TOP_RESULT}]
            shelf = section.get("musicShelfRenderer") if isinstance(section, dict) else None
            if shelf is not None and filtered and first_shelf:
                shelf.pop("title", None)
                first_shelf = False
    return response


def _keeping(what: str, method):
    """[method] of YtmCore, keeping YouTube's pages when they couldn't be read ([keep])."""

    @functools.wraps(method)
    def call(self, *args, **kwargs):
        keep.start()
        try:
            return method(self, *args, **kwargs)
        except Exception as e:
            if keep.unreadable(e):
                keep.save(what, str(args[0]) if args else "", e)
            raise

    return call


for _name in ("search", "radio", "song", "artist", "album", "playlist", "podcast", "new_episodes", "lyrics", "history", "own_playlists", "home", "library"):
    setattr(YtmCore, _name, _keeping(_name, getattr(YtmCore, _name)))
