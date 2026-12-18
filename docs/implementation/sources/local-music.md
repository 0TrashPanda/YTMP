# Local music

Music the host reaches itself, next to YouTube Music: the music folder of a Raspberry Pi with
MPD (shared with the [zones file](../outputs/zones.md)), and the music stored on the hosting phone. It's in
the **Local** tab (see [sources](../../features/music/sources.md#local-music-)).

## Libraries

`LocalMusic` (`host/`) holds the host's libraries (`LocalLibrary`): each one hands out its songs
as tracks (title, artist, album artist, album, disc, track, year, length, folder), and knows a
link to each file and cover. From the tracks it makes the songs, albums and artists:

- **Ids:** songs `local:<library>:s:<key>` (MPD: the file's path; phone: the media store id),
  albums `local:<library>:a:<folder>/<album>`, artists `local:<library>:r:<name>`.
- **An album** is the songs with the same album name in the same folder, in disc and track
  order. Without one album artist (songs by several artists): *Various Artists*.
- **Copies** (the same artist, album, disc, track and title, about as long) show once: the one
  with the shortest path. Music folders often have the same album twice.
- **Autoplay, Start radio, Find similar** from a local song: up to 50 songs of the library,
  about 10 of them by the same artist, mixed. The owner's own YouTube Music radio isn't asked.
- Local songs stay out of YouTube Music's history, likes and playlists (the web app hides them).

`LocalMusic` sits in front of the YouTube Music source on both hosts (server and phone): stream
links (`streams`), radio, album and artist pages (`catalog`) and `/api/audio` (`audio`) go to
the library for `local:` ids, to YouTube Music for the rest.

## API

- `GET /api/local`: the libraries (id, name, kind, number of songs).
- `GET /api/local/{id}`: one whole (albums and artists as search items, the songs, and the
  genres and folders as lists of places in the songs; for *Cached on this phone* also the
  playlists that are all on the phone, `LocalLibrary.playlists`, see
  [playlists offline](song-cache.md#playlists-offline)); the Local tab filters it as you type.
  Genres come from the tags (MPD's `Genre`, Android's `GENRE`; for *Cached on this phone*
  they're [looked up](genres.md)), one per spelling ("rock" and
  "Rock" are one, named as most of its songs have it); folders are the ones with songs in them,
  by path ("" is the top), and the page builds the tree from them.
  The host builds a library's page (and its JSON) once until its songs or playlists change,
  and tags it (`ETag`). The web app keeps the last page of each library in IndexedDB
  (`frontend/src/lib/localPages.ts`) and the list of libraries in localStorage, so the tab
  shows at once, even after the app was closed; it then asks with `If-None-Match` and gets
  `304` when nothing changed, or the new page, which replaces the one shown.
- `GET /api/albums/{id}`, `GET /api/artists/{id}`: as for YouTube Music.
- `GET /api/local/art/{songId}?size=N`: covers a library serves through the host (the phone).
  A file without a cover of its own gets the one of the YouTube Music song it is (its tags,
  its name, or the matcher's match), when that's known.
- `GET /api/audio/{songId}`: the file through the host, with ranges.

## Playing

- **The room's stream link** is the file's own link: the Pi's web server, or the phone's
  `/api/audio`. Players on the network play it directly; elsewhere they fall back to the host
  (`/api/audio`, which passes the file on with ranges, so seeking works).
- **Speakers and TVs** (Chromecast, Sonos, MPD, amplifier zones) fetch from the host's
  `/api/audio` like every song. The Pi's own MPD too: it fetches its own file through the host,
  so taking over the player and handing it over between hosts work as for YouTube songs.

## The Pi's music (MPD)

`MpdLibrary`: the songs from MPD's database (`listallinfo`, or folder by folder with `lsinfo`
when the database is too big for MPD's output buffer), read again when MPD's `db_update`
changes (checked at most every minute). The zones file's `music` says where the files and
covers are:

```json
"music": {"name": "Music on the Pi", "files": "/music/", "art": "/art/"}
```

`files` and `art` (these are the defaults) are relative to the file's own address. A file can
share only music, without an amp (`player` and `music`).

[`ytmp-share.py`](../../../deploy/zones/ytmp-share.py) on the Pi serves it all on one port:
the zones file, MPD's music folder (with ranges) and the covers, which it gets from MPD
(`readpicture`, the picture in the file, else `albumart`, a cover file in the folder) and
shrinks when `python3-pil` is installed (else they're sent as they are, often 500 KB).
Setting it up: see [zones](../outputs/zones.md#setting-up-the-pi).

**Copies in the music folder:** YTMP shows each song once, but the folder keeps them.
[`tools/music-dedupe.py`](../../../tools/music-dedupe.py) on the Pi finds them the same way (from
MPD's tags) and moves the extra copies out (to `~/Music-duplicates`, keeping their paths), then
has MPD update. Without `--move` it only shows what it would move.

## The music on the phone

`PhoneLibrary` (`android/`): Android's media store (`IS_MUSIC`), read again when its generation
changes. The phone serves the files (`/api/audio/…`, from a file descriptor, with ranges) and
covers (`ContentResolver.loadThumbnail`) itself, at its address on the network, so speakers and
friends reach them too.

**Picked folders** (`PhoneFolders`, bridge version 16: `musicFolders`, `addMusicFolder`,
`removeMusicFolder`, `onMusicFolders`): `ACTION_OPEN_DOCUMENT_TREE` with a persisted read grant
(prefs `ytmp.local` `musicFolders`). Walking the tree with `DocumentsContract` is slow, so the
Local tab never waits for it: the songs come from the index (below) right away, and the tree is
walked in the background every 10 minutes (when the Local tab or a lookup asks), and only right
away when a folder was added or removed; a walk that found changes makes the next read use them.
At app start the phone's music is read in the background, so the Local tab opens at once; tags come from `MediaMetadataRetriever` once per file (its
modified time and size), kept in `files/music-folders.json`, which also maps a song's key
(`f` + the first 8 bytes of the SHA-1 of its document URI) back to the file after a restart. Covers
are the embedded picture. Their songs are tracks of `PhoneLibrary` next to the media store's;
without the music permission, or with *Use Android's music scan* off (prefs `ytmp.local` `mediaScan`, bridge
`mediaScan`/`setMediaScan`), the media store part is skipped and only the folders show. A folder song
with the same title, artist, album and length (in seconds) as a media store one is left out.

Settings → Local music → *Music on this phone* (bridge version 10: `phoneMusic`,
`setPhoneMusic`, answered with `onPhoneMusic`) asks Android once for `READ_MEDIA_AUDIO`
(`READ_EXTERNAL_STORAGE` before Android 13). It's in rooms on the phone only.

## The music on a computer (desktop app)

The desktop app's own host (`desktop/host/`, the same host code) has it as a library of
kind `computer` (`ComputerLibrary`); the web app shows it next to the server's. The server only knows its songs' IDs
(`local:dev-<device>:s:<key>`) and asks for a file when another player needs one. See
[desktop-app.md](../apps/desktop-app.md#music-and-songs-on-this-computer-).

## Not yet

- The phone's music in a room on a server (the phone would send each song to the server, as
  the desktop app does).
- Playlists from MPD or the phone; sorting choices in the Local tab.
- Local music in the main search.

Tested against a simulated MPD (`LocalMusicTest`), with the Pi's real library (721 songs after
copies) through a test server, and the phone's music on the emulator.
