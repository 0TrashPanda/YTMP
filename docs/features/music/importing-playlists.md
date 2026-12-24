# Importing playlists

> Status: **built** for a **Spotify data export** into **YouTube Music** (playlists, likes,
> followed podcasts), on a server and on the phone; tried on a Pixel with a test export. Not
> yet: a notification on the phone, and your Spotify
> [listening history](#listening-history-from-the-spotify-export-planned) from the same zip
> (planned below). Later: other exports
> (Google Takeout's playlists), playlists from a linked account (YouTube Music, Spotify) and
> **YTMP playlists** as a place to put them.
> Implementation: [playlist converter](../../implementation/sources/playlist-converter.md).

Bring your playlists from somewhere else into YTMP: from a file you download (an export) or
from an account you linked. YTMP finds each song on the source you're importing into (for now
YouTube Music) and makes the playlist there. It takes a while, so it runs in the background,
and you can check the songs it wasn't sure about.

## Where from

- **A link to a public Spotify playlist or album**: in Spotify *Share → Copy link*, paste it
  in *Import → From Spotify*. No sign-in, nothing to wait for. Spotify only shows the first
  100 songs of a list this way; for longer ones, use the data export.
- **Spotify data export**: on spotify.com, *Account → Privacy settings → Download
  your data*, tick *Account data*. Spotify emails a zip within a few days. It has the playlists
  you made, your liked songs, saved albums, and the podcasts you follow and saved. No Spotify
  developer app or Premium needed.
- Later: **Google Takeout** (YouTube Music playlists), and **linked accounts**: YouTube Music
  (to YTMP playlists) and Spotify (it has
  [limits](../future-ideas.md#spotify-module)).

## Where to

- A **new YouTube Music playlist** (private), or **added to one of yours** (only the songs that
  aren't in it yet). Needs a [linked YouTube account](../accounts/accounts.md#linked-youtube-account).
- Later: a **YTMP playlist**, as a choice next to YouTube Music.

## How it goes

1. **Library → Import playlists** (under your playlists) **→ From Spotify** (signed in to YouTube Music), and pick the zip (or
   `Playlist1.json` from it). A short how-to says how to get it from Spotify. The zip is
   better: only it has *Liked songs* and the podcasts (`YourLibrary.json`). A big file is sent
   in parts, so a server behind a reverse proxy takes it too.
2. **What to import**: the playlists in it with their number of songs, plus *Liked songs*
   and the podcasts, each with a checkbox. For each one: a new playlist (the name can be
   changed) or one of your playlists to add to; liked songs can also become likes.
3. The [settings](#settings) for this import, then **Start**.
4. YTMP looks up the songs in the background, one every few seconds so YouTube doesn't block
   your network (a thousand songs take about an hour). Songs that are in several playlists are
   looked up once, and songs it found before (also for other people on your server) aren't
   looked up again.
5. Each playlist is made **as soon as its songs are looked up**, with the songs YTMP is sure
   about, in their order. The others wait for you and are put in their place once you pick
   them. Each song is in a playlist once.

If YouTube asks whether you're a bot, the import waits half an hour (*"YouTube asked to
confirm this isn't a bot: again at 14:20"*) and goes on by itself. On the phone it goes on
while the app runs. Closing the app or restarting the server doesn't
lose anything: it goes on where it was. Importing the same thing again doesn't add songs twice.

## Your imports

A list of your imports, each with a bar, *312 of 1,040 songs · about 40 min left*, and how
many were **found**, **not sure** and **not found**. An import's page has its lists (how many
songs are in, and *Open* for the playlist), *Pause*, *Go on* and *Cancel* (the playlists made
so far stay). A finished one can be taken off the list.

## Checking songs

The songs YTMP wasn't sure about or didn't find, in a list like YouTube Music's:

- Filters: *Not sure*, *Found*, *Not found*, *Left out*, *All*.
- Leaving out a song that's already in the playlist takes it out again (an unlike, an
  unfollow); a song that was in your playlist before the import stays. Picking another song for
  one that's in swaps them, in the same place.
- A song you left out can be **put back** as it was (not sure, not found or found); found, it
  goes into the playlist again.
- Each song shows what it was (title, artist, album) and what YTMP picked, with its cover.
  Tap it to see, one under the other: the song **on Spotify**, what it's **matched to** now
  (or YTMP's guess, with *This one is right*), the **other options** it found, a **search of
  your own** and **leave it out**. Tap an option's cover to **listen** to it (on this device
  only, from 30 s in; not in the room), or **hold** it for the song menu (to add it to the
  queue and listen with seeking); tap the option to pick it.
- *Accept all* for when the ones it wasn't sure about look right.

A song you pick is remembered, so it's right in the next import too.

## Settings

Set for each import before it starts.

- **Add songs I'm not sure about without asking**: off.
- **Music videos when there's no song version**: on. YTMP prefers the song itself (the
  album version) over its video.
- **Liked songs** (where it goes, with the lists): into a playlist *Liked on Spotify*
  (default), or as likes on YouTube Music (slowly; thousands of likes at once look like spam
  to YouTube).
- **Podcasts**: the shows you follow are followed on YouTube Music, saved episodes go into a
  playlist.
- A list of more than 5,000 songs (YouTube Music's most for a playlist) becomes several
  playlists.

## Listening history from the Spotify export (planned)

Not built yet. The same zip has what you played on Spotify in the last year
(`StreamingHistory_music_*.json`: when a song ended, its title and artist, and how long you
listened). It can join your YTMP [listening history](history-and-recommendations.md#listening-history),
like a [Google Takeout import](history-and-recommendations.md#importing-from-youtube-music-google-takeout)
does for YouTube Music.

**What to import** gets one more part, under the playlists, when the zip has a history:

- ☐ **Listening history** · *8,214 plays of 1,930 songs, 3 Dec 2025 – 1 Dec 2026*. Off by
  default (it's a lot of looking up).
  - ☑ **Only songs I played at least** [2] **times**: fewer songs to look up; one played once
    says little about your taste.
  - ☑ **Leave out plays shorter than 30 s** (they count as skipped otherwise).
  - ☐ **Podcast episodes** (`StreamingHistory_podcast_*.json`): episodes you listened to.
- Under it, what that comes to: *about 1,100 songs to look up, about 1 h 15 min* (songs
  already looked up for the playlists, or in an import before, don't count).
- Without a YTMP account on a server (the history lives there), the part shows but can't be
  ticked: *Log in with your YTMP account to bring your listening history along.*

How it goes, once it's ticked:

- Its songs are looked up with the playlists' songs, in the same import (one bar, each song
  once). The plays go into your history when their songs are found, marked **imported from
  Spotify**, with the time you played them; how much was heard comes from the export itself,
  so skipped songs are known (unlike Takeout).
- Songs YTMP isn't sure about wait in *Checking songs* like the others; songs not found
  leave their plays out.
- The song graph learns them as imported, like Takeout's (the same slider for how much they
  count, and the same "confirmed" rule for links that happened once).
- Importing the same export again adds nothing; *Remove* on the history page takes this
  import out of the history and the graph again.
- Spotify's *Extended streaming history* (asked for separately, all years, a different
  file) can come later in the same way.

## Not included

- As far as we know the export only has playlists **you made** (not Spotify's own, such as Discover Weekly,
  nor ones you only follow) and it's a snapshot: later changes on Spotify don't come along.
- Your Spotify listening history isn't imported yet (see the plan above).
