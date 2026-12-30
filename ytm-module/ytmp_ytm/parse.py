"""Turning what YouTube Music answers (ytmusicapi's results) into YTMP's songs, pages and cards.

Plain functions without YouTube or HTTP, used by core.py. See docs/implementation/sources/module-api.md.
"""

from __future__ import annotations

import re
import unicodedata

MODULE_ID = "ytm"

_LARGE_ART = 544


SECTION_TITLES = {
    "songs": "Songs",
    "videos": "Videos",
    "albums": "Albums",
    "artists": "Artists",
    "community_playlists": "Community playlists",
    "featured_playlists": "Featured playlists",
    "podcasts": "Podcasts",
    "episodes": "Episodes",
}


# How many of each kind the "all" search shows; the section's chip shows more.
ALL_LIMITS = {
    "songs": 4, "videos": 4, "albums": 6, "artists": 6, "community_playlists": 6, "featured_playlists": 6,
    "podcasts": 6, "episodes": 4,
}


# YouTube Music's own playlists are "featured"; everyone else's are "community".
_YTM_AUTHOR = "YouTube Music"


def item_key(item: dict) -> tuple:
    """What tells a SearchItem from the others in a list: its kind and ID."""
    if item.get("kind") == "song":
        return ("song", item["song"]["id"])
    if item.get("kind") == "album":
        return ("album", item["album"]["id"])
    return (item.get("kind"), item.get("id"))


def once(items: list, key=lambda x: x["id"]) -> list:
    """[items] with each one once, the first time it's there.

    YouTube Music often lists something twice (a playlist in your library, an album in search,
    a card on Home, the song a radio starts with), and a list in the app showing something twice
    by its ID stops the page. Playlists, albums and your history are left as they are: a song can
    be in those twice.
    """
    seen = set()
    out = []
    for item in items:
        k = key(item)
        if k not in seen:
            seen.add(k)
            out.append(item)
    return out


def song_from_search(r: dict) -> dict | None:
    vid = r.get("videoId")
    if not vid:
        return None
    album = r.get("album")
    return {
        "id": f"{MODULE_ID}:{vid}",
        "title": r.get("title") or "",
        "artists": [{"id": a.get("id"), "name": a.get("name", "")} for a in r.get("artists") or []],
        "album": {"id": album.get("id"), "name": album.get("name", "")} if album else None,
        "durationMs": int((r.get("duration_seconds") or 0) * 1000),
        "thumbnails": thumbnails(r.get("thumbnails") or []),
        "explicit": bool(r.get("isExplicit")),
    }


def search_item(r: dict) -> dict | None:
    """One search result as a SearchItem (protocol/Catalog.kt), or None for kinds we don't show."""
    kind = r.get("resultType")
    if kind in ("song", "video"):
        song = song_from_search(r)
        return {"kind": "song", "song": song, "video": kind == "video"} if song else None
    if kind == "episode":
        podcast = r.get("podcast") or {}
        ref = {"id": podcast["id"], "name": podcast.get("name", "")} if podcast.get("id") else None
        song = episode_song(r, ref)
        return {"kind": "song", "song": song, "video": False} if song else None
    if kind == "podcast" and r.get("browseId"):
        return {
            "kind": "podcast",
            "id": r["browseId"],
            "title": r.get("title") or "",
            "author": author_name(r.get("author")) or (r.get("artists") or [{}])[0].get("name"),
            "thumbnails": thumbnails(r.get("thumbnails") or []),
        }
    if kind == "album" and r.get("browseId"):
        return {
            "kind": "album",
            "album": album_summary(r, "Album"),
            "artists": [{"id": a.get("id"), "name": a.get("name", "")} for a in r.get("artists") or []],
        }
    if kind == "artist":
        # An artist as the top result has its name and ID in "artists" instead.
        ref = next(iter(r.get("artists") or []), {})
        artist_id = r.get("browseId") or ref.get("id")
        if not artist_id:
            return None
        return {
            "kind": "artist",
            "id": artist_id,
            "name": r.get("artist") or ref.get("name") or "",
            "thumbnails": thumbnails(r.get("thumbnails") or []),
        }
    # A playlist as the top result has only its playlistId.
    if kind == "playlist" and (playlist_id := r.get("browseId") or r.get("playlistId")):
        count = r.get("itemCount")
        return {
            "kind": "playlist",
            "id": playlist_id,
            "title": r.get("title") or "",
            "author": author_name(r.get("author")),
            "itemCount": int(count) if isinstance(count, (int, str)) and str(count).isdigit() else None,
            "views": r.get("views"),
            "thumbnails": thumbnails(r.get("thumbnails") or []),
        }
    return None  # profiles, …


def playlist_detail(row: dict, mixed: bool) -> dict:
    """What a playlist's row in a search says after its author, which ytmusicapi drops or only reads
    in English: {"itemCount": 50} for YouTube Music's own ("50 songs"), {"views": "1.8K views"}
    (as written, in the page's language) for everyone else's. {} when it says neither.
    [mixed]: from the search for everything, where "Playlist • " comes first."""
    columns = row.get("flexColumns") or []
    if len(columns) < 2:
        return {}
    runs = ((columns[1].get("musicResponsiveListItemFlexColumnRenderer") or {}).get("text") or {}).get("runs") or []
    # author • detail; without either, an author like "50 Cent" could pass for the detail.
    if len(runs) != (5 if mixed else 3):
        return {}
    text = runs[-1].get("text") or ""
    if not text[:1].isdigit():
        return {}
    playlist_id = ((row.get("navigationEndpoint") or {}).get("browseEndpoint") or {}).get("browseId") or ""
    if playlist_id.removeprefix("VL").startswith("RDCLAK"):
        return {"itemCount": int(re.sub(r"\D", "", text))}
    return {"views": text}


def home_item(c: dict) -> dict | None:
    """One item of a home section as a SearchItem: songs and videos lack a length (the stream has it).

    None for what it can't show, also a None item: ytmusicapi's place for a card it doesn't know."""
    if not isinstance(c, dict):
        return None
    if c.get("videoId"):
        song = song_from_search(c)
        return {"kind": "song", "song": song, "video": c.get("videoType") != "MUSIC_VIDEO_TYPE_ATV"} if song else None
    browse_id = c.get("browseId") or ""
    if browse_id.startswith("MPRE"):
        return {
            "kind": "album",
            "album": album_summary(c, c.get("type") or "Album"),
            "artists": [{"id": a.get("id"), "name": a.get("name", "")} for a in c.get("artists") or []],
        }
    if browse_id.startswith("MPSP"):
        return {"kind": "podcast", "id": browse_id, "title": c.get("title") or "", "author": None, "thumbnails": thumbnails(c.get("thumbnails") or [])}
    if browse_id.startswith("UC"):
        return {"kind": "artist", "id": browse_id, "name": c.get("title") or "", "thumbnails": thumbnails(c.get("thumbnails") or [])}
    if c.get("playlistId"):
        return {
            "kind": "playlist",
            "id": c["playlistId"],
            "title": c.get("title") or "",
            # e.g. "Alicia Keys, Ed Sheeran, Lewis Capaldi"
            "author": c.get("description"),
            "itemCount": None,
            "thumbnails": thumbnails(c.get("thumbnails") or []),
        }
    return None


def playlist_songs(tracks: list[dict], places: bool) -> dict:
    """A playlist's songs, and with [places] each one's place in it (your own: for removing and moving it)."""
    pairs = [(t, s) for t in tracks if (s := song_from_search(t))]
    return {"songs": [s for _, s in pairs], "itemIds": [t.get("setVideoId") or "" for t, _ in pairs] if places else []}


def channel_playlist(p: dict) -> dict | None:
    """A playlist on an artist's or channel's page as a SearchItem.Playlist, or None without an ID."""
    playlist_id = p.get("playlistId") or (p.get("browseId") or "").removeprefix("VL")
    if not playlist_id:
        return None
    return {
        "kind": "playlist",
        "id": playlist_id,
        "title": p.get("title") or "",
        "author": None,
        "itemCount": None,
        "thumbnails": thumbnails(p.get("thumbnails") or []),
    }


def library_playlist(p: dict) -> dict | None:
    if not p.get("playlistId"):
        return None
    count = p.get("count")
    return {
        "kind": "playlist",
        "id": p["playlistId"],
        "title": p.get("title") or "",
        "author": p.get("description") or None,
        "itemCount": int(count.replace(",", "")) if isinstance(count, str) and count.replace(",", "").isdigit() else None,
        "thumbnails": thumbnails(p.get("thumbnails") or []),
    }


def library_podcast(p: dict) -> dict | None:
    """A podcast in the library; "New episodes" (an automatic playlist) is a playlist."""
    browse_id = p.get("browseId") or ""
    channel = (p.get("channel") or {}).get("name")
    if browse_id.startswith("MPSP"):
        return {"kind": "podcast", "id": browse_id, "title": p.get("title") or "", "author": channel, "thumbnails": thumbnails(p.get("thumbnails") or [])}
    if p.get("podcastId"):
        return {"kind": "playlist", "id": p["podcastId"], "title": p.get("title") or "", "author": channel, "itemCount": None, "thumbnails": thumbnails(p.get("thumbnails") or [])}
    return None


# The top result's label in a search: core._search_without_titles sets it, whatever the page's language.
TOP_RESULT = "Top result"


def author_name(author) -> str | None:
    """An author as text: ytmusicapi gives it as text, or (a top result) as a list of {name, id}."""
    if isinstance(author, list):
        return ", ".join(a.get("name") or "" for a in author if isinstance(a, dict)) or None
    return author if isinstance(author, str) and author else None


def search_type(r: dict) -> str | None:
    """Which search type (chip) a result of the "all" search belongs to."""
    kind = r.get("resultType")
    if kind == "playlist":
        return "featured_playlists" if author_name(r.get("author")) == _YTM_AUTHOR else "community_playlists"
    return {
        "song": "songs", "video": "videos", "album": "albums", "artist": "artists", "podcast": "podcasts", "episode": "episodes",
    }.get(kind)


_BRACKETS = re.compile(r"\([^)]*\)|\[[^]]*]")
_FEATURING = re.compile(r"\s(feat\.?|ft\.?|featuring)\s.*$")
_OTHER = re.compile(r"[^\w]+|_")
# Words that make a video another version than the song of the same name.
_VERSIONS = re.compile(r"\b(live|remix|acoustic|cover|instrumental|karaoke|slowed|sped up|reverb|unplugged|session|demo)\b")


def plain(text: str) -> str:
    """Lowercase, without accents, brackets ("(Official Video)") and "feat." parts, like core's SongMatch."""
    text = "".join(c for c in unicodedata.normalize("NFD", text.lower()) if not unicodedata.combining(c))
    return " ".join(_OTHER.sub(" ", _FEATURING.sub("", _BRACKETS.sub(" ", text))).split())


_REMASTER = re.compile(r"\b(\d{4} )?remaster(ed)?( \d{4})?( version)?\b")


def _bare(title: str) -> str:
    """A plain() title without spaces and "remaster": what two names of one recording share."""
    return _REMASTER.sub("", title).replace(" ", "")


def song_of_video(video: dict, songs: list[dict]) -> dict | None:
    """The song (from the songs search) that [video] is the video of, if it's there.

    YTM often makes a music video the top result where YTM's own app would show the song; the
    song is what people want to queue (no talking intro, the album's art). Same title (also
    "Artist - Title") and the song's main artist among the video's artists or in its title,
    "ArtistVEVO" too, and not another version (live, remix, cover, …) the song isn't. Unsure
    means the video stays: a wrong song as the top result costs more than a video.
    """
    title = plain(video.get("title") or "")
    if not _bare(title):
        return None
    versions = set(_VERSIONS.findall((video.get("title") or "").lower()))
    by = [plain(a.get("name") or "") for a in video.get("artists") or []]
    found = []
    for s in songs:
        if s.get("resultType") != "song" or not s.get("videoId"):
            continue
        song_title = plain(s.get("title") or "")
        artist = plain(((s.get("artists") or [{}])[0]).get("name") or "")
        if not song_title or not artist:
            continue
        # Spaces and "remaster" don't count: the video "Funky Town" is the song "Funkytown", and
        # "Stairway To Heaven - Remaster (Visualizer)" is "Stairway to Heaven (Remaster)".
        if _bare(title) not in (_bare(song_title), _bare(f"{artist} {song_title}")):
            continue
        if versions - set(_VERSIONS.findall((s.get("title") or "").lower())):
            continue
        if title.startswith(f"{artist} ") or any(artist.replace(" ", "") in name.replace(" ", "") for name in by):
            found.append(s)
    # Of the same song on several albums, the most played: the original (424M plays), not a
    # compilation that happened to come first ("funky town"). Equal or unknown: the first.
    return max(found, key=lambda s: plays(s.get("views")), default=None)


def plays(views) -> int:
    """A search result's play count ("424M", "2.8K", "1.1B", "1,234"); 0 when unknown."""
    m = re.match(r"\s*([\d.,]+)\s*([KMB]?)", str(views or ""), re.IGNORECASE)
    if not m:
        return 0
    number, unit = m.group(1).replace(",", ""), m.group(2).upper()
    try:
        return int(float(number) * {"": 1, "K": 1e3, "M": 1e6, "B": 1e9}[unit])
    except ValueError:
        return 0


def sections_from_all(results: list[dict], songs: list[dict], videos: list[dict]) -> list[dict]:
    """YTM's unfiltered search: the top result, then a few of each kind, in YTM's order.

    [songs] and [videos] (filtered searches) fill in the mixed results' songs (which lack
    durations) and follow them, and replace the mixed results' videos.
    """
    complete = {r["videoId"]: r for r in songs + videos if r.get("videoId")}
    # The mixed results' own songs come first, as in YTM's app: the songs search ranks
    # differently ("funky town": covers, no Lipps Inc.). They get the songs search's complete
    # data when it has them too; else no duration (the player learns it), but not without artists.
    mixed_songs = [
        complete.get(r["videoId"], r) for r in results
        if r.get("category") != TOP_RESULT and r.get("resultType") == "song" and r.get("videoId")
    ]
    songs = [r for r in mixed_songs if r.get("artists")] + songs
    sections: list[dict] = []
    for r in results:
        if r.get("category") == TOP_RESULT:
            r = complete.get(r.get("videoId"), r) if r.get("videoId") else r
            if r.get("resultType") == "video":
                r = song_of_video(r, songs) or r
            if item := search_item(r):
                sections.append({"title": TOP_RESULT, "type": None, "items": [item]})
            break
    by_type: dict[str, list[dict]] = {}
    for r in results:
        if r.get("category") != TOP_RESULT and (t := search_type(r)) and (item := search_item(r)):
            by_type.setdefault(t, []).append(item)
    for t, filtered in (("songs", songs), ("videos", videos)):
        items = [item for r in filtered if (item := search_item(r))]
        if items:
            by_type[t] = items  # keeps its place if the mixed results had it, else goes last
        else:
            by_type.pop(t, None)
    for t, items in by_type.items():  # dicts keep insertion order: the order YTM gave
        sections.append({"title": SECTION_TITLES[t], "type": t, "items": once(items, item_key)[:ALL_LIMITS[t]]})
    return sections


def episode_song(e: dict, podcast: dict | None) -> dict | None:
    """A podcast episode as a Song with "podcast" set. Its length may be rounded; the stream has the exact one."""
    vid = e.get("videoId")
    if not vid:
        return None
    return {
        "id": f"{MODULE_ID}:{vid}",
        "title": e.get("title") or "",
        "artists": [],
        "album": None,
        "durationMs": int((e.get("duration_seconds") or 0) * 1000) or parse_spoken_length(e.get("duration")),
        "thumbnails": thumbnails(e.get("thumbnails") or []),
        "explicit": False,
        "podcast": podcast,
    }


def episode_date(value: str | None) -> str | None:
    """ytmusicapi sometimes puts the view count where the date goes; that's not a date."""
    return None if not value or "view" in value else value


def parse_spoken_length(length: str | None) -> int:
    """'3 hr 36 min', '29 min', '45 sec' -> milliseconds; '4:21' too; 0 if unknown."""
    if not length:
        return 0
    if ":" in length:
        return parse_length(length)
    units = {"hr": 3600, "hour": 3600, "min": 60, "sec": 1}
    seconds = 0
    for amount, unit in re.findall(r"(\d+)\s*(hr|hour|min|sec)", length):
        seconds += int(amount) * units[unit]
    return seconds * 1000


def song_from_watch(t: dict) -> dict | None:
    """A track of a watch playlist (radio) has slightly different fields than a search result."""
    vid = t.get("videoId")
    if not vid:
        return None
    album = t.get("album")
    return {
        "id": f"{MODULE_ID}:{vid}",
        "title": t.get("title") or "",
        "artists": [{"id": a.get("id"), "name": a.get("name", "")} for a in t.get("artists") or []],
        "album": {"id": album.get("id"), "name": album.get("name", "")} if album else None,
        "durationMs": parse_length(t.get("length")),
        "thumbnails": thumbnails(t.get("thumbnail") or t.get("thumbnails") or []),
        "explicit": bool(t.get("isExplicit")),
    }


def album_summary(x: dict, kind: str) -> dict:
    return {
        "id": x["browseId"],
        "title": x.get("title") or "",
        "kind": x.get("type") or kind,
        "year": x.get("year"),
        "thumbnails": thumbnails(x.get("thumbnails") or []),
    }


def parse_length(length: str | None) -> int:
    """'4:21' or '1:02:03' -> milliseconds; 0 if unknown."""
    if not length:
        return 0
    try:
        seconds = 0
        for part in length.split(":"):
            seconds = seconds * 60 + int(part)
        return seconds * 1000
    except ValueError:
        return 0


def thumbnails(thumbs: list[dict]) -> list[dict]:
    out = [{"url": t["url"], "width": t.get("width", 0), "height": t.get("height", 0)} for t in thumbs]
    # YTM only lists small sizes; the same image is available larger by changing the URL.
    # Artist pictures are cropped ("=w120-c-h120-…"), album art isn't ("=w120-h120-…").
    size = r"=w\d+-(c-)?h\d+"
    if thumbs and re.search(size, thumbs[-1]["url"]):
        large = re.sub(size, lambda m: f"=w{_LARGE_ART}-{m.group(1) or ''}h{_LARGE_ART}", thumbs[-1]["url"])
        out.append({"url": large, "width": _LARGE_ART, "height": _LARGE_ART})
    return out


_WEEKDAYS = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"]
_MONTHS = ["january", "february", "march", "april", "may", "june", "july", "august", "september", "october", "november", "december"]


def days_ago(label: str | None, today) -> int | None:
    """About how many days ago a group of YouTube Music's history is ("Today", "Yesterday",
    "Monday", "This week", "Last week", "March", "March 2025"), from [today] (a time.struct_time);
    None when the label is something else (another language, say)."""
    words = (label or "").strip().lower().split()
    if not words:
        return None
    text = " ".join(words)
    if text == "today":
        return 0
    if text == "yesterday":
        return 1
    if text == "this week":
        return min(3, today.tm_wday)
    if text == "last week":
        return today.tm_wday + 4
    if text in _WEEKDAYS:
        return (today.tm_wday - _WEEKDAYS.index(text)) % 7 or 7
    if words[0] in _MONTHS and len(words) <= 2:
        month = _MONTHS.index(words[0]) + 1
        if len(words) == 2:
            if not words[1].isdigit():
                return None
            year = int(words[1])
        else:
            year = today.tm_year if month <= today.tm_mon else today.tm_year - 1
        # The middle of that month, or today when that's earlier.
        months = (today.tm_year - year) * 12 + today.tm_mon - month
        if months < 0:
            return None
        return max(0, months * 30 + today.tm_mday - 15) if months else max(0, today.tm_mday - 15)
    return None
