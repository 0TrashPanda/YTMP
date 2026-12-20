#!/usr/bin/env python3
"""Looks for messy YouTube Music answers: pages that break the module or come out odd.

    ytm-module/.venv/Scripts/python tools/ytm-mess-hunt.py [--budget 200] [--signed-in]

Read-only: only requests that read (search, pages, Up next, suggestions, the account's name)
are sent; anything that could change an account (likes, playlist edits, subscriptions, history)
is refused before it leaves this computer. At most --budget requests, 2-3 seconds apart, and it
stops at the first sign of YouTube's bot check.

--signed-in asks for your music.youtube.com cookie (hidden as you paste it; or YTMP_YTM_COOKIE).
It is only kept in memory: the saved pages never hold request headers (keep.py).

What it saves goes to ~/.cache/ytmp/mess-hunt/<time>/, outside the repo: signed-in pages show
your library and history, so they don't go into the repo as they are. Every call is kept in
all/: the pages YouTube sent (keep.py's format, replayable in ytm-module/tests) and what the
module made of them; summary.json lists what was odd about each.

What counts as odd: an error or a fallback warning; no title or name, an empty section, a song
without artists, no thumbnails, something listed twice, None in a list; an answer that doesn't
fit the protocol's types (frontend/src/lib/protocol.gen.ts); and what the module left out of
YouTube's answer (cards it couldn't read, things it took out as listed twice).
"""

from __future__ import annotations

import argparse
import getpass
import json
import logging
import os
import random
import sys
import threading
import time
import types
from collections import Counter
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO / "ytm-module"))

from ytmusicapi import YTMusic  # noqa: E402

from ytmp_ytm import core, keep, parse  # noqa: E402

# What may be sent: requests that only read.
READS = {"search", "browse", "next", "music/get_search_suggestions", "account/account_menu"}
YTM_DOMAIN = "https://music.youtube.com"


class Stop(Exception):
    """The budget is used up, or YouTube showed its bot check."""


class Guard:
    """Every request goes through here: refused if it isn't a read, spaced out, counted."""

    def __init__(self, budget: int):
        self.budget = budget
        self.sent = 0
        self.refused: list[str] = []
        self.stopped: str | None = None
        self._last = 0.0
        # What is being looked up, for the progress line.
        self.doing = "signing in"
        # Pages ask for several things at once (threads): one at a time through here, spaced out.
        self._lock = threading.Lock()

    def _wait(self) -> None:
        with self._lock:
            if self.stopped:
                raise Stop(self.stopped)
            if self.sent >= self.budget:
                self.stopped = "budget used up"
                raise Stop(self.stopped)
            pause = random.uniform(2.0, 3.0) - (time.monotonic() - self._last)
            if pause > 0:
                time.sleep(pause)
            self._last = time.monotonic()
            self.sent += 1
            print(f"\r  request {self.sent}/{self.budget} {self.doing[:50]:50}", end="", flush=True)

    def _bot(self, text: str) -> None:
        low = text.lower()
        if "not a bot" in low or "http 429" in low or "unusual traffic" in low:
            self.stopped = f"bot check: {text[:120]}"
            raise Stop(self.stopped)

    def install(self) -> None:
        post, get = YTMusic._send_request, YTMusic._send_get_request
        guard = self

        def send(ytm, endpoint, body, *args, **kwargs):
            if endpoint not in READS:
                guard.refused.append(endpoint)
                raise PermissionError(f"refused (not a read): {endpoint}")
            guard._wait()
            try:
                return post(ytm, endpoint, body, *args, **kwargs)
            except Exception as e:
                guard._bot(str(e))
                raise

        def send_get(ytm, url, *args, **kwargs):
            # Only YouTube Music's own page (for the visitor ID); not the history/stats links.
            if not url.startswith(YTM_DOMAIN) or "/api/stats" in url:
                guard.refused.append(url.split("?")[0])
                raise PermissionError(f"refused (not a read): {url.split('?')[0]}")
            guard._wait()
            response = get(ytm, url, *args, **kwargs)
            guard._bot(f"HTTP {response.status_code} " + response.text[:2000] if response.status_code >= 400 else "")
            return response

        YTMusic._send_request = send
        YTMusic._send_get_request = send_get


class Warnings(logging.Handler):
    """The module's warnings during one call (a page read with a fallback, a kept page)."""

    def __init__(self):
        super().__init__(logging.WARNING)
        self.seen: list[str] = []

    def emit(self, record):
        self.seen.append(record.getMessage()[:200])


def odd(value, path="$", found=None) -> list[str]:
    """What looks wrong in a page as the module returns it."""
    found = [] if found is None else found
    if isinstance(value, dict):
        for key in ("title", "name"):
            if key in value and not (isinstance(value[key], str) and value[key].strip()):
                found.append(f"no {key}: {path}")
        if "items" in value and value["items"] == []:
            found.append(f"empty section: {path}")
        # Podcast episodes have their show instead of artists.
        if "artists" in value and "durationMs" in value and not value["artists"] and not value.get("podcast"):
            found.append(f"song without artists: {path}")
        if "thumbnails" in value and value["thumbnails"] == []:
            found.append(f"no thumbnails: {path}")
        for k, v in value.items():
            odd(v, f"{path}.{k}", found)
    elif isinstance(value, list):
        keys = Counter()
        for i, v in enumerate(value):
            if v is None:
                found.append(f"None in list: {path}[{i}]")
            elif isinstance(v, dict):
                ident = v.get("id") or (v.get("song") or {}).get("id")
                if ident:
                    keys[(v.get("kind"), ident)] += 1
            odd(v, f"{path}[{i}]", found)
        found += [f"twice: {path} {k}" for k, n in keys.items() if n > 1]
    return found


def kind_of(issue: str) -> str:
    return issue.split(":")[0]


class Protocol:
    """The protocol's types (frontend/src/lib/protocol.gen.ts, generated from the Kotlin classes):
    what the server accepts from the module. A small reader for the TypeScript it generates."""

    # What each lookup returns (its name before the first "-").
    PAGES = {"home": "HomePage", "library": "HomePage", "search": "SearchPage", "artist": "ArtistPage",
             "album": "AlbumPage", "playlist": "PlaylistPage", "liked": "PlaylistPage", "podcast": "PodcastPage",
             "lyrics": "Lyrics", "radio": "Song[]", "genres": "GenreList"}

    def __init__(self, path: Path):
        import re
        text = path.read_text(encoding="utf-8")
        self.types: dict[str, object] = {}
        for name, body in re.findall(r"^export interface (\w+) \{\n(.*?)^\}", text, re.M | re.S):
            self.types[name] = {f: t.strip() for f, t in re.findall(r"^\s+(\w+): (.+);$", body, re.M)}
        for name, expr in re.findall(r"^export type (\w+) =\s*(.+?);$", text, re.M | re.S):
            self.types[name] = " ".join(expr.split()).lstrip("| ").strip()
        # Fields the Kotlin classes give a default (`val x: T = …`): the module may leave them out.
        self.defaults: set[tuple[str, str]] = set()
        for kt in (REPO / "protocol/src/main/kotlin").rglob("*.kt"):
            source = kt.read_text(encoding="utf-8")
            for m in re.finditer(r"class (\w+)\(", source):
                # Its parameters: up to the parenthesis that closes this one.
                depth, end = 1, m.end()
                while depth and end < len(source):
                    depth += {"(": 1, ")": -1}.get(source[end], 0)
                    end += 1
                params = source[m.end():end - 1]
                self.defaults |= {(m.group(1), f) for f in re.findall(r"va[lr] (\w+): [^\n,]*?(?:<[^\n]*?>)?\?? = ", params)}

    @staticmethod
    def _split(expr: str) -> list[str]:
        """The alternatives of a union, outside parentheses and <>."""
        parts, depth, cur = [], 0, ""
        for ch in expr:
            depth += ch in "(<"
            depth -= ch in ")>"
            if ch == "|" and depth == 0:
                parts.append(cur.strip())
                cur = ""
            else:
                cur += ch
        return parts + [cur.strip()]

    def check(self, what: str, value) -> list[str]:
        expected = self.PAGES.get(what.split("-")[0])
        return self._check(expected, value, "$") if expected else []

    def _check(self, expr: str, value, path: str) -> list[str]:
        alts = self._split(expr)
        if len(alts) > 1:
            if value is None and "null" in alts:
                return []
            alts = [a for a in alts if a != "null"]
            if all(a.startswith('"') for a in alts):
                return [] if f'"{value}"' in alts else [f"protocol: {path}: expected one of {expr}, got {value!r}"[:200]]
            # A union of interfaces with a literal `kind`: the one this value says it is.
            kinds = {self.types[a]["kind"].strip('"'): a for a in alts if isinstance(self.types.get(a), dict) and "kind" in self.types[a]}
            if kinds and isinstance(value, dict):
                if value.get("kind") not in kinds:
                    return [f"protocol: {path}.kind: unknown kind {value.get('kind')!r}"]
                return self._check(kinds[value["kind"]], value, path)
            tries = [self._check(a, value, path) for a in alts]
            return min(tries, key=len) if tries else [f"protocol: {path}: expected {expr}"]
        t = alts[0]
        if t.endswith("[]"):
            if not isinstance(value, list):
                return [f"protocol: {path}: expected a list ({t}), got {type(value).__name__}"]
            inner = t[:-2].strip("()")
            return [i for n, v in enumerate(value) for i in self._check(inner, v, f"{path}[{n}]")]
        if t == "string":
            return [] if isinstance(value, str) else [f"protocol: {path}: expected a string, got {type(value).__name__}"]
        if t == "number":
            ok = isinstance(value, (int, float)) and not isinstance(value, bool)
            return [] if ok else [f"protocol: {path}: expected a number, got {type(value).__name__}"]
        if t == "boolean":
            return [] if isinstance(value, bool) else [f"protocol: {path}: expected true/false, got {type(value).__name__}"]
        if t == "null":
            return [] if value is None else [f"protocol: {path}: expected null"]
        if t.startswith('"'):
            return [] if value == t.strip('"') else [f"protocol: {path}: expected {t}, got {value!r}"[:200]]
        if t.startswith("Record<"):
            inner = t[t.index(",") + 1:-1].strip()
            if not isinstance(value, dict):
                return [f"protocol: {path}: expected an object"]
            return [i for k, v in value.items() for i in self._check(inner, v, f"{path}.{k}")]
        known = self.types.get(t)
        if isinstance(known, str):
            return self._check(known, value, path)
        if isinstance(known, dict):
            if not isinstance(value, dict):
                return [f"protocol: {path}: expected {t}, got {type(value).__name__}"]
            found = []
            for field_, ftype in known.items():
                if field_ not in value:
                    if (t, field_) not in self.defaults:
                        found.append(f"protocol: {path}: no {field_} ({t} needs it)")
                else:
                    found += self._check(ftype, value[field_], f"{path}.{field_}")
            return found
        return []  # unknown, any: not checked


class Dropped:
    """What the module leaves out of YouTube's answer: cards it can't read (a parse function
    returning None) and things it takes out as listed twice (parse.once)."""

    READERS = ("search_item", "home_item", "song_from_search", "song_from_watch", "library_playlist",
               "library_podcast", "episode_song")

    def __init__(self):
        self.seen: list[str] = []
        self._lock = threading.Lock()

    def install(self, parse) -> None:
        for name in self.READERS:
            original = getattr(parse, name)

            def reader(*args, _name=name, _original=original, **kwargs):
                result = _original(*args, **kwargs)
                if result is None and args and isinstance(args[0], dict):
                    card = args[0]
                    label = card.get("title") or card.get("name") or card.get("resultType") or "?"
                    with self._lock:
                        self.seen.append(f"dropped: {_name} left out a card ({str(label)[:60]!r}, keys {sorted(card)[:12]})")
                return result

            setattr(parse, name, reader)
        once = parse.once

        def counted_once(items, *args, **kwargs):
            result = once(items, *args, **kwargs)
            if len(result) < len(items):
                with self._lock:
                    self.seen.append(f"dropped twice-listed: {len(items) - len(result)} of {len(items)}")
            return result

        parse.once = counted_once


def found_ids(value, into: dict[str, list[str]]) -> None:
    """Artists, albums, playlists, podcasts and songs a page links to, to visit next."""
    if isinstance(value, dict):
        kind = value.get("kind")
        if kind in ("artist", "album", "playlist", "podcast", "single", "ep") and isinstance(value.get("id"), str):
            into.setdefault("album" if kind in ("single", "ep") else kind, []).append(value["id"])
        if kind == "song" and isinstance(value.get("song"), dict) and value["song"].get("id"):
            into.setdefault("song", []).append(value["song"]["id"])
        for v in value.values():
            found_ids(v, into)
    elif isinstance(value, list):
        for v in value:
            found_ids(v, into)


QUERIES = [
    "Various Artists", "lofi hip hop", "嵐", "Сплин", "Fairuz", "Ilaiyaraaja", "white noise",
    "nightcore", "untitled", "a", "Mozart Requiem", "live 1977", "true crime podcast", "Stromae",
    "BTS", "remix", "🙂", "Ludovico Einaudi",
]
REGIONS = [("ja", "JP"), ("hi", "IN"), ("pt", "BR")]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--budget", type=int, default=200)
    ap.add_argument("--signed-in", action="store_true")
    ap.add_argument("--out", type=Path, default=Path.home() / ".cache/ytmp/mess-hunt" / time.strftime("%Y%m%d-%H%M%S"))
    args = ap.parse_args()

    cookie = None
    if args.signed_in:
        cookie = os.environ.get("YTMP_YTM_COOKIE") or getpass.getpass("Your music.youtube.com cookie (hidden): ").strip()
        if "__Secure-3PAPISID=" not in cookie:
            print("That doesn't contain YouTube Music's sign-in cookies.")
            return 2

    args.out.mkdir(parents=True, exist_ok=True)
    keep.keep_in(str(args.out))
    keep.MAX_FILES = 10_000
    guard = Guard(args.budget)
    guard.install()
    warnings = Warnings()
    logging.getLogger("ytmp_ytm").addHandler(warnings)
    # Every request of a call, also from the threads a page uses (keep.py keeps them per thread).
    keep._seen = types.SimpleNamespace()
    keep._KEEP_LAST = 1000
    protocol = Protocol(REPO / "frontend/src/lib/protocol.gen.ts")
    dropped = Dropped()
    dropped.install(parse)
    every = args.out / "all"
    every.mkdir(exist_ok=True)

    anon = core.YtmCore()
    me = None
    summary: list[dict] = []
    todo: dict[str, list[str]] = {}
    done: set[tuple[str, str]] = set()

    def look(what: str, ident: str, call) -> object | None:
        if (what, ident) in done:
            return None
        done.add((what, ident))
        guard.doing = f"{what} {ident}".strip()
        keep.start()
        warnings.seen.clear()
        dropped.seen.clear()
        entry = {"what": what, "id": ident}
        result = None
        try:
            result = call()
            issues = odd(result) + protocol.check(what, result)
        except Stop:
            raise
        except Exception as e:
            # The module may turn a Stop into its own error: still a stop, not YouTube's mess.
            if guard.stopped:
                raise Stop(guard.stopped) from e
            issues = [f"error: {type(e).__name__}: {str(e)[:160]}"]
        issues += [f"warning: {w}" for w in warnings.seen] + dropped.seen
        # Every page is kept (on this computer), the odd ones marked in summary.json.
        safe = "".join(c if c.isalnum() or c in "-_" else "_" for c in ident)[:40]
        name = f"{len(summary):03}-{what}-{safe}.json"
        (every / name).write_text(json.dumps(
            {"what": what, "id": ident, "error": "; ".join(issues[:3]), "issues": issues,
             "pages": list(getattr(keep._seen, "pages", None) or []), "result": result},
            ensure_ascii=False, default=str), encoding="utf-8")
        entry["file"] = name
        if issues:
            entry["issues"] = issues
        summary.append(entry)
        print(f"\r[{guard.sent:3}/{guard.budget}] {what:10} {'-' if not issues else ', '.join(sorted({kind_of(i) for i in issues}))}", flush=True)
        if result is not None:
            found_ids(result, todo)
        return result

    def take(kind: str, n: int) -> list[str]:
        ids = [i for i in dict.fromkeys(todo.get(kind, [])) if (kind, i) not in done]
        random.shuffle(ids)
        return ids[:n]

    try:
        if cookie:
            me = anon.signed_in_as(cookie)
            cookie = None
            home = look("home-me", "", lambda: me.home(personal=True))
            # Playlists on your own Home can be yours only (Replay Mix, your recap): opened signed in.
            mine: dict[str, list[str]] = {}
            found_ids(home, mine)
            for pid in mine.get("playlist", [])[:4]:
                look("playlist-me", pid, lambda pid=pid: me.playlist(pid, personal=True))
            look("library", "", me.library)
            look("history", "", me.history)
            look("own-lists", "", me.own_playlists)
            look("liked", "LM", lambda: me.playlist("LM", personal=True))
            look("episodes", "", me.new_episodes)
            for q in ("chill", "podcast"):
                look("search-me", q, lambda q=q: me.search(q, personal=True))
            for pid in take("playlist", 8):
                look("playlist-me", pid, lambda pid=pid: me.playlist(pid, personal=True))
            for pid in take("podcast", 4):
                look("podcast-me", pid, lambda pid=pid: me.podcast(pid, personal=True))
            for sid in take("song", 2):
                look("radio-me", sid, lambda sid=sid: me.radio(sid, personal=True))

        look("home", "", anon.home)
        look("genres", "", anon.genres)
        for q in QUERIES:
            look("search", q, lambda q=q: anon.search(q))
        for lang, loc in REGIONS:
            region = core.YtmCore(language=lang, location=loc)
            look(f"home-{loc}", "", region.home)
            look(f"search-{loc}", "music", lambda r=region: r.search("music", type="songs"))
        # Then what those pages link to, round after round, until the budget is used up.
        while True:
            before = guard.sent
            for aid in take("artist", 6):
                look("artist", aid, lambda aid=aid: anon.artist(aid))
            for aid in take("album", 5):
                look("album", aid, lambda aid=aid: anon.album(aid))
            for pid in take("playlist", 4):
                look("playlist", pid, lambda pid=pid: anon.playlist(pid))
            for pid in take("podcast", 3):
                look("podcast", pid, lambda pid=pid: anon.podcast(pid))
            for sid in take("song", 2):
                look("radio", sid, lambda sid=sid: anon.radio(sid))
                look("lyrics", sid, lambda sid=sid: anon.lyrics(sid))
            if guard.sent == before:
                break
    except Stop as e:
        print(f"\nStopped: {e}")
    finally:
        counts = Counter(kind_of(i) for s in summary for i in s.get("issues", []))
        (args.out / "summary.json").write_text(json.dumps(
            {"sent": guard.sent, "stopped": guard.stopped, "refused": guard.refused, "counts": counts, "calls": summary},
            indent=1, ensure_ascii=False), encoding="utf-8")
        print(f"\n{guard.sent} requests, {sum(1 for s in summary if s.get('issues'))} of {len(summary)} pages odd")
        for kind, n in counts.most_common():
            print(f"  {n:4}  {kind}")
        if guard.refused:
            print(f"Refused (not reads): {sorted(set(guard.refused))}")
        print(f"Saved in {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
