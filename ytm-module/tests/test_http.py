import httpx
from fastapi.testclient import TestClient

from ytmp_ytm import core
from ytmp_ytm.http import create_app


def _client(monkeypatch, accounts: list[str]) -> TestClient:
    ytm = core.YtmCore()

    def fake_sign_in(self, cookie: str) -> dict:
        if "__Secure-3PAPISID=" not in cookie:
            raise core.NotSignedIn("Not signed in to YouTube Music")
        accounts.append(cookie)
        self._user = object()
        return {"name": cookie}

    monkeypatch.setattr(core.YtmCore, "sign_in", fake_sign_in)
    monkeypatch.setattr(core.YtmCore, "account", lambda self: {"name": "Anna"} if self._user else None)
    return TestClient(create_app(ytm, key="k"))


def test_personal_pages_use_the_cookies_the_server_sends(monkeypatch):
    signed_in: list[str] = []
    client = _client(monkeypatch, signed_in)
    auth = {"Authorization": "Bearer k"}

    assert client.get("/me/account", headers=auth).status_code == 422  # no cookies at all
    wrong = client.get("/me/account", headers={**auth, "X-Ytm-Cookie": "SID=1"})
    assert wrong.status_code == 401 and wrong.json()["error"]["code"] == "not_signed_in"

    cookie = "SID=1; __Secure-3PAPISID=abc"
    assert client.get("/me/account", headers={**auth, "X-Ytm-Cookie": cookie}).json() == {"name": "Anna"}
    client.get("/me/account", headers={**auth, "X-Ytm-Cookie": cookie})
    # Signed in once, then kept for the next requests.
    assert signed_in == [cookie]
    # The module key is still needed.
    assert client.get("/me/account", headers={"X-Ytm-Cookie": cookie}).status_code == 401


def test_each_account_gets_its_own_view(monkeypatch):
    ytm = core.YtmCore()
    monkeypatch.setattr(core.YtmCore, "sign_in", lambda self, cookie: setattr(self, "_user", cookie) or {})
    anna = ytm.signed_in_as("anna")
    bob = ytm.signed_in_as("bob")
    assert (anna._user, bob._user, ytm._user) == ("anna", "bob", None)
    # The anonymous side and the stream cache are shared.
    assert anna._ytm is ytm._ytm and anna._streams is ytm._streams


def test_a_page_may_ask_with_the_key(monkeypatch):
    client = TestClient(create_app(core.YtmCore(), key="k"))
    preflight = client.options(
        "/info",
        headers={
            "Origin": "https://ytmp.example.com",
            "Access-Control-Request-Method": "GET",
            "Access-Control-Request-Headers": "authorization",
            "Access-Control-Request-Private-Network": "true",
        },
    )
    assert preflight.status_code == 204
    assert preflight.headers["access-control-allow-origin"] == "https://ytmp.example.com"
    assert preflight.headers["access-control-allow-private-network"] == "true"

    page = {"Origin": "https://ytmp.example.com"}
    assert client.get("/info", headers=page).status_code == 401
    answer = client.get("/info", headers=page | {"Authorization": "Bearer k"})
    assert answer.status_code == 200
    assert answer.headers["access-control-allow-origin"] == "https://ytmp.example.com"
    # The server's admin page shows these.
    assert answer.json()["ytDlp"]
    assert answer.json()["ytmusicapi"]


def test_without_a_key_pages_cant_use_it():
    client = TestClient(create_app(core.YtmCore(), key=None))
    answer = client.get("/info", headers={"Origin": "https://example.com"})
    assert "access-control-allow-origin" not in answer.headers


def test_audio_goes_on_with_a_fresh_link_when_youtube_stops_the_old_one(monkeypatch):
    # YouTube sometimes serves a link's first MB and then answers 403: the proxy resolves the
    # song again and goes on from where it was, instead of ending the stream there.
    monkeypatch.setattr(core, "CHUNK_SIZE", 100)
    monkeypatch.setattr(core, "LATER_CHUNK_SIZE", 100)
    data = bytes(i % 256 for i in range(250))

    def youtube(request: httpx.Request) -> httpx.Response:
        start, end = (int(x) for x in request.headers["range"].removeprefix("bytes=").split("-"))
        if request.url.host == "old" and start >= 100:
            return httpx.Response(403)
        end = min(end, len(data) - 1)

        async def body():
            yield data[start:end + 1]

        return httpx.Response(206, content=body(), headers={"content-range": f"bytes {start}-{end}/{len(data)}"})

    real_client = httpx.AsyncClient
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: real_client(transport=httpx.MockTransport(youtube)))
    resolved: list[bool] = []

    def stream(self, song_id: str, fresh: bool = False, level: int = 1, retry: bool = False) -> core.StreamInfo:
        resolved.append(fresh)
        return core.StreamInfo(f"https://{'new' if fresh else 'old'}/a", core.time.time() + 3600, "audio/mp4", None)

    monkeypatch.setattr(core.YtmCore, "stream", stream)
    client = TestClient(create_app(core.YtmCore(), key="k"))

    response = client.get("/songs/ytm:abc/audio", headers={"Authorization": "Bearer k", "Range": "bytes=0-"})
    assert response.status_code == 206
    assert response.content == data
    assert resolved == [False, True]


def _cut_off(monkeypatch, links: list[str], range_: str, blocked: bool = False):
    """YouTube refuses the "usual" player's links past byte 100; [links]: whose link each lookup gives."""
    monkeypatch.setattr(core, "CHUNK_SIZE", 100)
    monkeypatch.setattr(core, "LATER_CHUNK_SIZE", 100)
    data = bytes(i % 256 for i in range(250))

    def youtube(request: httpx.Request) -> httpx.Response:
        start, end = (int(x) for x in request.headers["range"].removeprefix("bytes=").split("-"))
        if request.url.host == "usual" and start >= 100:
            return httpx.Response(403)
        end = min(end, len(data) - 1)

        async def body():
            yield data[start:end + 1]

        return httpx.Response(206, content=body(), headers={"content-range": f"bytes {start}-{end}/{len(data)}"})

    real_client = httpx.AsyncClient
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: real_client(transport=httpx.MockTransport(youtube)))
    asked: list[bool] = []

    def stream(self, song_id: str, fresh: bool = False, level: int = 1, retry: bool = False) -> core.StreamInfo:
        asked.append(fresh)
        if blocked and fresh:
            raise core.Blocked("bot check")
        return core.StreamInfo(f"https://{links[min(len(asked), len(links)) - 1]}/a", core.time.time() + 3600, "audio/mp4", None)

    monkeypatch.setattr(core.YtmCore, "stream", stream)
    client = TestClient(create_app(core.YtmCore(), key="k"))
    return client.get("/songs/ytm:abc/audio", headers={"Authorization": "Bearer k", "Range": range_}), data, asked


def test_audio_waits_for_the_other_players_link_when_the_fresh_one_is_cut_off_too(monkeypatch):
    # 2026-12-28: the fresh link won the race but was the usual player's again, and refused
    # again; the TV player's came 5 s later, after the download had given up.
    response, data, asked = _cut_off(monkeypatch, ["usual", "usual", "tv"], "bytes=0-")
    assert response.content == data
    assert asked == [False, True, True]


def test_audio_from_past_the_cut_off_waits_for_the_other_players_link_too(monkeypatch):
    response, data, asked = _cut_off(monkeypatch, ["usual", "usual", "tv"], "bytes=150-")
    assert response.status_code == 206 and response.content == data[150:]
    assert asked == [False, True, True]


def test_audio_gives_up_after_two_fresh_links(monkeypatch):
    response, data, asked = _cut_off(monkeypatch, ["usual"], "bytes=0-")
    assert response.content == data[:100]
    assert asked == [False, True, True]


def test_audio_stops_cleanly_when_the_bot_check_comes_halfway(monkeypatch):
    response, data, asked = _cut_off(monkeypatch, ["usual"], "bytes=0-", blocked=True)
    assert response.content == data[:100]
    assert asked == [False, True]
