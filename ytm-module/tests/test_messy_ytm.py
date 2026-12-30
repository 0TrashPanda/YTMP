"""Every page of the module, from YouTube Music's answers as they really come: messy.

The other tests mostly feed tidy answers (each playlist once, every field there). YouTube Music's
aren't: it lists a playlist twice when its pages overlap, leaves out IDs of songs that are no
longer available, sends a card ytmusicapi doesn't know as None, leaves out fields (artists,
album, length, thumbnails), gives the same field as a string one time and a dict the next, and
sometimes a page without the header ytmusicapi expects. A list in the app showing something twice
by its ID stops the whole page ("500 Internal Error"), so each list here must have each thing once.

[MessyYtm] answers like ytmusicapi does, with all of that at once. The pages YouTube really sent
that the module couldn't read are in tests/data (see keep.py), replayed through ytmusicapi itself.
"""

import copy
import json
import pathlib

import pytest

from ytmp_ytm import core

DATA = pathlib.Path(__file__).parent / "data"


def _thumbs(size=120):
    return [{"url": f"https://lh3.googleusercontent.com/x=w{size}-h{size}-l90-rj", "width": size, "height": size}]


def _artist(name, artist_id="UCartist0000000000000000"):
    return {"name": name, "id": artist_id}


def _song(vid, title="Song", **extra):
    """A song as search, history and playlists give it, with everything there."""
    return {
        "videoId": vid, "title": title, "artists": [_artist("Artist")], "album": {"name": "Album", "id": "MPREb_album"},
        "duration": "3:21", "duration_seconds": 201, "thumbnails": _thumbs(), "isExplicit": False, **extra,
    }


# The odd songs YouTube Music sends, each one way it can be incomplete.
_ODD_SONGS = [
    _song("aaaaaaaaaaa", "Complete"),
    _song("bbbbbbbbbbb", None),  # no title
    {**_song("ccccccccccc", "No artists"), "artists": None},
    {**_song("ddddddddddd", "Various artists"), "artists": [{"name": "Various Artists", "id": None}]},
    {**_song("eeeeeeeeeee", "No album"), "album": None},
    {**_song("fffffffffff", "No length"), "duration": None, "duration_seconds": None},
    {k: v for k, v in _song("ggggggggggg", "No thumbnails").items() if k != "thumbnails"},
    {**_song(None, "No longer available"), "isAvailable": False},  # no videoId
]


class MessyYtm:
    """A YTMusic (signed in) whose every answer has what YouTube Music really sends now and then."""

    def __init__(self):
        self.calls = []

    # --- your library ---

    def get_library_playlists(self, limit=None):
        mine = {"playlistId": "PLmine", "title": "Mine", "thumbnails": _thumbs(), "count": "1,234", "description": "You", "owned": True}
        return [
            {"playlistId": "LM", "title": "Liked Music", "thumbnails": _thumbs(), "count": None, "owned": False},
            mine,
            {"playlistId": "PLtheirs", "title": None, "thumbnails": [], "count": "12", "owned": False},
            {"title": "Without an ID", "owned": True},
            {"playlistId": "SE", "title": "Episodes for later", "owned": True},
            dict(mine),  # its pages overlap: the same playlist again
            {"playlistId": "PLother", "title": "Other", "owned": True},
        ]

    def get_library_podcasts(self, limit=None):
        show = {"title": "A show", "channel": {"id": "UCshow", "name": "Host"}, "browseId": "MPSPPLshow", "thumbnails": _thumbs()}
        return [
            {"title": "New Episodes", "channel": None, "podcastId": "RDPN", "thumbnails": []},
            show,
            {"title": "Without an ID", "channel": {"name": "Nobody"}},
            dict(show),
        ]

    # --- search ---

    def search(self, query, filter=None, limit=20):
        self.calls.append(("search", filter))
        if filter in ("songs", "videos"):
            kind = "song" if filter == "songs" else "video"
            return [{**s, "resultType": kind} for s in _ODD_SONGS] + [{**_ODD_SONGS[0], "resultType": kind}]
        if filter:
            return self._mixed()
        return [{**r, "category": "Top result" if i == 0 else r.get("category")} for i, r in enumerate(self._mixed())]

    def _mixed(self):
        album = {"resultType": "album", "browseId": "MPREb_album", "title": "Album", "type": "Album", "year": None, "artists": [_artist("A")], "thumbnails": _thumbs()}
        playlist = {"resultType": "playlist", "browseId": "VLPLx", "title": "List", "author": "Someone", "itemCount": "1.2K", "thumbnails": _thumbs()}
        return [
            {**_ODD_SONGS[0], "resultType": "song", "duration_seconds": None},  # mixed results lack lengths
            album, dict(album),
            {"resultType": "album", "title": "No browseId"},
            {"resultType": "artist", "artist": None, "artists": [_artist("Top", "UCtop")], "thumbnails": _thumbs()},  # an artist as the top result
            {"resultType": "artist", "browseId": None, "artists": []},
            playlist, dict(playlist),
            {"resultType": "podcast", "browseId": "MPSPPLshow", "title": "Show", "author": None, "artists": None, "thumbnails": []},
            {"resultType": "episode", "videoId": "hhhhhhhhhhh", "title": "Ep", "podcast": {"name": "No ID"}, "duration": "29 min"},
            {"resultType": "profile", "name": "Someone"},
        ]

    def get_search_suggestions(self, query):
        return ["one", {"text": "detailed"}, "two"]

    # --- songs, radio ---

    def get_watch_playlist(self, videoId=None, radio=False, limit=25):
        track = lambda vid, **x: {"videoId": vid, "title": "T", "length": "3:21", "artists": [_artist("A")], "album": None, "thumbnail": _thumbs(), **x}
        return {"tracks": [
            track(videoId), track(videoId),  # radio starts with the song, sometimes twice
            track("iiiiiiiiiii", length=None, artists=None),
            track(None),
            track("jjjjjjjjjjj", thumbnail=None),
            track("iiiiiiiiiii"),
        ]}

    # --- pages ---

    def get_artist(self, artist_id):
        album = {"browseId": "MPREb_a1", "title": "First", "year": "2020", "thumbnails": _thumbs()}
        return {
            "name": "Artist", "thumbnails": _thumbs(), "description": None,
            "songs": {"browseId": "VLOLAKsongs", "results": list(_ODD_SONGS) + [_ODD_SONGS[0]]},
            "albums": {"results": [album, dict(album), {"title": "No browseId"}, {"browseId": "MPREb_a2", "title": None, "year": None}]},
            "singles": None,
        }

    def get_album(self, album_id):
        return {
            "title": "Album", "type": None, "year": None, "artists": [_artist("A"), {"name": "B", "id": None}], "thumbnails": _thumbs(),
            "tracks": [
                {"videoId": "kkkkkkkkkkk", "title": "One", "artists": None, "duration": "3:00", "duration_seconds": None},
                {"videoId": None, "title": "Not available here", "artists": []},
                {"videoId": "lllllllllll", "title": "Two", "artists": [_artist("A")], "duration": None, "isExplicit": True},
            ],
        }

    def get_album_browse_id(self, playlist_id):
        return None  # YouTube doesn't always say: the album is asked by its playlist ID

    def get_playlist(self, playlist_id, limit=None):
        tracks = [{**s, "setVideoId": f"S{i}"} for i, s in enumerate(_ODD_SONGS)]
        tracks.append({**_ODD_SONGS[0], "setVideoId": "Sagain"})  # a playlist can have a song twice
        return {"title": None, "author": "Me" if playlist_id == "PLmine" else {"name": "Someone", "id": "UCx"}, "description": None,
                "thumbnails": [], "trackCount": None, "owned": playlist_id == "PLmine", "tracks": tracks}

    def get_podcast(self, podcast_id):
        episode = {"videoId": "mmmmmmmmmmm", "title": "Ep", "date": "Nov 3, 2026", "duration": "1 hr 2 min", "thumbnails": _thumbs()}
        return {"title": "Show", "author": "Host", "description": None, "thumbnails": _thumbs(), "saved": True, "episodes": [
            episode,
            {**episode, "videoId": "nnnnnnnnnnn", "date": "1.2K views", "duration": None},  # the view count where the date goes
            {**episode, "videoId": None},
            dict(episode),
        ]}

    def get_episodes_playlist(self, playlist_id):
        episode = {"videoId": "mmmmmmmmmmm", "title": "Ep", "duration": "29 min", "thumbnails": _thumbs()}
        return {"episodes": [episode, {**episode, "videoId": "ooooooooooo"}, {"videoId": None}, dict(episode)]}

    def get_episode(self, video_id):
        return {"author": {"id": "MPSPPLshow", "name": "Show"}} if video_id == "mmmmmmmmmmm" else {"author": None}

    def get_history(self):
        return [{**s, "played": "Today", "videoType": "MUSIC_VIDEO_TYPE_ATV"} for s in _ODD_SONGS + _ODD_SONGS[:2]] + [
            {**_song("ppppppppppp", "An episode"), "videoType": "MUSIC_VIDEO_TYPE_PODCAST_EPISODE", "played": None},
        ]

    def get_home(self, limit=None):
        card = {"title": "Mix", "playlistId": "RDCLAK5uy_mix", "thumbnails": _thumbs(), "description": "A, B"}
        album = {"title": "New", "browseId": "MPREb_new", "type": None, "year": None, "artists": None, "thumbnails": _thumbs()}
        return [
            {"title": "Mixed for you", "contents": [card, dict(card), None, album, dict(album), {"title": "Unknown card"}]},
            {"title": None, "contents": [{**_ODD_SONGS[0], "videoType": "MUSIC_VIDEO_TYPE_OMV"}, _ODD_SONGS[0], _ODD_SONGS[-1]]},
            {"title": "Empty", "contents": None},
            {"title": "Artists", "contents": [{"title": "Artist", "browseId": "UCartist", "thumbnails": _thumbs()}, {"title": "Again", "browseId": "UCartist"}]},
            {"title": "Podcasts", "contents": [{"title": "Show", "browseId": "MPSPPLshow"}, {"title": "Show", "browseId": "MPSPPLshow"}]},
        ]

    def get_mood_categories(self):
        return {
            "Moods & moments": [{"title": "Chill", "params": "p-chill"}],
            "Genres": [{"title": "Pop", "params": "p-pop"}, {"title": "Pop", "params": "p-pop"}, {"title": "No params"}, None, {"params": "p-untitled"}],
        }


@pytest.fixture
def messy(monkeypatch):
    ytm = core.YtmCore.__new__(core.YtmCore)
    ytm._lock = core.threading.Lock()
    ytm._genres = None
    user = MessyYtm()
    monkeypatch.setattr(ytm, "_signed_in", lambda: user, raising=False)
    ytm._ytm = user
    monkeypatch.setattr(core, "_podcast_of_episode", {})
    return ytm


# --- what a page must look like, however messy YouTube's answer ---


def _check_song(song):
    assert isinstance(song["id"], str) and song["id"].startswith("ytm:") and len(song["id"]) > 4, song
    assert isinstance(song["title"], str), song
    assert isinstance(song["durationMs"], int) and song["durationMs"] >= 0, song
    for artist in song["artists"]:
        assert isinstance(artist["name"], str) and (artist["id"] is None or isinstance(artist["id"], str)), song
    if song.get("album") is not None:
        assert isinstance(song["album"]["name"], str), song
    _check_thumbnails(song["thumbnails"])


def _check_thumbnails(thumbnails):
    assert isinstance(thumbnails, list)
    for t in thumbnails:
        assert isinstance(t["url"], str) and t["url"], thumbnails


def _check_item(item):
    """A SearchItem (protocol/Catalog.kt); returns its key in a list."""
    kind = item["kind"]
    if kind == "song":
        _check_song(item["song"])
        return ("song", item["song"]["id"])
    if kind == "album":
        album = item["album"]
        assert album["id"] and isinstance(album["title"], str), item
        _check_thumbnails(album["thumbnails"])
        return ("album", album["id"])
    assert kind in ("artist", "playlist", "podcast"), item
    assert isinstance(item["id"], str) and item["id"], item
    assert isinstance(item.get("title", item.get("name")), str), item
    _check_thumbnails(item["thumbnails"])
    return (kind, item["id"])


def _once(keys, what):
    repeated = sorted({k for k in keys if keys.count(k) > 1}, key=str)
    assert not repeated, f"{what} has these more than once (a list showing them by ID stops the page): {repeated}"


def _check_sections(page, what):
    for section in page["sections"]:
        assert isinstance(section["title"], str), section
        _once([_check_item(i) for i in section["items"]], f"{what}, {section['title']!r}")


# --- the pages ---


def test_own_playlists(messy):
    playlists = messy.own_playlists()
    _once([p["id"] for p in playlists], "Save to playlist")
    assert [p["id"] for p in playlists] == ["PLmine", "PLother"]
    assert all(isinstance(p["title"], str) for p in playlists)


def test_library(messy):
    page = messy.library()
    _check_sections(page, "Library")
    playlists = [i["id"] for s in page["sections"] for i in s["items"] if i["kind"] == "playlist"]
    assert playlists.count("PLmine") == 1 and "LM" in playlists


@pytest.mark.parametrize("kind", ["all", "songs", "videos", "albums", "artists", "community_playlists", "podcasts", "episodes"])
def test_search(messy, kind):
    _check_sections(messy.search("x", type=kind), f"search ({kind})")


def test_suggestions(messy):
    assert messy.suggestions("x") == ["one", "two"]


def test_radio(messy):
    songs = messy.radio("ytm:qqqqqqqqqqq")
    for s in songs:
        _check_song(s)
    _once([s["id"] for s in songs], "a radio")
    assert songs[0]["id"] == "ytm:qqqqqqqqqqq"


def test_artist(messy):
    a = messy.artist("UCartist")
    assert isinstance(a["name"], str)
    for s in a["songs"]:
        _check_song(s)
    _once([s["id"] for s in a["songs"]], "an artist's top songs")
    _once([x["id"] for x in a["albums"]], "an artist's albums")
    assert all(isinstance(x["title"], str) for x in a["albums"] + a["singles"])


def test_album(messy):
    for album_id in ("MPREb_album", "OLAK5uy_album"):
        a = messy.album(album_id)
        assert a["kind"] == "Album" and isinstance(a["title"], str)
        assert [s["id"] for s in a["songs"]] == ["ytm:kkkkkkkkkkk", "ytm:lllllllllll"]
        for s in a["songs"]:
            _check_song(s)
        assert a["songs"][0]["durationMs"] == 180_000


@pytest.mark.parametrize("personal", [False, True])
def test_playlist(messy, personal):
    p = messy.playlist("PLmine", personal=personal)
    assert isinstance(p["title"], str) and p["author"] == "Me" and p["songCount"] is None
    for s in p["songs"]:
        _check_song(s)
    # A playlist can have a song twice: it's there twice, each with its own place.
    assert [s["id"] for s in p["songs"]].count("ytm:aaaaaaaaaaa") == 2
    assert "ytm:None" not in [s["id"] for s in p["songs"]]
    if personal:
        assert p["owned"]
        _once(p["itemIds"], "a playlist's places")
        assert len(p["itemIds"]) == len(p["songs"])
    assert messy.playlist("PLx")["author"] == "Someone"


def test_podcast(messy):
    p = messy.podcast("MPSPPLshow", personal=True)
    episodes = p["episodes"]
    for e in episodes:
        _check_song(e["song"])
        assert e["song"]["podcast"] == {"id": "MPSPPLshow", "name": "Show"}
    _once([e["song"]["id"] for e in episodes], "a podcast's episodes")
    assert [e["date"] for e in episodes] == ["Nov 3, 2026", None]
    assert episodes[0]["song"]["durationMs"] == 62 * 60_000 and p["saved"] is True


def test_new_episodes(messy):
    songs = messy.new_episodes()
    for s in songs:
        _check_song(s)
    _once([s["id"] for s in songs], "New episodes")
    assert [s["id"] for s in songs] == ["ytm:mmmmmmmmmmm", "ytm:ooooooooooo"]
    assert songs[0]["podcast"] == {"id": "MPSPPLshow", "name": "Show"} and songs[1]["podcast"] == core._UNKNOWN_PODCAST


def test_history(messy):
    played = messy.history()
    for p in played:
        _check_song(p["song"])
    # Your history has a song as often as you played it.
    assert [p["song"]["id"] for p in played].count("ytm:aaaaaaaaaaa") == 2


@pytest.mark.parametrize("personal", [False, True])
def test_home(messy, personal):
    page = messy.home(personal=personal)
    _check_sections(page, "Home")
    titles = [s["title"] for s in page["sections"]]
    assert "Empty" not in titles and all(s["items"] for s in page["sections"])
    if personal:
        assert titles[0] == "New episodes"


def test_genres(messy):
    genres = messy.genres()["genres"]
    _once([g["id"] for g in genres], "Genres")
    assert genres == [{"id": "p-pop", "title": "Pop"}]


@pytest.mark.parametrize("call", ["album", "playlist", "podcast"])
def test_a_page_without_the_header_ytmusicapi_expects_is_not_found(messy, monkeypatch, call):
    """ytmusicapi raises a KeyError ('header') on a page it can't read: the app says the page
    isn't there, not "something went wrong"."""
    def no_header(*a, **k):
        raise KeyError("header")

    monkeypatch.setattr(messy._ytm, {"album": "get_album", "playlist": "get_playlist", "podcast": "get_podcast"}[call], no_header)
    with pytest.raises(core.NotFound):
        getattr(messy, call)("MPREb_x" if call == "album" else "PLx")


# --- pages YouTube really sent that the module couldn't read (tests/data, see keep.py) ---


def _replaying(monkeypatch, name: str) -> core.YtmCore:
    """A module whose YouTube Music answers every request with this page, read by ytmusicapi itself."""
    page = json.loads((DATA / name).read_text())
    monkeypatch.setattr(core.YTMusic, "_send_request", lambda self, endpoint, body, *a, **k: page, raising=False)
    c = core.YtmCore()
    monkeypatch.setattr(c, "_signed_in", lambda: c._ytm, raising=False)
    return c


def test_new_episodes_when_youtube_has_none(monkeypatch):
    """An account without new episodes gets a page with no contents at all (no header either):
    that's no new episodes, not an error."""
    assert _replaying(monkeypatch, "new_episodes_none.json").new_episodes() == []


def test_liked_music_when_youtube_answers_as_signed_out(monkeypatch):
    """YouTube answers Liked music with "Sign in to listen to your liked tracks" when the
    account's cookie no longer works: it says so, instead of failing."""
    c = _replaying(monkeypatch, "liked_music_signed_out.json")
    with pytest.raises(core.NotFound):
        c.playlist("LM", personal=True)


def _replaying_in(monkeypatch, name: str, language: str, change=None) -> core.YtmCore:
    """Like _replaying, for a module set to [language]; [change] edits the page first."""
    page = json.loads((DATA / name).read_text(encoding="utf-8"))
    if change:
        change(page)
    monkeypatch.setattr(core.YTMusic, "_send_request", lambda self, endpoint, body, *a, **k: page, raising=False)
    return core.YtmCore(language=language)


@pytest.mark.parametrize("language", ["hi", "en"])
def test_song_search_in_another_language(monkeypatch, language):
    """A filtered search's shelf has a title in the page's language (Hindi: गाने). ytmusicapi
    skipped a shelf whose title didn't contain the English filter name ("song"), so every song,
    video and album search came back empty on a server set to another language (1.12.4 translates
    it, which still misses Hindi). The module doesn't depend on the title."""
    c = _replaying_in(monkeypatch, "search_songs_hindi.json", language)
    songs = c.search("music", type="songs")["sections"][0]["items"]
    assert len(songs) == 3
    assert all(s["kind"] == "song" and s["song"]["title"] for s in songs)


def _top_result_title(page: dict, title: str) -> None:
    tab = page["contents"]["tabbedSearchResultsRenderer"]["tabs"][0]["tabRenderer"]["content"]
    card = tab["sectionListRenderer"]["contents"][0]["musicCardShelfRenderer"]
    # YouTube sent this one without the label (ytmusicapi then says "Top result"); others have it.
    card["header"] = {"musicCardShelfHeaderBasicRenderer": {"title": {"runs": [{"text": title}]}}}


@pytest.mark.parametrize("label", ["Top result", "上位の検索結果"])
def test_top_result_playlist_is_kept(monkeypatch, label):
    """A playlist as the top result ("Rain Sounds" for "white noise") has only a playlistId, no
    browseId, and its author as a list: it was left out. And the top result was recognized by
    its English label only, so in another language it wasn't shown as the top result."""
    c = _replaying_in(monkeypatch, "search_top_result_playlist.json", "en", change=lambda p: _top_result_title(p, label))
    sections = c.search("white noise")["sections"]
    assert sections[0]["title"] == "Top result"
    top = sections[0]["items"][0]
    assert top["kind"] == "playlist" and top["title"] == "Rain Sounds"
    assert top["id"].removeprefix("VL").startswith("RDCLAK5uy_")
    assert top["author"] == "YouTube Music"


def test_channel_page_has_its_videos_and_playlists(monkeypatch):
    """A channel (Mystic Chill, White Noise, Various Artists, podcast makers) is opened as an
    artist, but its page has only Videos and Playlists, which the artist page left out: it
    showed a photo and nothing else."""
    page = _replaying(monkeypatch, "artist_channel_videos_playlists.json").artist("UCYYdFBhLw-WIgUWh4A0PhMg")
    assert page["name"] == "Mystic Chill"
    assert len(page["videos"]) == 2 and all(v["id"].startswith("ytm:") and v["title"] for v in page["videos"])
    assert len(page["playlists"]) == 1  # the only one it has
    assert all(p["kind"] == "playlist" and p["id"] and p["title"] for p in page["playlists"])


def _did_you_mean_page(page: dict, corrected: str) -> dict:
    """[page] with YTM's "Did you mean: [corrected]" above its results."""
    page = copy.deepcopy(page)
    sections = page["contents"]["tabbedSearchResultsRenderer"]["tabs"][0]["tabRenderer"]["content"]["sectionListRenderer"]["contents"]
    sections.insert(0, {"itemSectionRenderer": {"contents": [{"didYouMeanRenderer": {
        "didYouMean": {"runs": [{"text": "Did you mean:"}]},
        "correctedQuery": {"runs": [{"text": corrected, "italics": True}]},
        "correctedQueryEndpoint": {"searchEndpoint": {"query": corrected}},
    }}]}})
    return page


@pytest.mark.parametrize("type", ["songs", "all"])
def test_did_you_mean_searches_the_corrected_spelling(monkeypatch, type):
    """"karmachameleon": YTM answers "Did you mean: karma chameleon" with results for the
    misspelling, which don't have Culture Club; YTM's own app shows the corrected search."""
    right = json.loads((DATA / "search_songs_hindi.json").read_text(encoding="utf-8"))
    wrong = _did_you_mean_page({"contents": {"tabbedSearchResultsRenderer": {"tabs": [{"tabRenderer": {"content": {
        "sectionListRenderer": {"contents": []}}}}]}}}, "karma chameleon")
    asked = []

    def send(self, endpoint, body, *a, **k):
        asked.append(body["query"])
        return wrong if body["query"] == "karmachameleon" else right

    monkeypatch.setattr(core.YTMusic, "_send_request", send, raising=False)
    sections = core.YtmCore().search("karmachameleon", type=type)["sections"]
    songs = next(s for s in sections if s["type"] == "songs")["items"]
    assert len(songs) == 3
    assert "karma chameleon" in asked


def test_no_second_search_without_did_you_mean(monkeypatch):
    page = json.loads((DATA / "search_songs_hindi.json").read_text(encoding="utf-8"))
    asked = []
    monkeypatch.setattr(core.YTMusic, "_send_request", lambda self, e, body, *a, **k: asked.append(body["query"]) or page, raising=False)
    core.YtmCore().search("music", type="songs")
    assert asked == ["music"]


def test_signed_in_search_uses_the_signed_out_spelling_hint(monkeypatch):
    """Signed in, "Karmachameleon" came back without "Did you mean" (the user's phone); signed
    out it has it. The signed-out search runs alongside for its suggestion."""
    right = json.loads((DATA / "search_songs_hindi.json").read_text(encoding="utf-8"))
    empty = {"contents": {"tabbedSearchResultsRenderer": {"tabs": [{"tabRenderer": {"content": {"sectionListRenderer": {"contents": []}}}}]}}}
    hint = _did_you_mean_page(empty, "karma chameleon")
    asked = []

    def send(self, endpoint, body, *a, **k):
        signed_in = bool(getattr(self, "_signed", False))
        asked.append((signed_in, body["query"]))
        if body["query"] == "Karmachameleon":
            return empty if signed_in else hint
        return right

    monkeypatch.setattr(core.YTMusic, "_send_request", send, raising=False)
    c = core.YtmCore()
    user = core.YTMusic()
    user._signed = True
    core._search_without_titles(user)
    c._user = user
    songs = c.search("Karmachameleon", type="songs", personal=True)["sections"][0]["items"]
    assert len(songs) == 3
    assert (True, "karma chameleon") in asked
