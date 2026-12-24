# Architecture

> Status: built this way (milestones 1–4 and much of 5). The *history & graph service*
> below has the listening history and the song graph (`server/.../History.kt`, `SongGraph.kt`);
> recap isn't built yet.

## Tech stack

| Part | Choice |
|------|--------|
| Backend / host core | **Kotlin** (JVM), shared by the Linux server and the Android app |
| Frontend | **Svelte + Tailwind + TypeScript**, built as a static SPA |
| Android app | Kotlin app with a **WebView** that loads the same frontend |
| Web client | The same frontend, served by the server |
| YouTube Music source | **Python** (`ytmusicapi` + `yt-dlp`), see [ytm-module.md](sources/ytm-module.md) |
| Database | **SQLite** or **PostgreSQL** on the server, SQLite on Android, see [storage.md](storage.md) |

**Goal:** maximise code sharing.

- **One frontend** (Svelte SPA) for the browser and the Android WebView. It is served by
  the server, or by the phone host to LAN clients, and bundled in the APK.
- **One host core** in Kotlin (rooms, queue, ordering, permissions, sync) that runs on
  both the server and Android. A JVM-friendly HTTP/WebSocket stack such as Ktor
  can run in both places.
- **Shared protocol types**: Kotlin classes are the source of truth and TypeScript types
  are generated from them (see [protocol](protocol/protocol.md)).

## Distribution

YTMP is made for a **small group of friends**, not for the general public.

- Source code and releases are on **GitHub**. The Android APK is installed from GitHub
  Releases, not from the Play Store.
- There is **no official server**. Anyone who wants a server self-hosts one.

## Deployment shapes

```
1) Server-hosted
   Browser clients ──► Linux server (host + web UI) ──► YTM service (Python)
   (play the audio)                                └──► outputs (Sonos, Chromecast, … if on the same network)

2) Phone-hosted (LAN)
   Browser / Android clients ──(LAN)──► Android host ──► on-device YTM source
                                                     └──► outputs

3) Solo
   Android host ⇄ its own client, local only
```

## Main components

- **Host core**: rooms, queue and ordering, permissions, playback control
- **Client protocol**: real-time sync between host and clients (queue updates, playback state)
- **Web UI**: shared frontend (browser + Android WebView)
- **Source modules**: see [modules.md](sources/modules.md)
- **Output modules**: see [modules.md](sources/modules.md)
- **Account service** (on the auth server): accounts, room transfer, playlists, role templates,
  linked YouTube accounts and media servers (see [auth](auth.md))
- **History & graph service** (on the auth server): listening history, recap, song graph,
  radio generation

## Urgency

Work on a source (YouTube, through the module) goes in one order everywhere: on the server,
the desktop app and the phone. New code that asks YouTube for something picks its level.

1. **Now**: a song someone is waiting to hear (tapped, or the room is stuck on it).
2. **Looking**: what someone is looking at or tapping: search, a page, lyrics, likes.
3. **Soon**: the next song, looked up early. It moves up to *now* once it has to play.
4. **Background**: nobody waits: filling the song cache, the radio crawl, imports, saved playlists.

In code: `Urgency` in `core/PlaybackFirst.kt`, set with `withContext(Urgency.SOON) { … }`
(`BackgroundWork` is `Urgency.BACKGROUND`); a stream lookup without one counts as *now*, other
work as *looking*. The host sends it with each stream lookup (`?urgency=`, `RemoteSourceModule`);
the module gives the server's two JavaScript engines (`deno.py`) to the most urgent lookup
first, races a second player only for *now* and *looking*, and pauses *background* longer
after YouTube's bot check ([ytm-module](sources/ytm-module.md#urgency-and-racing-a-second-player-)).
The phone runs its Python work in this order (`PlaybackFirst`: work waits while more urgent
work runs, at most 8 s). The web app's own module gets `?urgency=soon` for its next song.

Up to 0.61 there were two levels on the phone only, and the next-song lookup counted as *now*:
search, lyrics and likes waited ~5 s at every song's start (see [debugging](debugging.md#lessons)).

## Staying up

What keeps a server running when something goes wrong, and where it is:

- **Hangs:** `server/Watchdog.kt` asks the database, the coroutine threads and its own
  `/api/health` every minute; when one hasn't answered for 10 minutes it logs every thread and
  stops, so Docker starts it again. The module has the same (`ytm-module/ytmp_ytm/watchdog.py`:
  its event loop and lookup threads). On in Docker, else only with `YTMP_WATCHDOG` /
  `YTMP_YTM_WATCHDOG` = `on`. Why 10 minutes is next to the number.
- **Out of memory:** `-XX:+ExitOnOutOfMemoryError` and a memory limit per container
  (`deploy/docker-compose.yml`, the `pot` helper too): the one that ran away restarts, not the machine.
- **One bad room or song:** saving rooms and the rooms' cleanup go on with the others when one
  fails (`RoomManager`), and so does the song cache's genre lookup (`SongCache.genreLoop`). A
  command that fails answers with an error instead of dropping the connection (`Room.handle`).
- **Oversized input:** room messages at most 8 MB (`maxFrameSize`), JSON bodies at most 32 MB
  (`JsonBodyLimit` in `host/Application.kt`); uploads stream to disk and are left out.
- **A full disk:** the server's song cache leaves 1 GB free (`keepFreeBytes`) for the database and logs.
- **Long database work:** the song graph's rebuild reads on a connection of its own (see
  [storage](storage.md#song-graph)), so the shared one isn't held for all of it.
- **A damaged database:** a backup every night, the last 7 kept (`Backups.startNightly`).
- **Stopping:** rooms are saved on stop; Docker gives it 30 seconds (`stop_grace_period`).

## Where things are in the code

Where a new feature usually goes, so it lands next to what it's like.

**A room** (`core/`): `Room.kt` is the one entry point: the lock, the commands (`execute`), what
plays next and the playback. The parts that stand on their own are next to it, each used with
the room locked: `Member`, `RoomRoles` (permissions, Discord-style ranking, editing roles),
`FairOrder`, `QueueLimits`, `SkipVote`, `PlaybackClock` and `StartTogether`, `RoomOutputs`
(speakers and TVs), `Autoplay`. A new command: a `Command` in `protocol/`, a branch in
`Room.execute` (with its permission check), and the events it emits. `RoomManager` keeps the
rooms; their radio comes from a `RoomRadio` (YTM's, the owner's, the song graph mixed in by
`RadioMix.kt`), and the host hears about them through `RoomHooks`.

**Room events** reach clients as `Event`s, applied by `RoomState.apply` (`protocol/.../RoomEvents.kt`,
for the app) and `applyEvent` (`frontend/src/lib/roomEvents.ts`). A new event goes in both;
neither compiles until it's handled. Tests check that clients get the host's room
(`RoomTest`), and that the web app gets the same from the same events (`roomEvents.test.ts`,
its data written by `YTMP_WRITE_FIXTURES=1 ./gradlew :core:test --tests '*RoomTest*'`).

**The host's HTTP side** (`host/`): `ytmpModule(rooms, sources, options)` in `Application.kt`.
What a host offers is a `HostSources` (search, pages, lyrics, audio, downloads, local music,
your YouTube Music, the song graph), how it behaves a `HostOptions`. Routes are in files by area:
`RoomRoutes` (`/api/host`, rooms, `/ws`), `CatalogRoutes` (search, pages, Local, audio),
`PersonalRoutes` (`/api/me`), `ScreenRoutes` (party screens); what they share (who a request is,
its YouTube Music) is `HostContext`. The server adds its own routes (accounts, history, room
sync, the admin page in `AdminApi.kt`) through `extraApi`. A server setting the admin page can
change goes in `ServerSettings.kt` (`ServerSettingValues` in `protocol/`) and is put to work
in `settings.apply` in the server's `Main.kt`.

**Importing playlists** (`host/`): a reader per kind of import (`SpotifyExport.kt`) gives
lists of items; `PlaylistConverter` keeps them as jobs, looks them up with `ConvertMatcher`
and writes them to YouTube Music; the routes are `ConvertRoutes` (`/api/me/convert`). A new
import source is a reader; a new place to put playlists a branch in `PlaylistConverter.write`
(see [playlist converter](sources/playlist-converter.md)).

**Songs' audio** (`host/`): sources are wrapped, in front of YouTube Music: `LocalMusic`
(`local:` songs) and the song cache `SongCache` (cached and downloaded songs), each with a
`streams` (what rooms play), an `audio` (the `/api/audio` route) and for local music a
`radio` and `catalog`. A host sets them up in that order (server `Main.kt`, phone `LocalHost.kt`).

**Speakers and TVs** (`host/`): an `OutputDriver` per kind. Devices that each play a room by
themselves extend `DeviceDriver` and only give a `DeviceSession` (keep one device in step with
the room); `ZoneOutputs` has its own loop on `RoomFollowingDriver`. A host lists its drivers once
in `OutputDrivers` (server `Main.kt`, phone `LocalHost.kt`).

**The desktop app** (`desktop/`): the window, media keys and updater in Rust (`src-tauri/`),
which also starts and watches the Python module and this computer's host (`module.rs`) and
passes the window's `ytmphost://` requests to the host (`host_request` in `main.rs`). The host is
`desktop/host/` (`DesktopHost.kt`: the shared `host/` code wired like the phone's
`LocalHost.kt`, without rooms or accounts); something for the desktop only (a setting, a
library) goes there, and the web app reaches it through `lib/computer.svelte.ts`.

**The web app** (`frontend/src/`): the room page (`routes/room/[code]/+page.svelte`) shows one
page of the stack (`lib/pageStack.svelte.ts`: a new kind of page is a `View`) and at most one
sheet, menu or dialog (`sheet`). Song lists use `SongList.svelte`; what tap, swipe and hold do
is `RowGestures` (`lib/gestures.svelte.ts`; a tap on a song outside a list is `tapSong`), and the actions themselves with their messages are
`lib/songActions.ts`. On album and playlist pages `SongList` gets `playFrom`: the menu's *Play
from here*, or a tap in an empty room (no current song, nothing queued: `pageTap` in `lib/gestures.svelte.ts`, with the
`tapPlaysFromHere` setting), calls `PlayAllButtons.playFrom(index)`,
the page's *Play* from that song on (the same limit and ask-first, then `playList` in
`lib/songActions.ts`: `PlayNow` for the song and, with the queue empty, `AutoplaySongs` for the
rest, else `AddSongs` `next`; no command of its own). The song menu is `SongMenu.svelte`: each action it can show for a song
goes under its id, and `arrange` in `lib/songMenu.svelte.ts` lays them out as set in
*Settings → Song menu* (a new action: an id in `MENU_ACTIONS` and `DEFAULT_ITEMS`). A new setting
goes in `settings` in `lib/settings.svelte.ts` (a `Setting`: it follows your account and can be
kept different on a device; `Choice` and `Toggle` in `components/settings/` show it with the
phone icon), or in `saved` (`lib/storage.ts`) when it only makes sense on one device. Its page
in Settings is in `SettingsScreen.svelte`; a room's own settings in `RoomSections.svelte`.
The settings search finds a new setting by itself: it shows every page at once (the `body`
snippet in `SettingsScreen.svelte`) and `lib/settingsSearch.ts` keeps the rows whose words
match. A row is found by its name (`Toggle`, `Choice`, `CountList`, or a custom row's
`<p class="font-medium">`): the biggest part around it with no other name in it, so a
custom row needs a wrapper of its own around its name, hint and controls. `data-search-keep`
(the room's Save bar) shows with any match. Pictures: `thumbUrl` (`lib/images.svelte.ts`)
picks the size to load; a big one goes through `components/Picture.svelte` with `smallUrl`, which
shows the ~120 px version first (the one lists and the player bar load) and swaps in the sharp
one once it's loaded and decoded. Calls to the host are in `lib/api.ts`, to your account's server in
`lib/account.ts` and `lib/listening.svelte.ts`.
A new version on the host: SvelteKit sees that `_app/version.json` changed (on focus, every
10 minutes, and when the room's WebSocket reconnects), and `lib/appUpdate.svelte.ts` reloads
the page at a calm moment: not typing, and not with *Play here* on, unless the browser's
autoplay policy (`lib/autoplay.ts`) lets the reloaded page play on; then the player reloads it
when the next song starts and the room page switches *Play here* back on (`appUpdate.resumes`). The host serves `index.html` and `version.json` with `no-cache`
and the hashed files under `_app/immutable/` for a year (`webApp` in `host/.../Application.kt`).

Search's own sections are in `SearchResults.svelte`, an artist page's in `ArtistView.svelte`:
`lib/sectionOrder.svelte.ts` is the order of a page's sections, one `SectionOrder` per page
(`searchOrder`, `artistOrder`, each with its setting; a new section type: an entry in its list
where it belongs by default, and the order a user saved gets it from there; a key without an
entry goes last). `components/settings/SectionOrderList.svelte` is its settings list.
`lib/librarySearch.svelte.ts` has the matches in your library (`find` for search, `ofArtist`
for an artist page: by artist ID, by name only for a credit without one). That one only uses what the app already fetches: `getLibrary` and Liked music
(`getPlaylist('LM')` and its parts, paced), kept in IndexedDB by `lib/keptLiked.ts`, so a search
costs no extra requests (nor does an artist page); on the Library tab the search bar (`libraryBar` on the room page)
opens the same results with `library` set on the search page.

**The YouTube Music module** (`ytm-module/ytmp_ytm/`): `core.py` talks to YouTube Music and
yt-dlp, `parse.py` turns its answers into YTMP's songs and pages, `http.py` is the HTTP API.

**The desktop app** (`desktop/`, see [desktop app](apps/desktop-app.md)): a Tauri shell in
`src-tauri/src/` (`main.rs`: the window on the server, the setup page in `setup/`, the
`window.YtmpDesktop` bridge and its commands, updates; `module.rs`: starting the YouTube
Music module and forwarding the page's requests to it). Something the web app needs from the
app is a command there (added to `build.rs`'s list and the server's capability in
`open_server`) and a function on `YtmpDesktop` (`DesktopApp` in `frontend/src/lib/ownModule.svelte.ts`).

## Web app as an installable app

`frontend/static/manifest.webmanifest` and the icons (`icon-192.png`, `icon-512.png`,
`icon-maskable-512.png`) make it installable; `src/service-worker.ts` (registered by hand in
`src/routes/+layout.svelte`, only in a browser on https) keeps the app's own files
(`immutable` and `assets` of `$app/manifest`, in a cache named after the build) and answers
the page from the host first, from the cache when it can't be reached. It never touches
`/api`, `/ws` or audio. The host already sends everything but `_app/immutable/` as `no-cache`,
so a new service worker is picked up at once and an update reloads open pages as before.
