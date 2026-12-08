# Playback health on the phone

> Status: **built** in the Android app (`PlaybackService`, `Loading`, `PlayerHealth`,
> `SongCache.fetchNext`, `CrawlJob`). Found and checked on a Pixel 8 (Android 17) over USB on
> 2026-11-29; loading, network switches, the next song and the crawl job verified on the
> emulator. Not yet measured: the battery on mobile data in the field (see *Measuring* below).

Feature: [buffering](../../features/playback-and-outputs.md#buffering-), [logs](../../features/platforms.md).

What the phone's own player (ExoPlayer in `PlaybackService`) does so a song plays without
stutters and without keeping the mobile radio awake, and what it writes down when something
can still be heard.

## What was heard

A battery scan of a Pixel 8 showed YTMP as the top app, half of it the mobile radio (about
2 mAh per MB on mobile data against 0.008 on Wi-Fi, with 212 network switches in 4 hours).
The owner also heard stutters. A log of the phone playing (2026-11-29, on Wi-Fi) showed:

- **A song loaded again from the song cache in the middle of playing.** The song cache keeps
  what the player reads as it passes (`CacheSink`); once all of a song's bytes were read, the
  copy was complete, the song was in the cache, and at the next room update `apply()` saw a
  new source (`Source.SAVED`, a file) for the same item and loaded the song again from the
  file: a gap and a jump. It happened in every song played for the first time, a minute or
  two before its end (when all of it had loaded), or right after its end. AudioTrack had no
  underruns, ExoPlayer no buffering and no load errors.
- **5–8 s between songs** in a room on the phone: the room's host looked the next song up
  (yt-dlp) only when it came up.

## Loading

`Loading.control()`: ExoPlayer's default keeps 50 s ahead and tops that up in 1 MB steps, about
once a minute, so the radio woke up all through a song, each time with an LTE tail of several
seconds. Now it loads **up to 10 minutes ahead** (`AHEAD_MS`) and only starts again once less
than **60 s** is left (`REFILL_MS`):

- a song (almost always under 10 minutes) loads **as a whole, in one go**, right at its start;
  the song cache keeps it as it passes, at once;
- a podcast episode or a long mix loads 10 minutes at a time: a skipped hour-long episode
  costs at most 10 minutes of data (about 10 MB), not the whole file;
- ExoPlayer's audio memory limit (13 MB) stays, so a very high bitrate stops earlier.

The same on Wi-Fi: it costs nothing there and helps with switches. Local files (the cache,
downloads) load as before.

**Network switches** (`Loading.errors`): when Wi-Fi drops or mobile data comes back, the
connection breaks (`SocketException`, `UnknownHostException`, a timeout). ExoPlayer keeps what
it loaded and, on a retry, goes on from the byte where it stopped (a range request, in 1 MB
pieces as before: `ChunkedDataSource`). Before, three failures in a row became a player error,
and the app's fallback loaded the song from scratch from another source. Now connection
trouble is tried again 1 s, 2 s, … then every 5 s, up to 40 times in a row (counting starts
over once loading got further): about 3 minutes without any network before the fallback. A
refused link (403 and the like) is tried 3 times as before, then the fallback. A 1 MB piece
that ends before the file's known end is a broken connection too (`ChunkedDataSource.CutShort`),
tried again from that byte; before, it was taken as the end of the file, and the player had a
broken song. Checked on the emulator: Wi-Fi off a second into loading (to slowed mobile data),
then no network for 15 s, then Wi-Fi again: the song waited, went on loading where it broke
off, loaded whole and played, without a player error or a reload.

**Player errors that aren't the source's** (`recoversInPlace`): the fallback to the next
source (the song cache → direct → looked up on this phone → through the host) is for errors
of the source: a missing or unreadable file, a refused link, a file that doesn't parse or
decode, and errors nobody knows (`ERROR_CODE_UNSPECIFIED`). Errors of the player or the phone
say nothing about the source: a timeout in the player itself (`ERROR_CODE_TIMEOUT`: releasing
it, its foreground mode), a failed check in the player, the decoder or audio output being busy
or taken back (`DECODER_INIT/QUERY_FAILED`, `DECODING_RESOURCES_RECLAIMED`, `AUDIO_TRACK_*`).
Those load the song again from the same source where the room is now, up to 2 times per song;
after that the fallback comes anyway. Before, any error was taken as "this source doesn't
play": on 0.60.1 a phone that lost its network and stopped its player service got
*"Player release timed out"* and moved its song from the song cache to direct. The service
also lets go of the player before releasing it now, so an error from releasing reaches nobody.

**The song that plays stays loaded** (`keepsLoaded`): an item that plays isn't loaded again
because the song cache now has it, or because its own link is about to expire and is looked
up again (that used to pause it). A new song plays from the cache; a song that failed, or a new
link from the room, loads as before.

**The next song** (`fetchNext`, [song cache](../sources/song-cache.md#filling-it)): once a
song has loaded whole (`onIsLoadingChanged(false)` with all of it buffered), the room's next
song (the queue's first, else autoplay's) is fetched whole into the song cache, while the
radio is awake anyway. It then starts at once from the phone, without a lookup by the room's
host, and the radio sleeps until the song after it. Only songs the cache takes (no episodes,
nothing over an hour, the cache on, the keep setting), one at a time; also when a song is
added as next after this one loaded. The room's host looks its next song up ahead too
("warming up"); when both ask at once, the module looks it up once and both get that answer
(`YtmCore.stream`, a lock per song), so it isn't one more YouTube lookup.

Not done: a lower bitrate on mobile data; YouTube's audio is ~130 kbps already, and a song is
loaded once either way. The overlapping wake locks (`ytmp:host` for a room on the phone,
`ytmp:playback` and ExoPlayer's own) stay: each covers a case the others don't.

## The stutter log

`PlayerHealth` listens to the player (`AnalyticsListener`), the network and the phone, and
writes to the app's log files (logger `dev.trashpanda.ytmp.PlayerHealth`, shared with *Send
logs*). Each line that could be heard starts with **`stutter:`**:

| Line | What happened |
|---|---|
| `stutter: the sound ran dry at 93 s (no data in time; …)` | An AudioTrack underrun: the output had nothing to play. "wasn't fed for N ms: the phone was busy" when the player thread didn't run (CPU, throttling) |
| `stutter: out of data at 93 s (buffered ahead 0 s, loading true, mobile data)` | Buffering in the middle of a song; `playing again after N ms` follows |
| `stutter: jump (1600 ms out of step with the room)` | A sync seek (`SyncCorrection`) |
| `stutter: the playing song loads again (…)` | The same item loaded again while it played |
| `stutter: held back (another app has the sound for a moment)` | Playback suppressed (a transient audio focus loss) |
| `stutter: the audio output failed: …` | An `AudioSink` error |

And the context: `network: Wi-Fi -> mobile data while playing (buffered ahead 214 s)`,
`loading broke off at … (…): SocketException …`, `loaded for 4 s, now 212 s ahead (the whole
song)`, the phone getting hot (thermal status), headphones or Bluetooth connecting, and the
output a song plays on. When a song is left, one line sums it up, a warning when anything
could be heard:

```
song ytm:abc after 3.4 min: stutter: out of data 1× (1.5 s); loaded in 1 burst (3301 KB), 2 network changes
```

To look: *Settings → Send logs*, then search for `stutter:` and `song ytm:`. The sync lines
(`YtmpSync`) next to them say what the player was doing.

## The background crawl

`CrawlJob` (learning radios overnight) used to run its full 9 minutes every 15 minutes while
the phone charged on Wi-Fi, also when there was nothing left to learn, for hours. Now:

- it runs only while the phone is **idle** too (`setRequiresDeviceIdle`): not while you use it
  on the charger;
- every 30 s it asks whether the crawl or the playlist imports have work
  (`RadioCrawl.busy`, `PlaylistConverter.busy`: false when every radio is learned, the crawl is
  held, or paused after YouTube said no) and **ends early** when not;
- after runs with nothing to do, the next comes **later**: 15 min, 30 min, 1 h, 2 h, at most
  4 h (`CrawlJob.periodAfter`, the count in prefs `ytmp.crawl`); a run with work, or switching
  *Also overnight* on again, starts over at 15 minutes.

## Measuring

The battery, after installing a release on a phone, under similar signal:

```
adb shell dumpsys batterystats --reset
# unplug, play ~30 min on mobile data with the screen off, then plug back in:
adb shell dumpsys batterystats dev.trashpanda.ytmp > ytmp-after.txt
```

Compare the app's line under *Estimated power use*, and *Mobile network: … MB* and *Mobile
radio active: … Nx* in its block. Before (0.57.3): 53.8 mAh of mobile radio for 26 MB, about
2 mAh per MB, 18 radio activations in 4 h. The aim: well under 1 mAh per MB, about one radio
activation per song or two.
