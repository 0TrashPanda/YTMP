# Sources

A **source** provides music: search, metadata and the actual audio.
Sources are **modular**: a host can use several at once, and new ones can be added
over time.

## Modules vs. sources

- A **module** is the code that knows how to talk to a *kind* of service: YouTube Music,
  Plex, Jellyfin, local files, …
- A **source** is one specific connection that uses a module: "YouTube Music",
  "Jonah's Plex at home", "the server's /music folder", "the music on my phone".

You can only add a source if there is a **module** for it. All built-in modules are in
every build (server and Android app). External modules only exist on a server whose
admin installed them.

## Where sources are added

> Planned. Today every host has one source, YouTube Music, set up with the host (server
> config, or built into the app).

| Level | Added by | Examples | Available to |
|-------|----------|----------|--------------|
| **Host** | Server admin (server config) or the hosting phone's owner | YouTube Music, YouTube, the server's music folders, the music on the hosting phone | Everyone in rooms on that host (server music folders can be limited to account holders in the server config) |
| **Account** | You, in your account settings | Your Plex/Jellyfin/Subsonic server, your linked YouTube account | You, in every room you join with your account |
| **Device** | Automatic | The music stored on your own phone | You (see [songs from your own device](#songs-from-your-own-device)) |

In a room:

- When you search, you see results from the **host's sources plus your own**.
- If the host has **no module** for one of your account sources, that source shows as
  *not available on this host*.
- The **host must be able to reach** the source. A Plex server at home works for a
  phone or home-server host, but a server in a datacenter can only use it if it is
  reachable over the internet (see [multiple addresses](#multiple-addresses)).

### Sharing a source with the room

Your account sources are **only searchable by you** by default. Per room you can turn on
**Share with this room**, so everyone in the room can search and add from it.

### Multiple addresses

A source that is reached over the network (Plex, Jellyfin, a file server, …) can have
**several addresses** (IPs or domain names), in **order of priority**, for example:

1. `192.168.1.10:32400` (local network)
2. `plex.example.com` (over the internet)

The host uses the **first address that works**, so it uses fast local access when it is
on the same network, and falls back to the internet otherwise. Addresses are re-checked
now and then, for example when the host changes network.

### Songs from your own device

When you are a client in someone else's room, you can add songs stored **on your own
phone**, if the room allows it (permission: *Send songs from own device*).

- Your phone **sends the whole file** to the host when you add the song, so it keeps
  working after you leave.
- The host only keeps these files **temporarily**, and deletes them when the room
  closes.

## Planned sources

| Source | Status |
|--------|--------|
| YouTube Music | ✅ Built (server service and on the phone) |
| YouTube | Planned |
| Local music | ✅ A Raspberry Pi's music folder (with MPD) and the music on the hosting phone, in the [Local tab](#local-music-). Songs downloaded in the app are in the phone's music (*Music/YTMP*). The desktop app adds the music on the computer. Other folders: planned. |
| Media servers (Plex, Jellyfin, Subsonic/Navidrome, file servers, …) | Planned, linked to an account |
| Spotify | Future (see [Spotify module](../future-ideas.md#spotify-module)) |
| SoundCloud | Future |
| … | Future |

## Local music ✅

Music in the house, next to YouTube Music, in its own **Local** tab in the bottom bar (on a
computer: the left side). It shows when there's local music:

- **Music on the network**: a Raspberry Pi with MPD (say next to the stereo) shares its music
  folder with YTMP (see [implementation](../../implementation/sources/local-music.md)). Every phone and
  home server on that Wi-Fi finds it by itself.
- **Music on this phone**: the songs stored on the phone, in rooms on the phone. Android asks
  once whether YTMP may read them. Music Android's own scan doesn't know (an SD card, a folder
  with a `.nomedia` file) comes in through **Music folders** (*Settings → Local music → Add a
  folder*): pick a folder with Android's folder picker (no permission needed) and its songs show
  with the rest of the phone's music. *Use Android's music scan* can be switched off to use only
  the picked folders. A song that is in both shows once.
- **Music on this computer** (the desktop app, off by default): *Settings → Local music →
  Music on this computer*, then *Add a folder* with the system's folder picker. Its songs,
  albums, artists, genres and folders show in the Local tab (first), with the covers in the
  files. They go in rooms on the server like any song and play from the computer itself.
  Listening alone, nothing leaves the computer. Only when someone else in the room plays
  along, or a speaker does, does the app send that one song to the server for them (it keeps
  it a day at most). New files are found when the Local tab opens (at most every 10 minutes)
  or with *Look again*. ([implementation](../../implementation/apps/desktop-app.md#music-and-songs-on-this-computer-))

The tab is like YouTube Music's library: **Playlists** (first, in *Cached on this phone*, when
playlists are all on the phone: [playlists offline](#playlists-offline)), **Albums** (the default, with covers), **Artists**,
**Songs** (300 at a time, with *Load more*; see [songs per page](../ui/README.md)), **Genres** and
**Folders** (when the top holds only one folder, like the phone's *Music*, the list starts inside it), a search box that only searches this music (folders at any depth too), and
**Shuffle all** (plays everything mixed, the queue stays as it is). Albums, artists, genres and
folders open their pages, with Play, Play next and Add to queue (a folder: also what's in the
folders inside it); a folder page lists its folders, then its songs.

The tab **remembers where you were**: the music, the chip, the search and how far you
scrolled. Going back (from an album, say) always returns there; with *Remember where you were*
on (the default) the tab also opens there, even after closing the app. Off: it opens at the
start. When an album ends, more of the same music follows (some of the same
artist), never YouTube. Copies of a song in the music folder show once. These songs play
everywhere: this phone, browsers, Chromecasts, Sonos, MPD and the amplifier's rooms.

Settings → **Local music** switches *Music on the network*, *Music on this phone* and
*Remember where you were* on or off. Likes and YouTube Music playlists aren't for local songs, so those buttons
don't show for them.

## Media servers

Users can link their own music servers to their **YTMP account** as an
[account source](#where-sources-are-added): a file server, a Plex server, or another
music file server. After linking, they can **search** it and **add
songs** from it, just like any other source.

- Songs added to a room from your media server **keep playing after you leave** the room.
- Others can **download** them only if you have **enabled downloads** on that source.

## YouTube source

Mainly for music that is **only on YouTube** and not on YouTube Music (covers, live
versions, remixes, …). It plays the audio like any other song.

Watching **videos** together in a room is possible later, but it is **not the primary
focus** (see [future ideas](../future-ideas.md)).

## YouTube Music source

- Search and fetch metadata for songs, albums, artists and playlists.
- Play without YouTube Premium.
- A [song cache](#song-cache) ✅ on the server and on the phone.
- Available both **as a server-side service** and **on-device on Android**, so a
  phone can host without a server.
- With a [linked YouTube account](../accounts/accounts.md#linked-youtube-account) ✅: access
  to the user's playlists and likes.
- **YouTube's bot check** ✅ ("confirm you're not a bot", for a whole home network at once)
  comes rarely: song lookups carry a token that says they come from a real YouTube player,
  on a server and in the app. When it comes anyway, the room pauses on the song instead of
  skipping songs, and a yellow shield shows on the mini player (also when it's your own
  computer or phone that looks the songs up, not the server). Tapping it says what happened
  and when YTMP tries again (every 2 minutes, one song, until it works; then the music plays
  on by itself), with *Try again now* (asks YouTube once) and *Play saved songs meanwhile*
  (skips songs that aren't saved until it's over). Songs downloading in the background stop
  for 2 hours after a bot check, so they don't bring it back, and their own bot check never
  pauses your music.
- **A slow song lookup** ✅: when YouTube's usual player hasn't given a song you're waiting for
  after 2 seconds, YTMP asks YouTube's TV player at the same time and plays whichever link
  comes first.

Implementation details: [implementation/ytm-module.md](../../implementation/sources/ytm-module.md).

## Song cache

> Built. Implementation: [song-cache](../../implementation/sources/song-cache.md). Tried on a phone, offline
> too, and a test server; not yet with an SD card.

Songs you play are kept, so they start at once next time, need no YouTube lookup, and play
without internet on the phone. It works by itself.

**Which songs are kept** ✅ (*Songs you play are kept*, on the phone and in the desktop app):
every song (the phone's default), or only from its 2nd, 3rd or 5th play (or a number you type)
in the last week, month or 3 months (or a number of days, at most 90). A song played fewer times
streams as usual and isn't kept; it's kept on the play that gets it there. Plays from your
YouTube Music history and Takeout count too.

**The desktop app** has one of its own, off by default (*Settings → Song cache*: Off, 500 MB
up to 10 GB, or any size typed in GB; *Clear cache*), with the same settings as the phone's
(below): which songs are kept (by default from the 2nd play in 3 months), your recent likes,
your YouTube Music history, Google Takeout and playlists kept offline. YouTube Music songs the
computer plays stream through its cache (one download, nothing extra), and the next song in the
queue is fetched while the current one plays, so it starts at once; both are only kept when the
setting says so, otherwise the file goes again after it played. Only music, nothing over an
hour. Your YouTube Music sign-in comes from your server account (the app passes it on), so the
likes, history and your playlists work once you're signed in there.

**Songs from your phone** ✅ (the desktop app, *Settings → Song cache*): copies the songs your
phone keeps (its song cache, downloads, and its own music files that stand in for YouTube Music
songs) to the computer's song cache over Wi-Fi, so they play from the computer. Only your own
phones, and your phone only gives its songs to you.

- **Copy from my phone** on the computer asks your phone through your server. With YTMP open on
  the phone (logged in with the same account, on the same Wi-Fi) it answers at once and the
  copy starts. When more than one of your phones answers, you pick which one to copy from.
  The phone doesn't announce itself on the network otherwise, and doesn't check in the
  background: with the app closed, open it.
- **Which songs**: three switches, one for each group of the phone's songs (a song is in
  exactly one; "local" means its downloads and its own music files): *Cached only* (in its song
  cache, not local), *Cached and local* (in the cache and local), *Local only* (local, not in the
  cache). Turn on any of them: all three copies everything. By default the first two are on:
  every song in the phone's cache. The computer remembers them, also for the copies that start
  by themselves. A phone with an older YTMP doesn't say which cached songs are local too: those
  count as *Cached only*.
- **Send songs to my computer** on the phone (*Settings → Song cache and downloads*): shows the
  phone on the Wi-Fi for 10 minutes. A computer that copied from it before copies by itself,
  also when your server is down (the first copy gives the computer a key from the phone).
- Songs already on the computer are left alone; songs that don't fit in what's left of its
  cache are left out (it says how many).

- **Songs are saved when that costs nothing extra**: a song the phone plays itself, or that
  the server or phone already streams (to speakers, or to players that stream through it),
  is kept as it passes.
- **Songs played elsewhere are fetched only once they're played again**: from the 2nd play
  in 30 days (or as *Songs you play are kept* says, when that asks for more). So one-off radio and autoplay songs don't cost an extra download each (and
  extra YouTube traffic), but your favourites end up cached.
- **From your YouTube Music** (on the phone and in the desktop app; all off by default, in
  *Settings → Song cache and downloads*, the desktop app's *Settings → Song cache*):
  - **Keep your recent likes**: the songs you liked last (Off, 50, 100, 250, 500 or a number you
    type) are downloaded to keep, so they start at once and play offline.
  - **Songs from your YouTube Music history**: the songs in that history (also from other
    devices) are downloaded to keep. YouTube Music lists only about the last 200 songs, each
    once, so it can't tell what you played often: for now all of them are kept, also songs played
    once. The app reads it a few times a day, and its plays count like plays here (so they stay
    longer). Likes and history need you signed in.
  - **Songs from Google Takeout**: your whole YouTube Music history, years back. Export it at
    takeout.google.com (*YouTube and YouTube Music*, with its history) and choose the zip (or the
    `watch-history.html` or `.json` in it) here; it stays on the phone, and a new export replaces
    the old one. A zip that didn't download completely says so (download it again). Then choose how recent (played in the last month, 3 months, year, all of it, or
    a number of days) and how often (at least 2, 3, 5, 10, 20 times or a number you type).
    *Add another rule* keeps more: for example at least 3 times in the last year **or** at least
    2 times in the last 3 months (up to 6 rules); a song that fits more than one is kept once.
    While you choose, it shows how many songs that is, about how much room they take, and how many are
    here already. Switched on, they're downloaded most played first, and the box says what it's
    doing: downloading (how many of how many are kept), all kept, or **paused and why** (waiting
    for Wi-Fi, the cache is full, YouTube didn't answer and what it said) **and until when**, with
    **Retry now**. Songs YouTube doesn't have any more ("Video unavailable", common in an old
    history) or won't give (age-restricted, "Please sign in") are skipped, and it says how many.
    Like everywhere in the song cache, such a song isn't tried again for a month, also after the
    app restarts, unless it plays fine in a room before then. Plain YouTube is left out,
    and a play is any start (Takeout doesn't say how long you listened). Plays from the last 90
    days count like plays here too. Works without signing in.
  - They're **ordinary cached songs**: they go like any other when the cache is full. Only free
    room is filled, nothing is pushed out for them; the setting says when the cache is full. They
    come in one at a time with a pause between (so YouTube doesn't block the network), and follow
    *Keep songs in the background* (Wi-Fi only by default).
- **Playlists offline** ✅ (on the phone, like YouTube Music's downloads): see
  [playlists offline](#playlists-offline) below.
- **Music only**: podcast episodes are never cached (they're big and mostly heard once), and
  neither are "songs" over an hour (mixes, whole concerts).
- A cached song **stays the same YouTube Music song** (likes, radio, lyrics and history work
  as before); only its audio comes from the cache.
- **A maximum size**, on by default: **5 GB on a server** (`ytmp.toml`), **1 GB on a phone**
  (*Settings → Song cache and downloads*; about 250 songs). Both show how full the cache is and have
  **Clear cache** (on a server for the admin, under *Settings → Server admin*; see
  [server admin](../accounts/server-admin.md)).
- **Where it's kept is a setting**: a folder of your choice on a server (`ytmp.toml`), the
  phone's own storage or its SD card on a phone.
- **When the cache is almost full**, songs are removed to make room: first the songs that
  haven't been played for the longest time, and of those the ones played least. A song played
  often stays longer than one played once, even if that one was a bit more recent.
- **Downloads show in the cache** (on the phone): a song you [download](../ui/menus.md#song-menu) is
  listed with the cached songs (in the folder *Downloaded*), and plays from the Music folder
  instead of streaming. It doesn't count toward the cache's size and is never removed: it's yours.
- **Songs from this phone** (a setting in *Settings → Song cache and downloads*, off by default; needs
  *Music on this phone*): the music stored on the phone that is also on YouTube Music is
  listed in its own folder, *On this phone*, and plays as that YouTube Music song (likes, radio
  and history work) from the file, also offline. A file counts when a YouTube Music search finds a
  song with the same title, an artist in common and the same length (within 3 seconds); anything
  less sure is left out. A file that says which YouTube video it is, in its name (`Song [dQw4w9WgXcQ].mp3`,
  `Song-dQw4w9WgXcQ.mp3`) or in a tag with a YouTube link (what yt-dlp writes), is matched by that
  instead, as long as its length agrees (within 10 seconds). Files with no artist tag are matched by
  such an ID too.
- **Songs from this phone, in the settings:** *Lookups at once* (1, 2, 4 or 8), *Look up* (any time,
  only on Wi-Fi, only while charging, or both), a progress bar, **Check again** (looks again at the
  songs without a match), **Forget matches** and **Not found**: the songs without a match and why,
  where you can paste a YouTube Music link or video ID to say which song it is, or skip it. What
  you chose yourself stays when matches are forgotten.
- **Mobile data:** songs kept in the background (from their 2nd play) wait for Wi-Fi by default
  (*Keep songs in the background*); *Downloads* can wait for Wi-Fi too (the page says
  "downloads when you're on Wi-Fi"); the app's update dialog warns when you're on mobile data. *Settings → Song cache and downloads* lists
  the phone's downloads that are going, waiting (for Wi-Fi) or failed, with **Download now** (this
  once, on mobile data), **Retry** and **Cancel**. The waiting ones carry on after the app is closed. Each file is looked up once and slowly (so YouTube doesn't block the
  network), and the answer is kept. *Lookups at once* (1, 2, 4 or 8; 1 by default) makes it faster, with more risk of YouTube's bot check. The setting shows how far it is ("120 of 800 phone songs looked up · 95 found on YouTube Music"). They don't count toward the cache's size and are never removed.
- Only songs from online sources (YouTube Music, later YouTube) are cached. Local music and
  media servers are already files.

### Playlists offline

> Built (phone). Implementation: [song-cache](../../implementation/sources/song-cache.md#playlists-offline).
> Tried on the emulator with a public playlist (downloading, Local, airplane mode); with a
> signed-in account (your library, most played) only in tests.

- **Keep offline** on a playlist's page (the app, on the phone's own pages, and the desktop app;
  any playlist, yours or someone else's): its songs come into the song cache one by one and stay. The button shows how
  far it is ("Offline · 4/7"), then *Offline* with a check. Songs added to the playlist later
  come in too: at once when you add them in the app, otherwise within a day. Tap it again to stop:
  the songs stay cached like other songs until room is needed.
- **Keep your most played playlists** (*Settings → Song cache and downloads*; Off, 1, 3, 5, 10 or a
  number up to 20; off by default): the playlists in your YouTube Music library whose songs you
  played most in the last 30 days (here, and from the history and Takeout settings above) are kept
  the same way. Only ones that fit whole are picked; Liked music isn't one of them (*Keep your
  recent likes* is for that). A playlist that drops off the list keeps its songs as ordinary
  cached songs; downloads are never touched.
- **Room**: songs of kept playlists go last when the cache needs room, and *Clear cache* leaves
  them. Other cached songs make room for them, but kept playlists never take more than the cache's
  size: when one doesn't fit, the setting says so ("The cache is full before all of … fits").
  They follow *Keep songs in the background* (Wi-Fi only by default), one song at a time.
- **In Local**: every playlist of your YouTube Music library (signed in) and every kept one shows
  under *Cached on this phone → Playlists*, also without internet: their titles, covers and songs
  are saved on the phone. The songs that are here (kept, cached by playing, downloaded, or the
  phone's own matched songs; however they got there) play from the phone; the others are grayed
  out in their places ("Playlist • 4 of 12 songs here"). Play and Shuffle take only the songs
  here; a grayed-out song still plays when there's internet. The settings list the kept ones with
  how many songs are here ("7 of 8 songs on this phone"). It reads the playlists again when they
  change.
- **Podcasts**: episodes aren't cached, so a playlist with episodes is only complete when you
  [download](../ui/menus.md#song-menu) those episodes; the settings say how many can't be kept.
- Both settings are found by the settings search.

Where the cache is used:

| | Phone | Server |
|---|---|---|
| Its own playing | Rooms on the phone, and **rooms on a server** the phone listens to: cached songs play from the phone itself | — |
| Speakers | Speakers the phone plays on (Chromecast, Sonos, MPD, zones) get cached songs from the phone | The server's speakers get cached songs from the server |
| Others in the room | Friends' browsers and phones in a room on the phone get cached songs from the phone | **All listeners** in a server room get cached songs from the server instead of from YouTube (with `proxy = "lan"` only devices on the server's network; others stream from YouTube as now) |
| No YouTube lookup | A cached song isn't looked up on YouTube | A cached song isn't looked up on YouTube (fewer lookups, less risk of the [bot check](../../implementation/sources/ytm-module.md)) |
| Offline | Without internet, cached songs still play in a solo room on the phone; the Local tab shows **Cached on this phone** (cached and downloaded songs) to pick them from, with their genres (looked up at Apple, else Deezer, by artist and title: [genres](../../implementation/sources/genres.md)) | — |

