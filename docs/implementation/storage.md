# Storage

## Database

The server database is **configurable**: **SQLite** (default) or **PostgreSQL**.

```toml
[database]
type = "sqlite"                    # sqlite | postgres
path = "/var/lib/ytmp/ytmp.db"     # sqlite
# url = "postgresql://ytmp@localhost/ytmp"   # postgres
```

- SQLite is the default, because it's one file with no extra service and backups are easy.
  It's plenty for a group of friends.
- PostgreSQL is for people who already run it, or want it.
- To support both, queries stay in portable SQL, with no database-specific features. So far
  that is plain JDBC through one connection (`server/.../Database.kt`), with a small
  migration list of its own: a `schema_version` table and numbered steps that run in order
  on start. A SQL library (Exposed, jOOQ) or Flyway can still come later if queries grow.

### Tables so far

| Table | What |
|-------|------|
| `rooms` | One row per room, its state as JSON (see *Rooms* below) |
| `accounts` | `id`, `username` (unique, lowercase), `display_name`, `password_hash` (PBKDF2-SHA256), `is_admin` |
| `sessions` | Logins on the server's own pages: SHA-256 of the token, account, created / last used |
| `invites` | SHA-256 of the invite code, who made it, expiry, who used it |
| `settings` | Server values: the token signing key, the issuer name |
| `account_data` | Per account, as JSON: role template, settings (tracking, hide from others, opening rooms elsewhere, what radio learns from), the linked YouTube Music sign-in (encrypted, see `YoutubeLinks.kt`) |
| `plays` | Listening history: one row per song heard (song as JSON plus title/artists for search, when, heard ms, skipped, room, added by me, listened with as JSON, shared), indexed by account + time |
| `room_copies` | Copies of accounts' rooms that live on another host (a phone): sync ID, account, where the room lives now (`home`), epoch, room JSON, last seen. See [room sync](room-sync.md) |
| `songs`, `song_sources`, `song_edges` | The song graph, see [below](#song-graph) |
| `episode_progress` | Per account and episode: where they stopped, the length, played; for resuming in any room and the played marks (`Episodes.kt`) |
| `friends`, `friend_requests` | Friends (a row each way) and requests not answered yet (`Social.kt`) |
| `friend_groups`, `friend_group_members` | Groups of friends: name, owner; who's in them |
| `shares`, `share_recipients` | Songs shared (song as JSON, from, note, when) and who got each (through which group, put away or not) |
| `share_home_hidden` | Friends and groups whose shares someone keeps off their Home (*Show on Home* off) |

On **Android**, the app has its own local **SQLite** database (`PhoneRoomStore`) with one
table, `rooms`, so its rooms survive restarts; other settings are in SharedPreferences.
Planned there: the local copy of joined rooms (for cloning) and downloads. Rooms that
belong to an account are synced to the account's server (see [room sync](room-sync.md)).

Stored on the server now: accounts, role templates, rooms (server-hosted, plus copies of
accounts' phone rooms), listening history, the song graph, linked YouTube Music sign-ins, and
friends, groups and shared songs.
Planned: room defaults and YTMP playlists.

## Rooms (implemented)

Rooms are kept across restarts on both hosts, through one interface in core (`RoomStore`):

```
rooms
  code        PRIMARY KEY
  data        -- JSON: name, owner token, visibility, participants (id, token, name),
              -- queue, last 500 history items, current song, position, last activity
  updated_at
```

- `RoomManager` loads all rooms on start and saves a room about a second after it changes
  (a burst of events is one write), every 15 s while it plays, and all rooms on shutdown.
  Store calls run one at a time, off the main thread.
- A restored room is **paused**, everyone in it is offline (they reconnect with their guest
  token), and the stream URL is resolved again on *play*. Active speakers are not restored.
- One JSON column keeps the room format free to change: new fields get a default. The room's
  history here is only for the room itself; the listening history below gets its own tables.
- Server: `JdbcRoomStore` (plain JDBC; the same SQL works on SQLite and PostgreSQL, upsert
  with `ON CONFLICT`). Phone:
  `PhoneRoomStore` (Android SQLite).

## Song graph

Built in `server/.../SongGraph.kt` (see [features](../features/music/history-and-recommendations.md#song-graph)).

### Why not a graph database?

Graph databases (Neo4j, …) are a separate service, have no SQLite-like embedded mode
that fits here, and are overkill for this size. A group of friends produces maybe
tens of thousands of songs and a few hundred thousand edges. A normal table with the
right index handles that easily.

### Tables

```
songs              -- one row per *merged* song (the graph node)
  n                 -- its number, in the order they were added: what everything else points to
  id                -- its name when ranking and in the graph view (decides between equal songs)
  match_key, duration_ms
  PRIMARY KEY (n); INDEX (the first 10 characters of match_key)

song_sources       -- the same song on different sources (merging)
  n                 -- the version's number, in the order they were added
  source_id         -- the song's ID: 'ytm:…', 'local:<library>:song:…', …
  song → songs.n
  data              -- the latest Song, compressed (PackedSongs), to put it in a radio
  updated_at
  PRIMARY KEY (n); UNIQUE (source_id); INDEX (song)

song_parts         -- what songs share, once: an artist, or an album with its cover
  n                 -- made from what's in it (a hash)
  data              -- compressed

song_edges         -- the graph: "B was played after A"
  from_song → songs.n
  to_song   → songs.n
  kind → song_edge_kinds.n
  solo_plays        -- counters, kept raw (see below)
  shared_plays
  skips
  ytm_rank          -- YTM edges: its best place in YTM's radio of from_song
  seen              -- how often; YTM edges: what the kept radios don't say (mostly 0)
  rank_sum          -- soon after: the distances added up; YTM edges: the places
  confirmed         -- imported edges: a radio also puts the two songs together (migration 10)
  updated_at        -- the last play (or YTM radio) that counted
  PRIMARY KEY (from_song, to_song, kind)
  INDEX (to_song, kind); on SQLite WITHOUT ROWID

song_edge_kinds    -- what kinds of edges there are, a few per account
  n
  scope             -- 'personal' | 'imported' | 'server' | 'ytm' | 'ytm_account' | 'radio_near'
                    --   | 'personal_near' | 'imported_near' (account: the listener)
  account_id        -- whose; '' for 'server' and 'ytm'

radio_fetches      -- every YouTube Music radio fetched, as it came (migration 9)
  id, seed, fetched_at
  way               -- 'room' | 'crawl' | 'similar'
  account_id        -- whose YouTube Music account made it; '' without an account
  reported_by       -- the account whose phone sent it; '' when the server fetched it
  songs             -- the radio's songs in order, as song_sources.n (RadioSongs)
  INDEX (seed, fetched_at)

history_imports    -- Google Takeout imports (plays.import_id points here; '' for plays in YTMP)
  id, account_id, at, plays, duplicates, first_at, last_at

graph_groups       -- the song graph's groups, kept (see "Groups" below)
  account_id        -- '' for the graph without an account
  variant           -- how it was weighed: the history setting and the tuning
  made_from, made_at -- what they were made from (rebuilds:plays and radios) and when
  song_groups       -- each song's group in the order of songs.n, with commas between (-1: none)
  PRIMARY KEY (account_id)
```

**Links radios make aren't stored.** `ytm`, `ytm_account` and `radio_near` edges follow from
`radio_fetches`, and were most of the graph. `KeptRadios` holds all radios in memory as numbers
(about 130 bytes each), and `core/RadioLinks` works out a song's links from the radios it's in when
asked for. Only what the kept radios don't say is in `song_edges`: edges from before radios were
kept. `SongGraph.eachLink` gives both together.

- **Personal graph** = rows with `scope = 'personal'` for one account.
- **Server graph** = rows with `scope = 'server'`, updated together with the personal rows
  whenever someone with tracking on plays a song. A play several accounts heard (same room,
  same start, same song) counts once: the first report of it does (`plays_room_time` index).
- **YTM edges** = `scope = 'ytm'` (made without an account, everyone's) or `'ytm_account'`
  (made with an account's YouTube Music: only that account's radios use it). The seed → its
  50 songs, whenever the server fetches a radio, a phone sends one it fetched
  (`POST /api/auth/radio-fetch`), or the radio crawl fetches one; each fetch is kept in
  `radio_fetches` first (a room's at most every 6 hours per seed and account).
- **Imported edges** = `'imported'` / `'server_imported'`: like personal and server, from
  plays imported from Takeout (`plays.import_id`), so they can be weighed apart. One that
  happened once counts `oneOff` of it until `confirmed`: a `ytm`, `ytm_account` or
  `radio_near` edge between the same two songs, either way round (`SongGraph.confirmAll` after a
  rebuild; after a play or a radio only the songs in it).
- **Soon after** = `'personal_near'` / `'imported_near'`: in one account's listening, a song
  2 or 3 songs after another in the same session (same room, gaps under 30 minutes;
  `NEAR_LISTEN`), not when either was skipped right away. `solo_plays`/`shared_plays` how often,
  `seen` all of it, `rank_sum` the distances. Built in `rebuild` and kept up in `played`.
  Seen twice or more, it also confirms a one-off imported link.
- **Close together in a radio** = `'radio_near'`: each of a radio's songs → the next 3
  (`RadioLinks.NEAR_WINDOW`), place = the later one's (for `radioDepth`), counted both ways round.
- **Solo vs. shared** listening are separate counters, so radio can use either or both.

### What counts as "played after"

From one account's history: song B follows song A when B started in the **same room**, at
most **30 minutes** after A ended, and A wasn't skipped within 30 s (that says nothing about
what comes next). Podcast episodes are left out. B skipped before half of it (or 30 s) was
heard is a **skip**; otherwise a solo or shared **play**.

### Raw counters, weights computed at query time

Edges store **counts** (plays, skips, YTM rank), not a final weight. The weight is
computed when the graph is read:

```
personal        = P · (solo + party · shared − skip · skips) · decay   (shared left out for "only solo")
imported        = P · I · (solo − skip · skips) · decay
server          = S · (solo + party · shared − skip · skips) · decay
server_imported = S · I · (solo − skip · skips) · decay
ytm(_account)   = Y(A) · max(0.2, 1 − average rank / 50) · min(2, √seen) · decay   (0 past radioDepth)
radio_near      = N · (1 − (average distance − 1) / 3) · min(2, √seen) · decay     (0 past radioDepth)
*_near (listen) = P · (I for imported) · L · (1 − (average distance − 2) / 2) · (solo + party · shared) · decay
one-off imported: × oneOff unless confirmed
decay           = 0.5 ^ (days since updated_at / halfLifeDays)
```

The numbers are the account's `GraphTuning` (account data `graph_tuning`; defaults P 2, I 1,
S 1, Y 1.5, A 0.5, N 0.5, L 0.3, oneOff 0.3, party 0.6, skip 1, reverse 0.5, second hop 0.35, same group 1, 180 days, depth 50),
set with the sliders of the graph view (`GET/PUT /api/account/graph/tuning`). The page
weighs the raw edges of `GET /api/account/graph` with the same formula
(`frontend/src/lib/graph.ts`), so the sliders redraw at once. Because what the graph learns
from is all kept (the plays and `radio_fetches`), **all of it is rebuilt**: on the first
start with the graph or when its version changes, after deleting from a history, and after
a Takeout import or removing one. `GET /api/account/graph/status` (`GraphBuildStatus`, no login:
it says nothing personal) tells how far a rebuild got, for the pages' progress bar (`GraphBuildBar.svelte`, every 500 ms while busy). YTM edges from before radios were kept (`seen = 0`) stay
until a kept radio makes the same one. A rebuild reads the plays and works out the links on a
connection of its own (`Database.reading`, a read transaction next to the shared connection), so
logins, Home and radios go on; only saving them (in batches) holds the shared connection, about a
third of the time it used to (bench `main`: 1.7 s of 2.5 s, before 5 s of 5 s). Plays reported
meanwhile wait for the rebuild (`recordPlay` holds the graph), so none are missed.

### Radio hints

A room's radio asks the owner's server `POST /api/auth/radio-hints` (`RadioHintsRequest`:
the seed, YouTube Music's songs, the room's `RadioOptions`): the graph's songs for the seed,
and of all of them which the account heard (for *songs you know / new to you*) and which to
leave out (skipped more than heard, or played in the last hours). An older server without
it gets `GET /api/auth/radio` (only the songs).

### The phone's copy

`GET /api/auth/graph` (`GraphFull`) is the whole graph as the account sees it, compact: every
node with its versions' IDs, `match_key` and length, and links as rows of numbers. With
`?radios=1` (apps since the graph got smaller) the links radios make are left out, and the radios
themselves are in it (`GraphFull.radios`), with the order links count in (`GraphFull.order`:
it decides between equal songs); `core/GraphLinks` works those links out per song, on the phone.
An older app gets all links as rows, as before, and an older server sends them.
`host/GraphCopyStore.kt` keeps it in `files/graph-copy.json` (asked once a day with
`?known=` its `version`: the server answers 304 while the graph is about the same, as for
groups, and the copy stays; `GraphCopyFile`: column by column, compressed, or the JSON an older app saved; off in *Settings → Radio*, `GET/PUT /api/graph-copy`, which deletes it), matches the phone's offline songs to its
nodes by ID or `SongMatch` key and length, and ranks with `core/GraphRank` like the server, with
the server's groups (`GraphFull.groups`; from an older server it finds them in the copy itself). The
phone's rooms use it when `radioHints` can't reach the server (null).

It's many MB of JSON (tens for an older app), so the server writes it while it's sent and
gzips it when asked (`host/StreamedJson.kt`, `respondJsonStream`; the history export too), and
the phone and the desktop host ask for gzip and read it while it comes (`decodeJsonStream`), never
into one string (an answer cut off partway, as an older server's one piece still can be, is
logged as *cut off: N of M bytes*). Sent in one piece, Netty's 10 s per write cut it off for any
client slower than that. Refreshes asked for at once (the daily check, a new login at a start) share one download.

### Groups

`core/GraphGroups` finds groups of songs linked more to each other than to the rest: Louvain
(modularity, resolution 2) on the whole graph as an account sees it (`SongGraph.partLinks`): its
own links (`personal`, `imported`, the two kinds of *soon after*), every other account's own
links, and YouTube Music's (`ytm`, its own `ytm_account`, `radio_near`), weighed with its
`GraphTuning` but without fading (all its music alike), added up per pair of songs. Not the
server's links: they hold the account's own plays again, and counting those twice makes direct
links outweigh *soon after* ones, which merges groups that should stay apart. Because it looks
at all links at once, one stray jump to other music counts little against hundreds of links
inside a group, so the groups come out much like genres or moods. The same links in the same
order always give the same groups (0 is the biggest). Resolution 2, not modularity's usual 1:
at 1 a small group of its own (65 lo-fi songs among 60,000 links) gains too little standing alone
and goes with its strongest neighbour (power metal); at 2 it stays apart, and big groups split
into their kinds (hardstyle into frenchcore, happy hardcore, uptempo): about 100 groups for 10,000
songs. `GraphGroups.VERSION` is part of the kept groups' variant, so a change makes them again.
The whole-graph view gets the resolution-1 groups too (`GraphMap.areas`, `GraphMapNode.area`):
each area of 10 songs or more one of 12 colours, biggest first, the one its linked areas have
least of, so areas side by side differ; the groups in it (where most of a group's songs are)
lighter and darker shades of it, its biggest in the colour itself. The graph view gets each node's group
(`GraphNode.group`), for *Its radio*; the whole-graph view's are the same.

**When they're made.** Not by the clock, but when the graph changed: `SongGraph.MadeFrom` is how
many full rebuilds it had (setting `song_graph_rebuilds`) and how many plays and radios it learned
from (counted at most every 5 minutes). Groups are kept in the database (`graph_groups`,
one row per account, '' without one, with its *variant*: the history setting and the
tuning, without the fade), so radios have them right after a start. When a radio or the graph view
asks and the graph had a rebuild since, or more than 2% (at least 50) more plays and radios, the
worker thread works them out again (about 0.1–0.3 s for 10,000 songs); till then the ones from
before count. New sliders (*Use for my radios*) are a new variant: made on the first radio after.
An account keeps only its latest variant.

### The whole-graph view

`GET /api/account/graph/map` (`GraphMap`): the links of `partLinks` (see [groups](#groups)),
one per pair of songs, each with how much it counts from the account's own listening (`mine`),
everyone else's (`others`) and YouTube Music's radios (`radios`). The server finds the groups and
lays out all of it once with `server/GraphLayout` (ForceAtlas2 with Barnes-Hut, 300 steps, the
pushing on all cores; songs start near the spot of their group at resolution 1, about a dozen big
areas that come apart fast, with the finer groups finding their place inside them): about
2–3 s for 10,000 songs and 60,000 links. It's made only when someone opens the view (it's seldom
looked at), and kept in memory (at most 8, fewer when memory runs out) as long as the graph is about the same (`MadeFrom`, as
for groups; a rebuild drops it). A new one starts from the last one's places: songs stay where
they were, new ones start among their linked songs or in their group, and half the steps do. Groups are named after their most played artists. The page adds up
the parts shown and hides links and songs without them, so switching parts needs no new layout
and every song stays in its place: songs show with a link from the parts asked for (and, if asked,
played at least so often). `?by=mine,others,radios` lays it out and groups it by those parts'
links only (the songs and links sent stay the same, so the page slides the songs to their new
places with sigma's `animateNodes`): only songs with such a link take part, starting where they
were on the map by all links (each account's last one, in memory), with all the steps, and scaled
to the size they had there; the others stay put, in one group marked `unlinked`. Each `by` is kept
like the map by all links. It draws with sigma.js (WebGL; `GraphMapView.svelte`, loaded only when it opens).

### Space

Migration 11: everyone's imported links (`server_imported`) aren't kept but added up from each
account's `imported` links when read (`edges`); `song_edges_from` went (the key starts with
`from_song`); on SQLite `song_edges` is `WITHOUT ROWID` (rows live in the key's tree), and the
file is compacted (`VACUUM`). With 31,000 imported plays the graph went from 32 MB to 16 MB.

Migration 16, the same graph in about an eighth of the space: numbers instead of text IDs, links of
radios worked out instead of stored, songs' JSON compressed with what they share kept once, a list
of groups instead of a row per song. Measured with made-up data (`tools/graph-bench`), in MB:

| | 50,000 songs, 800,000 links | 10,000 songs, mostly imported |
|---|---|---|
| links (`song_edges`, with its index and kinds) | 100.6 → 8.5 | 16.6 → 3.4 |
| songs' versions and details (`song_sources`, `song_parts`) | 46.1 → 8.6 | 7.2 → 1.7 |
| `songs` | 6.2 → 4.0 | 1.2 → 0.8 |
| `radio_fetches` | 3.6 → 0.9 | 0.2 → 0.1 |
| `graph_groups` | 27.3 → 0.7 | 2.0 → 0.1 |
| **the graph in the database** | 183.7 → 22.5 | 27.2 → 6.0 |
| the phone's copy | 38.8 → 2.6 | 7.3 → 0.7 |
| its download (gzip) | 9.3 → 4.4 | 2.0 → 1.7 |
| memory to make the copy | 117.8 → 58.3 | 32.8 → 25.9 |
| memory to read it on the phone | 64.2 → 43.2 | 19.4 → 19.5 |

Learning got faster with it, because a play or a radio no longer looks at every link (428 → 3 ms and
494 → 12 ms), and a rebuild takes a seventh of the time. Radios (`similar`) went from 12 to 6 ms. Each
of 2,000 radios and hints compared, for 200 start songs, stayed the same, song for song.

Versions of YTMP from before it can't use the graph in a database after it. On SQLite the server
first keeps the database as it was in `<db>.before-16`, for 30 days; **to go back**: stop the server,
put that file in the place of the database (and delete its `-wal` and `-shm`), and start the older
version. What was learned or changed since is lost then. With PostgreSQL, run `pg_dump` before
updating. It all happens in one transaction: stopped halfway, it starts over at the next start. It
needs twice the database's size free on its disk, and says so when that isn't there (nothing has
changed then, but the server doesn't start). 800,000 links took about 12 s on a desktop PC, within
the server's 1 GB of heap.

Measured but not done: all of a song's links packed in one value would save another 3 MB of
`main`'s 22.5, but every play would have to unpack and pack them, and no query could look into them.

### One play, once

A host reports a finished song once per account in the room (`PlayReporter`: one person in
the room twice, from two devices, is one listener). The server also keeps a report only once
(`History.add`: same account, song, room and start), and migration 12 removed the doubles from
before.

### Takeout import

`POST /api/account/imports` (the zip, or the watch history in it, read by `host/Takeout`; the
page sends it in parts of 512 KB to `POST …/imports/part?upload=&part=` first and then
`POST …/imports?upload=&tz=`, because a reverse proxy often takes at most 1 MB at once; `tz`
is the browser's time zone, which the HTML export's times are in):
the YouTube Music plays go into `plays` with an `import_id`, room `takeout` (so they only
follow each other), no length, heard = the time to the next play (at most 15 min), skipped
when that's under 30 s. A play already in the history is left out: the same song started
here up to 15 minutes before (YTMP adds a play to YouTube Music's history when it ends) or 2
after. `DELETE /api/account/imports/{id}` takes it out again.

### The radio crawl

`host/RadioCrawl.kt`: one anonymous radio every `paceSeconds` (default 90, at least 30) of a
song not learned in `refreshDays` (default 90), oldest first; after an error it waits 30
minutes, after a bot check 6 hours. The server's crawls its local music with a YouTube Music
ID and its song cache, kept in its settings (`radio_crawl`, `GET/PUT /api/admin/radio-crawl`).
A phone's crawls its matched music files and saved songs, sends each radio to its owner's
server and keeps when in `radio-crawl-log.json` (`GET/PUT /api/radio-crawl`, only on the
phone; it waits for the matcher's Wi-Fi and charging rules). Its songs, in this order (each once): the music here, the saved
songs, the account's likes (a phone signed in to YouTube Music: Liked music, the newest
`likesCount`, default 1,000, at most 5,000, looked up every 12 hours) and the songs played in the last `historyDays` (default 365, 0: not;
`History.played`: not skipped, most played first, at most 20,000; a phone asks its owner's server,
`GET /api/auth/played?days=` with its host token, every 12 hours; the server takes everyone's).
Before them all come the songs that just played here (`playing`, default on;
`RadioCrawl.played` from the rooms' `onPlayFinished`, latest first, at most 50 waiting; not a
podcast or a song skipped within 30 s) whose radio is older than `refreshDays`. Its waits (the pace, the pauses)
go by the wall clock, so time the phone spent asleep counts. **Overnight** (`overnight` in its
settings and `RadioCrawlStatus`, null on the server): `android/.../CrawlJob.kt` is a periodic
JobScheduler job (every 15 minutes, while charging and idle on an unmetered network, kept over a
restart) that wakes the app and keeps it awake up to 9 minutes, `RadioCrawl.nudge()` at the start;
the crawl goes on at its pace meanwhile. It ends early once `RadioCrawl.busy` and
`PlaylistConverter.busy` are both false, and after runs with nothing to do it comes less often
(15 min, 30 min, … at most 4 h): [playback health](outputs/playback-health.md#the-background-crawl).

### Song matching

"Is this local file the same song as that YTM song?" This is needed for merging songs
in the graph and for importing playlists.

Built for the graph (`SongMatch` in core): a song new to `song_sources` joins the node with
the same **match key** (title and main artist, lowercase, without accents, brackets like
"(Remastered 2011)" or "[Official Video]", and "feat. …") whose length is within **5 s**
(or unknown); otherwise it's a new node. Radio mixing uses the same key so one song isn't
in a radio twice.

Planned, for [importing playlists](sources/playlist-converter.md#matching) (done by the **host**, one
implementation for all sources; modules only provide candidates through their normal `search`):

1. If the song has an **ISRC** and the target module supports `isrc_lookup`, use that.
   It's an exact match.
2. Otherwise, search the target module for `artist + title` and score each result:
   - title similarity, after normalising (as above)
   - artist similarity
   - duration difference (within ±3 s scores high)
   - album, if known
3. Above a threshold → match, stored in `song_sources`. Just below it → stored as
   "uncertain", so it can be checked or corrected later. Otherwise no match.

Audio fingerprinting (AcoustID) can be added later as an extra step for local files.

### Generating a radio

`SongGraph.similar(seed, account)` ranks with `core/GraphRank.rank`, a walk from the start song:

1. Load the edges from and to the start song (one indexed query), for the server, YTM and
   (as the account's setting allows) the account's own graph. Then those of the best 8
   songs found so far, then of the best 24: three queries in all.
2. From each song, a step goes on to another in proportion to how much that link counts
   against all the song's links (a song played *before* counts `reverse`, 0.5; songs close
   together in a radio count either way round). Each step after the first counts `secondHop`
   (0.35) of the one before, up to 6 steps. So the first step ranks the neighbours as before;
   a song reached along many ways adds up, and a song with very many links doesn't drown out
   the rest.
3. Songs in the start song's [group](#groups) count `sameGroup` (1) extra: double.
4. Songs under 1% of the best one are left out; the best 50 come back as songs, each from the
   start song's source when the graph knows it there (a local file's radio stays local), else
   from YTM. Hosts drop local songs from libraries they don't have.

The graph view's *Its radio* does the same over the songs it has (`radioFrom` in
`frontend/src/lib/graph.ts`).

That list is **mixed** into the radio (`mixRadio` in core): one graph song after every two
of YTM's radio, each song once. Without a YTM radio (local music, or YTM failing) the graph's
list is the radio. The room keeps an endless autoplay by asking again from its last song, so
it walks the graph from there. Who gets which graph:

- **Rooms** (Start radio, Autoplay this, autoplay): the room owner's. A server reads its own
  graph; a phone asks its linked server (`GET /api/auth/radio?id=` with the owner's host
  token, the one made for the app's pages when it has one).
- **Find similar / Related** (`/api/similar`, `/api/me/similar`): the asker's, with the token
  of their request. `/api/similar?plain=1` (Related *Without your history*) skips the graph and
  the asker's YouTube Music account: only the host's anonymous radio.
- The auth server only includes the account's own listening for host tokens that reach only
  the account's own devices (made for the phone app's pages or the server's own); any other
  host gets the server graph and YTM edges.

The walk happens in **Kotlin**, so no recursive SQL is needed and the queries stay
portable between SQLite and PostgreSQL. If it ever gets slow, the adjacency lists can be
cached in memory. That's unlikely to be needed at this scale.

### Maybe later: a graph database

If the graph ever grows a lot, or we want more advanced graph queries ("songs between A
and B", …), a real graph database could be added as an optional backend. Groups (communities)
and the whole-graph layout run in memory in Kotlin and don't need one. See [future ideas](../features/future-ideas.md#graph-database-maybe).

## Backup and restore

`Backups` (server): `VACUUM INTO` (on a connection of its own, so nothing waits) a temporary
file for the download (`GET /api/admin/backup`), and every night into `backups/ytmp-<date>.db`
(`startNightly`: checked hourly, from 3:00, the newest 7 kept by name, skipped when the disk
would keep under twice the database plus 500 MB free);
an upload (`POST /api/admin/restore`) is opened as a database, checked (`schema_version` no
newer than the migrations here, an `accounts` table), and kept as `<db>.restore`.
`Database.open` swaps it in before connecting: the old database (and its journal) is renamed
`<db>.before-restore`. Migration 8 added `accounts.disabled_until` and `audit_log` (the
admin page's Log, `AuditLog`: the newest 1000 entries).
