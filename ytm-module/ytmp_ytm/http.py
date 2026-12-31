"""HTTP layer for the YTM module (docs/implementation/sources/module-api.md)."""

from __future__ import annotations

import asyncio
import hashlib
import logging
import os
import secrets
import threading
import time
from collections import OrderedDict
from contextlib import asynccontextmanager
from urllib.parse import unquote_plus

import httpx
import uvicorn
from fastapi import Depends, FastAPI, Header, Request
from fastapi.concurrency import run_in_threadpool
from fastapi.responses import JSONResponse, Response, StreamingResponse

from . import core, update, watchdog
from .urgency import parse as urgency_of

API_VERSION = 1
VERSION = "0.1.0"

log = logging.getLogger("ytmp_ytm.http")
# A chunk from YouTube taking longer than this is what a listener hears as buffering.
_SLOW_CHUNK_S = 5.0
# How many fresh links one request for a song's audio may ask for when YouTube refuses one (403).
# Two: the first can come from the usual player again and be cut off too, and the second is then
# the TV player's, already on its way. Waiting for it costs up to ~7 s, once, with about a
# minute of the song in; giving up costs the song.
_FRESH_LINKS = 2


def create_app(ytm: core.YtmCore, key: str | None, watch: bool = False) -> FastAPI:
    http = httpx.AsyncClient(timeout=httpx.Timeout(10.0, read=30.0), follow_redirects=True)

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        # [watch]: restart when hung (watchdog.py).
        beat = None
        if watch:
            dog = watchdog.Watchdog()
            dog.start()
            beat = asyncio.get_running_loop().create_task(dog.beat())
        yield
        if beat:
            beat.cancel()
        await http.aclose()

    app = FastAPI(title="YTMP YTM module", version=VERSION, lifespan=lifespan)

    if key:
        # A listener's web app may use a module on their own computer, so stream links are
        # resolved from their own IP address (docs/implementation/outputs/playback-sync.md). Any page
        # may ask, but only with the key, which a page can't get by itself.
        @app.middleware("http")
        async def cors(request: Request, call_next):
            origin = request.headers.get("origin")
            if request.method == "OPTIONS" and origin and request.headers.get("access-control-request-method"):
                response = Response(status_code=204)
                response.headers["Access-Control-Allow-Methods"] = "GET"
                response.headers["Access-Control-Allow-Headers"] = "Authorization"
                response.headers["Access-Control-Max-Age"] = "600"
                # Chrome asks before a page on the internet reaches this computer.
                if request.headers.get("access-control-request-private-network"):
                    response.headers["Access-Control-Allow-Private-Network"] = "true"
            else:
                response = await call_next(request)
            if origin:
                response.headers["Access-Control-Allow-Origin"] = origin
                response.headers["Vary"] = "Origin"
            return response

    # One line per search, page and stream link, so it's clear the module is being used.
    # Health checks and the audio pieces of a song (already logged as "stream ...") are left out.
    @app.middleware("http")
    async def request_log(request: Request, call_next):
        started = time.monotonic()
        response = await call_next(request)
        path = request.url.path
        if request.method != "OPTIONS" and path != "/health" and not path.endswith("/audio"):
            query = f"?{unquote_plus(request.url.query)}" if request.url.query else ""
            client = request.client.host if request.client else "?"
            log.info("%s %s%s -> %d in %d ms (from %s)", request.method, path, query,
                     response.status_code, (time.monotonic() - started) * 1000, client)
        return response

    def check_key(authorization: str | None = Header(default=None)) -> None:
        if key and not (authorization and secrets.compare_digest(authorization, f"Bearer {key}")):
            raise _ApiError(401, "unauthorized", "Missing or wrong module key")

    @app.exception_handler(core.Unavailable)
    async def unavailable(request: Request, e: core.Unavailable):
        log.warning("%s: unavailable: %s", request.url.path, e)
        return _error(422, "unavailable", str(e))

    @app.exception_handler(core.Blocked)
    async def blocked(request: Request, e: core.Blocked):
        # retryAt: when lookups go again (ms), for the room's "again at 14:20".
        return _error(503, "blocked", str(e), retryAt=int(e.retry_at * 1000) if e.retry_at else None)

    @app.exception_handler(core.NotFound)
    async def not_found(request: Request, e: core.NotFound):
        log.info("%s: not found: %s", request.url.path, e)
        return _error(404, "not_found", str(e))

    @app.exception_handler(core.NotSignedIn)
    async def not_signed_in(_: Request, e: core.NotSignedIn):
        return _error(401, "not_signed_in", str(e))

    @app.exception_handler(_ApiError)
    async def api_error(request: Request, e: _ApiError):
        if e.status >= 500:
            log.warning("%s: %s", request.url.path, e.message)
        return _error(e.status, e.code, e.message)

    @app.get("/health")
    def health():
        return {"ok": True}

    @app.get("/info", dependencies=[Depends(check_key)])
    def info():
        return {
            "id": core.MODULE_ID,
            "name": "YouTube Music",
            "version": VERSION,
            "apiVersion": API_VERSION,
            # For the server's admin page.
            "ytDlp": core.yt_dlp.version.__version__,
            "ytmusicapi": core._version("ytmusicapi"),
            "capabilities": ["search", "suggestions", "stream", "audio", "radio", "artist", "album", "playlist", "podcast", "home", "personal", "lyrics"],
        }

    @app.get("/search", dependencies=[Depends(check_key)])
    def search(q: str, type: str = "all", limit: int = 20):
        return ytm.search(q, type=type, limit=min(max(limit, 1), 50))

    @app.get("/search/suggestions", dependencies=[Depends(check_key)])
    def suggestions(q: str):
        return {"items": ytm.suggestions(q)}

    @app.get("/radio", dependencies=[Depends(check_key)])
    def radio(seed: str, limit: int = 50):
        return {"items": ytm.radio(seed, limit=min(max(limit, 1), 50)), "next": None}

    @app.get("/artists/{artist_id}", dependencies=[Depends(check_key)])
    def artist(artist_id: str):
        return ytm.artist(artist_id)

    @app.get("/albums/{album_id}", dependencies=[Depends(check_key)])
    def album(album_id: str):
        return ytm.album(album_id)

    @app.get("/playlists/{playlist_id}", dependencies=[Depends(check_key)])
    def playlist(playlist_id: str, more: str | None = None):
        return ytm.playlist(playlist_id, more=more)

    @app.get("/home", dependencies=[Depends(check_key)])
    def home():
        return ytm.home()

    @app.get("/podcasts/{podcast_id}", dependencies=[Depends(check_key)])
    def podcast(podcast_id: str):
        return ytm.podcast(podcast_id)

    @app.get("/genres", dependencies=[Depends(check_key)])
    def genres():
        return ytm.genres()

    @app.get("/genres/{genre_id}", dependencies=[Depends(check_key)])
    def genre(genre_id: str):
        return ytm.genre(genre_id)

    @app.get("/songs/{song_id}", dependencies=[Depends(check_key)])
    def song(song_id: str):
        return ytm.song(song_id)

    @app.get("/songs/{song_id}/lyrics", dependencies=[Depends(check_key)])
    def lyrics(song_id: str):
        return ytm.lyrics(song_id)

    @app.get("/songs/{song_id}/stream", dependencies=[Depends(check_key)])
    def stream(song_id: str, urgency: str | None = None, retry: bool = False, refused: int | None = None):
        # urgency: now (default), looking, soon (the next song), background; see urgency.py.
        return ytm.stream(song_id, level=urgency_of(urgency), retry=retry, refused=refused).to_json()

    @app.get("/songs/{song_id}/audio", dependencies=[Depends(check_key)])
    async def audio(song_id: str, range: str | None = Header(default=None), urgency: str | None = None):
        level = urgency_of(urgency)
        info = await run_in_threadpool(ytm.stream, song_id, False, level)

        async def fetch(info: core.StreamInfo, start: int, end: int) -> httpx.Response:
            headers = dict(info.http_headers, Range=f"bytes={start}-{end}")
            return await http.send(http.build_request("GET", info.url, headers=headers), stream=True)

        # YouTube answers requests without a range (or with a huge one) very slowly, so always
        # fetch it in pieces with an explicit range (core.CHUNK_SIZE), and pass them on as one stream.
        start, end = core.parse_range(range)
        first = await fetch(info, start, min(end, start + core.CHUNK_SIZE - 1))
        fresh_links = 0
        while first.status_code == 403 and fresh_links < _FRESH_LINKS:
            # The cached URL went bad before its expiry, or it's cut off here: a fresh one.
            fresh_links += 1
            log.warning("audio %s: YouTube answered 403 for the cached link (%d min before it expires), resolving again",
                        song_id, (info.expires_at - time.time()) // 60)
            await first.aclose()
            info = await run_in_threadpool(ytm.stream, song_id, True, level)
            first = await fetch(info, start, min(end, start + core.CHUNK_SIZE - 1))
        if first.status_code == 416:
            await first.aclose()
            raise _ApiError(416, "invalid", "Range not satisfiable")
        if first.status_code >= 400:
            await first.aclose()
            # Don't keep a link YouTube refuses: the next request resolves it again.
            ytm.forget_stream(song_id)
            raise _ApiError(502, "upstream_error", f"YouTube answered {first.status_code} for {song_id}")

        total = core.total_size(first.headers.get("content-range"))
        end = min(end, total - 1) if total else end
        log.debug("audio %s: bytes %d-%s of %s", song_id, start, end if total else "", total)

        async def body():
            nonlocal info, fresh_links
            response = first
            position = start
            chunk_started = time.monotonic()
            slow = _SLOW_CHUNK_S
            try:
                while True:
                    async for chunk in response.aiter_raw():
                        position += len(chunk)
                        yield chunk
                    await response.aclose()
                    took = time.monotonic() - chunk_started
                    if took > slow:
                        log.warning("audio %s: a piece took %.1f s (at byte %d)", song_id, took, position)
                    # The later pieces are bigger: as slow per MB.
                    slow = _SLOW_CHUNK_S * core.LATER_CHUNK_SIZE / core.CHUNK_SIZE
                    if total is None or position > end:
                        return
                    chunk_started = time.monotonic()
                    response = await fetch(info, position, min(end, position + core.LATER_CHUNK_SIZE - 1))
                    while response.status_code == 403 and fresh_links < _FRESH_LINKS:
                        # YouTube sometimes stops a link after its first MB: a fresh one may go on.
                        log.warning("audio %s: YouTube answered 403 at byte %d of %s, resolving again", song_id, position, total)
                        fresh_links += 1
                        await response.aclose()
                        info = await run_in_threadpool(ytm.stream, song_id, True, level)
                        response = await fetch(info, position, min(end, position + core.LATER_CHUNK_SIZE - 1))
                    if response.status_code >= 400:
                        log.warning("audio %s: YouTube answered %d at byte %d of %s, the stream stops here",
                                    song_id, response.status_code, position, total)
                        ytm.forget_stream(song_id)
                        return
                    now = core.total_size(response.headers.get("content-range"))
                    if now is not None and now != total:
                        # The fresh link (another YouTube player's) is another file: its bytes don't
                        # go on from these (rare: the same format is the same file for every player).
                        log.warning("audio %s: the fresh link is another file (%d bytes, not %s), the stream stops here",
                                    song_id, now, total)
                        return
            except (core.Unavailable, core.NotFound) as e:
                # No fresh link (YouTube's bot check, say).
                log.warning("audio %s: no fresh link at byte %d of %s, the stream stops here: %s", song_id, position, total, e)
            except httpx.HTTPError as e:
                log.warning("audio %s: fetching from YouTube failed at byte %d of %s: %r", song_id, position, total, e)
            finally:
                await response.aclose()

        headers = {"accept-ranges": "bytes"}
        if total is not None:
            headers["content-length"] = str(end - start + 1)
        if range and total is not None:
            headers["content-range"] = f"bytes {start}-{end}/{total}"
        return StreamingResponse(body(), status_code=206 if range else 200, headers=headers, media_type=info.mime_type)

    # --- one account's YouTube Music (a server keeps the sign-in, and sends it each time) ---

    users: OrderedDict[str, core.YtmCore] = OrderedDict()
    users_lock = threading.Lock()

    def me(x_ytm_cookie: str = Header()) -> core.YtmCore:
        """The signed-in view for the cookies in X-Ytm-Cookie, kept for the next request."""
        key_ = hashlib.sha256(x_ytm_cookie.encode()).hexdigest()
        with users_lock:
            if (user := users.get(key_)) is not None:
                users.move_to_end(key_)
                return user
        user = ytm.signed_in_as(x_ytm_cookie)
        with users_lock:
            users[key_] = user
            while len(users) > _MAX_USERS:
                users.popitem(last=False)
        return user

    @app.get("/me/account", dependencies=[Depends(check_key)])
    def my_account(user: core.YtmCore = Depends(me)):
        return user.account()

    @app.get("/me/search", dependencies=[Depends(check_key)])
    def my_search(q: str, type: str = "all", limit: int = 20, user: core.YtmCore = Depends(me)):
        return user.search(q, type=type, limit=min(max(limit, 1), 50), personal=True)

    @app.get("/me/search/suggestions", dependencies=[Depends(check_key)])
    def my_suggestions(q: str, user: core.YtmCore = Depends(me)):
        return {"items": user.suggestions(q, personal=True)}

    @app.get("/me/radio", dependencies=[Depends(check_key)])
    def my_radio(seed: str, limit: int = 50, user: core.YtmCore = Depends(me)):
        return {"items": user.radio(seed, limit=min(max(limit, 1), 50), personal=True), "next": None}

    @app.get("/me/home", dependencies=[Depends(check_key)])
    def my_home(user: core.YtmCore = Depends(me)):
        return user.home(personal=True)

    @app.get("/me/library", dependencies=[Depends(check_key)])
    def my_library(user: core.YtmCore = Depends(me)):
        return user.library()

    @app.get("/me/playlists", dependencies=[Depends(check_key)])
    def my_playlists(user: core.YtmCore = Depends(me)):
        return user.own_playlists()

    @app.post("/me/playlists", dependencies=[Depends(check_key)])
    def my_new_playlist(body: dict, user: core.YtmCore = Depends(me)):
        return {"id": user.create_playlist(str(body.get("title") or ""), list(body.get("songIds") or []))}

    @app.get("/me/playlists/{playlist_id}", dependencies=[Depends(check_key)])
    def my_playlist(playlist_id: str, more: str | None = None, user: core.YtmCore = Depends(me)):
        return user.playlist(playlist_id, personal=True, more=more)

    @app.post("/me/playlists/{playlist_id}/songs", dependencies=[Depends(check_key)])
    def my_playlist_add(playlist_id: str, body: dict, user: core.YtmCore = Depends(me)):
        user.add_to_playlist(playlist_id, list(body.get("songIds") or []))
        return {"ok": True}

    @app.post("/me/playlists/{playlist_id}/remove", dependencies=[Depends(check_key)])
    def my_playlist_remove(playlist_id: str, body: dict, user: core.YtmCore = Depends(me)):
        user.remove_from_playlist(playlist_id, [i for i in body.get("items") or [] if isinstance(i, dict)])
        return {"ok": True}

    @app.post("/me/playlists/{playlist_id}/move", dependencies=[Depends(check_key)])
    def my_playlist_move(playlist_id: str, body: dict, user: core.YtmCore = Depends(me)):
        user.move_in_playlist(playlist_id, str(body.get("itemId") or ""), body.get("beforeItemId") or None)
        return {"ok": True}

    @app.put("/me/playlists/{playlist_id}", dependencies=[Depends(check_key)])
    def my_playlist_rename(playlist_id: str, body: dict, user: core.YtmCore = Depends(me)):
        user.rename_playlist(playlist_id, str(body.get("title") or ""))
        return {"ok": True}

    @app.delete("/me/playlists/{playlist_id}", dependencies=[Depends(check_key)])
    def my_playlist_delete(playlist_id: str, user: core.YtmCore = Depends(me)):
        user.delete_playlist(playlist_id)
        return {"ok": True}

    @app.get("/me/likes/{song_id}", dependencies=[Depends(check_key)])
    def my_like(song_id: str, user: core.YtmCore = Depends(me)):
        rating = user.rating(song_id)
        return {"liked": rating == "like", "disliked": rating == "dislike"}

    @app.put("/me/likes/{song_id}", dependencies=[Depends(check_key)])
    def my_like_set(song_id: str, body: dict, user: core.YtmCore = Depends(me)):
        liked, disliked = bool(body.get("liked")), bool(body.get("disliked"))
        user.set_rating(song_id, "like" if liked else "dislike" if disliked else "none")
        return {"liked": liked, "disliked": disliked and not liked}

    @app.get("/me/podcasts/{podcast_id}", dependencies=[Depends(check_key)])
    def my_podcast(podcast_id: str, user: core.YtmCore = Depends(me)):
        return user.podcast(podcast_id, personal=True)

    @app.put("/me/podcasts/{podcast_id}/saved", dependencies=[Depends(check_key)])
    def my_podcast_saved(podcast_id: str, body: dict, user: core.YtmCore = Depends(me)):
        user.set_podcast_saved(podcast_id, bool(body.get("saved")))
        return {"ok": True}

    @app.get("/me/history", dependencies=[Depends(check_key)])
    def my_history(user: core.YtmCore = Depends(me)):
        return user.history()

    @app.post("/me/history/{song_id}", dependencies=[Depends(check_key)])
    def my_history_add(song_id: str, user: core.YtmCore = Depends(me)):
        user.add_to_history(song_id)
        return {"ok": True}

    return app


# Signed-in accounts kept ready (each holds a YTMusic session).
_MAX_USERS = 50


class _ApiError(Exception):
    def __init__(self, status: int, code: str, message: str):
        self.status, self.code, self.message = status, code, message


def _error(status: int, code: str, message: str, **more) -> JSONResponse:
    extra = {k: v for k, v in more.items() if v is not None}
    return JSONResponse({"error": {"code": code, "message": message, **extra}}, status_code=status)


def main() -> None:
    logging.basicConfig(
        level=os.environ.get("YTMP_YTM_LOG_LEVEL", "INFO").upper(),
        format="%(asctime)s %(levelname)-5s %(name)s - %(message)s",
    )
    # httpx logs every request with its whole URL (YouTube's links hold the server's IP address).
    logging.getLogger("httpx").setLevel(logging.WARNING)
    ytm = core.YtmCore(
        language=os.environ.get("YTMP_YTM_LANGUAGE", "en"),
        location=os.environ.get("YTMP_YTM_LOCATION", "BE"),
        js_runtime=os.environ.get("YTMP_YTM_JS_RUNTIME") or None,
        pot_url=os.environ.get("YTMP_YTM_POT_URL") or None,
    )
    ytm.warm_up()
    if os.environ.get("YTMP_YTM_UPDATE_DIR"):
        update.start()
    app = create_app(ytm, os.environ.get("YTMP_MODULE_KEY") or None, watch=watchdog.wanted())
    uvicorn.run(
        app,
        host=os.environ.get("YTMP_YTM_HOST", "127.0.0.1"),
        port=int(os.environ.get("YTMP_YTM_PORT", "8401")),
        # Every search and page would be a line; problems are logged by the module itself.
        access_log=False,
        log_config=None,
    )


if __name__ == "__main__":
    main()
