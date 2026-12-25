# Android App

## Client mode (milestone 2) ✅

- The WebView loads the **web app straight from the server** (`http(s)://server/`), so the app
  and the server's UI can never get out of sync, and there is no CORS. A small bundled page
  (`assets/setup.html`) asks for the server address the first time.
- The web app detects the app through the `YtmpNative` JS bridge and then uses a
  `NativePlayer`: instead of playing audio itself, it sends the playback target (song,
  stream URL, proxy URL, position, host time, clock offset, volume) to the app on every change.
- `PlaybackService` (Media3) plays it and does the drift correction. Media buttons (lock
  screen, notification, headphones, Bluetooth) are turned into **room commands**
  (`window.__ytmpNative.onCommand`), so they control the room, not just this phone.
- Losing audio focus or unplugging headphones stops playback **on this phone only**.
- *Keep playing with other apps* (`PlaybackTarget.mixWithOtherApps`, Settings → Sound):
  `setMixing` tells ExoPlayer not to handle audio focus (`setAudioAttributes(…, false)`), first
  thing in `apply`, so it never holds focus and no later song or restart asks for it. No focus
  means nothing can take it from us and we take it from nobody. Becoming noisy is separate and
  stays as set. Android doesn't say a call started to an app without focus, so while playing
  like this a loop reads `AudioManager.getMode()` (no permission needed, every 500 ms):
  anything but `MODE_NORMAL` (`isCallMode`: ringing, a phone call, an internet call) makes
  `correct` pause the player here. The room isn't told, so it goes on, and after the call the
  usual correction applies, as when a call takes the focus.
- `RoomPlayer` (the session's `ForwardingPlayer`): with others listening along (not
  `alone`), `pause()` (lock screen, notification, earbuds taken out or tapped) stops playback
  here instead of pausing the room. Next, previous and seeking are only offered with
  `PlaybackTarget.canSkip` / `canSeek` (the page's `skip` and `seek` permissions);
  `updateCommands()` tells the session's listeners when that changes.
- The earbuds' own `KEYCODE_MEDIA_PAUSE` goes through `MediaSession.Callback.onMediaButtonEvent`
  (`Earbuds`; the media notification's controller is left alone): it stops playback here and
  sets `stoppedBy` (`EARBUDS`; the lock screen's pause sets `LOCK_SCREEN`, and the earbuds'
  `KEYCODE_MEDIA_PLAY` is then swallowed). The song stays loaded, paused, so the lock screen
  keeps it; `RESUME_WINDOW_MS` (30 min) later it's unloaded. The next play (`RoomPlayer.play()`) calls
  `resumeHere()`: `SetListening on` over the follower's connection, playing right away even
  with the page frozen (`resumedHere` until the page's target has "Play here" on again), and
  status `resumed`, on which the page calls `enable()`. The page switching "Play here" on or
  off, or any other stop, clears it.
- Next, previous and seek go to the page too while the app is on screen (`askSink` is set
  from `onStart` to `onStop`), else straight to the room.
- `pause()` while not playing here goes to the page (`PlaybackHub.askCommand` →
  `onAskCommand(command, at)`), which runs it if it doesn't interrupt anyone, asks when the
  page is visible and the press is under 5 s old, and otherwise drops it.
- **The player follows the room itself** (`RoomFollower`). Android's WebView **freezes
  the page** after about 5 minutes hidden (screen off): timers, fetches and WebSocket
  messages stop, even with renderer priority *important* and the foreground services
  running. The room then kept playing, but the phone stopped at the end of the song. So the
  page also sends the room's address, code and its guest token, and `PlaybackService` opens
  its **own connection** with `attach` (see [protocol-messages](../protocol/protocol-messages.md)). While
  that is connected, the song, stream, proxy URL, playback clock, clock offset and "alone"
  come from it; the page still decides "Play here", volume and sync offset. Media buttons
  go over it too. If it can't connect, the page's target is used as before.
- Losing audio focus stops playback here at once and sends `SetListening off` over the
  player's own connection, since the page may be frozen.
- **Between songs and while paused** (`PlaybackService`): while "Play here" is on and the room
  has a song, the player stays in the foreground (`onUpdateNotificationAsync`; Media3 1.11
  ignores the flag in the older `onUpdateNotification`, so until Dec 2026 this did nothing), also
  paused, so it stays on the lock screen and keeps network in deep sleep (Android cuts background
  apps off).
- **A song tapped, then the screen off** (`holdWhileLoading`): Media3 shows its notification
  (and keeps the service in the foreground) only once a song is loaded. Right after the app
  starts nothing is, and the service lives only by the page's connection to it: the screen
  going off during the song's lookup (a few seconds) ended the service, and the song started
  only when the app was opened again. Now, while the app is still on screen (Android allows a
  foreground start only then), the service shows a notification of its own under Media3's ID as
  soon as a song is picked to play here; Media3's replaces it once the song is loaded.
- **A YouTube link refused past its first MB** (`refusals`, `warmHost`): the player plays what it
  loaded (about a minute) and only fails once that runs out. At the first 403 the phone opens the
  host's link for the song (`proxyUrl`) and holds it, so the host fetches the whole song with a
  link of its own meanwhile; when the player fails it continues from the host at once, instead
  of then waiting ~10 s for the host's TV-player lookup.
  While the room plays it also holds its own wake and Wi-Fi lock (high-performance, like
  ExoPlayer's): ExoPlayer's locks end with each song, and a Galaxy A20e (Android 11) dropped
  Wi-Fi within a second in deep sleep, so the next song never loaded. Play/Pause pressed while
  the room connection is down is sent when it's back (within 15 s). A room pauses after three
  songs in a row fail to load, instead of skipping through the whole queue.
- **Battery:** drift correction (`PlaybackService`) only runs while this phone plays. Alone,
  it measures every 250 ms right after a load or seek (to catch a slow start), then once a
  second, since only drift over 1.5 s matters then. The room page only ticks its progress
  bar while the room plays and the page is visible.
- Known limitation: swiping the app away from recents stops playback, because the room
  connection lives in the page.
- Debug builds enable WebView debugging (`chrome://inspect`) and log the page's console to
  logcat (tag `YtmpWeb`).

## Host mode (milestone 3)

- The app runs its **own host** (`LocalHost`): the shared `host/` module on Ktor CIO, port
  **8765**, with the web app bundled in the APK (copied to app storage on first start). The
  app's WebView opens it at `http://127.0.0.1:8765/`, which is the app's home screen.
- **YouTube Music on the phone** (`OnDeviceYtm`): the Python code from `ytm-module/` run with
  **Chaquopy** (Python 3.14, ytmusicapi + yt-dlp). Measured on a Pixel 7: Python starts in
  0.4 s, a search takes ~1.5 s, resolving a stream ~1.5 s.
  Python does one thing at a time, so **a stream lookup goes first** (`PlaybackFirst`): while
  one runs, everything else on Python (the radio, lyrics, pages, searches) waits for it, up
  to 8 s, so a song that has to start isn't slowed down by them. Not the song cache's own
  lookups: what it fetches in the background (`SongCache.fetch`: kept playlists, prefill, the
  next song) runs in `BackgroundWork`, so its lookups wait like other work and hold nothing
  up. Up to 0.60.2 they went first too: a third of the phone's like-button lookups took 3–9 s
  while the cache was filling.
- **yt-dlp updates itself** on the phone, so a YouTube change doesn't have to wait for an app
  release: `OnDeviceYtm` gives the module `noBackupFilesDir/ytm-module/` (not in backups)
  before anything imports yt-dlp; once a day it looks for a newer one on PyPI and uses it from
  the next start, falling back to the bundled one when it fails (see
  [ytm-module](../sources/ytm-module.md#yt-dlp-updating-itself-)). The yt-dlp in use shows after the app's
  version in *Settings → App* (the bridge's `appVersion` adds it once the module started) and
  at the top of *Send logs*.
- **yt-dlp's JavaScript** (`JsEngine`): yt-dlp has to run YouTube's player script to solve its
  challenges; without a JavaScript runtime it only gets a reduced set of formats (and warns).
  The phone can't start Deno as a program, so the app hands yt-dlp the **WebView's own
  JavaScript engine** (`androidx.javascriptengine`, V8 in a sandboxed process):
  `ytm-module/ytmp_ytm/jsc.py` is a yt-dlp challenge provider that runs the same scripts as
  for Deno (the `yt-dlp-ejs` package) in it. A fresh isolate per run; when the sandbox's
  process dies it starts a new one. On a WebView without the sandbox, or one that can't take
  big scripts (the player is ~3 MB), yt-dlp works as before, without JavaScript. Set up on the
  first stream lookup (connecting waits for the main thread). Takes ~1.3 s, only for lookups
  that need it. The engine is bare V8 and runs the script as strict code, while the scripts
  are made for Deno, Node and Bun: what they use of those (`structuredClone`, since
  yt-dlp-ejs 0.9.0) `jsc.py` puts on `globalThis` first. An error in the script is passed on
  with the first line of its message (V8 adds the minified line, ~70 KB) and isn't run again
  in a new sandbox; only a sandbox that died is.
- **PO tokens** (`BotGuard`): YouTube's BotGuard runs in a hidden WebView, so lookups can
  carry a PO token and YouTube's bot check comes later. See
  [ytm-module](../sources/ytm-module.md#youtubes-bot-check-and-po-tokens-).
  Chaquopy 17 supports AGP up to 9.2, so the project uses AGP 9.2.1.
- **Who can do what:** only the phone itself (loopback) can create, list and close rooms, and
  join **solo** (private) rooms. Friends on the same Wi-Fi can join **public** rooms at
  `http://<phone-ip>:8765/room/CODE` (QR code in the share sheet).
- **`HostService`**: a foreground service (type *connected device*) while the phone has public
  rooms or a room is playing, with a "Hosting …" notification and *Stop hosting* (closes the
  public rooms, pauses solo ones). An idle solo room doesn't need it. To save battery the locks
  are only held while a room plays: a **wake lock** (songs move on with the screen off, also
  when only speakers or friends listen) and a **Wi-Fi lock** (high-performance; the next song
  must load). An idle public room holds neither: a friend's request wakes the phone.
- Chromecast, Sonos, MPD and amplifier zones discovery (`CastFinder`, `SonosFinder`,
  `MpdFinder`, `ZoneFinder`, all on `NsdFinder`) run while the app is on screen, or while a public room plays. A device leaves
  the list when mDNS says it's gone (after 30 s, in case it's back right away), when a new
  search doesn't find it within 20 s, and when the phone is on another Wi-Fi network
  (`WifiWatch`: another address range or router, or off Wi-Fi for over a minute). A device a
  room still plays on stays while the room reaches it (the phone's search sometimes loses
  every device at once for a minute or two while they play on): it goes once the room stops
  playing there, or once its connection has failed for 2.5 minutes (`DeviceDriver.lose`,
  `keepAfterFailingMs`; not for zones). The phone's own Wi-Fi drops for about a minute now and
  then, and the search and every connection fail together; the room keeps the TV or speaker
  and plays on there once the phone is back. Off Wi-Fi for over a minute counts as lost the
  same way, not as another network.
- **Cloning onto the phone** (bridge `cloneRoom`, version 6): from another host's page in the
  app, the page hands over a copy of the room; the app makes it on its own host and the page
  opens it there (`http://127.0.0.1:8765/room/CODE#owner=…`). From the phone's own page onto
  your server: `POST /api/rooms/clone-to-server`, forwarded with your host token (`RoomSync`).
  See [room lifecycle](../../features/rooms/room-lifecycle.md#cloning-a-room).
- **Party screen on your own TV** (bridge `castScreens`, `showCastScreen`, `stopCastScreen`,
  version 7; `setCastScreenVolume`, the TV's volume, version 22): in a room on another host, the phone's Chromecasts show that room's `/tv` page
  with DashCast (`LocalHost.castScreens`), see
  [chromecast](../outputs/chromecast.md#from-the-app-in-a-room-on-another-host-).
- **Speakers near the phone** (bridge `nearby`, `playNearby`, `stopNearby`,
  `setNearbyVolume`, version 8): in a room on another host, the phone plays the room on its
  Sonos speakers, Chromecasts, MPDs and amplifier zones itself (`LocalHost.nearby`), see
  [chromecast](../outputs/chromecast.md#speakers-near-the-phone-in-a-room-on-another-host-).
- **Local music** (bridge `phoneMusic`, `setPhoneMusic`, version 10): the music on the phone
  in the Local tab (`PhoneLibrary`, Android's media store; asks for `READ_MEDIA_AUDIO` once),
  see [local music](../sources/local-music.md).
- **Microphone** (Recognize a song): the page's `getUserMedia` reaches
  `WebChromeClient.onPermissionRequest`, which grants it to the app's own pages only, after
  asking Android for `RECORD_AUDIO` the first time (see
  [module API](../sources/module-api.md#recognize-a-song)). Bridge version 13 (reading a Pixel's Now
  Playing notifications) is gone: the microphone icon replaced it.
- **Sleep timer** (bridge `sleepTimer`, `setSleepTimer`, page callback `onSleepTimer`,
  version 12): the page sets it (`PlaybackHub.sleep`: a time, or the end of a queue item), and
  `PlaybackService` runs it, so it keeps going with the page frozen: it fades `exo.volume`
  over the last 10 s, then pauses a solo room (`PlaybackTarget.solo`, over its own room
  connection) or stops playing here (`stopHere`) in a shared room, and clears the timer. In a
  browser the page runs the same rules itself (`lib/sleepTimer.svelte.ts`).
- **Equalizer** (bridge `equalizer`, `setEqualizer`, page callback `onEqualizer`, version 14):
  `EqualizerProcessor` is an audio processor in ExoPlayer's `DefaultAudioSink`, running an
  `Equalizer` (a peaking biquad per band, the same filters as the browser's Web Audio ones,
  then the headroom gain) over the decoded 16-bit or float sound; switched off, it copies the
  sound as it is. `Equalizers` keeps one `EqSettings` per output in the `equalizer` shared
  preferences (`speaker`, `wired`, `bluetooth:<name>`, `usb:<name>`, …) and follows what media
  plays on (`AudioDeviceCallback`; Android 13+ `getAudioDevicesForAttributes`, before that
  Bluetooth before USB before wired before the speaker). The processor reads the current
  setting for every buffer, so a change, or other headphones, is heard at once. The page only
  shows and sets the setting for the current output (`lib/equalizer.svelte.ts`).
- **Accounts** (`AuthLink`): the phone can be linked to a YTMP server on its home screen; then
  account holders of that server can join its rooms (see [auth](../auth.md)). The WebView keeps
  that server's pages in the app, for logging in.
- **Discovery** (`Nearby`): public rooms are announced with mDNS (`_ytmp._tcp`, TXT
  `code`/`name`/`v`), and the start page lists rooms found on the network. Not yet verified
  between two phones: the dev PC's firewall blocks mDNS on Wi-Fi.
- **Rooms survive app restarts** (`PhoneRoomStore`, SQLite `ytmp.db` in app storage): each
  room is saved about a second after it changes, and every 15 s while playing (for the
  position). They come back paused; the stream is resolved again on *play*. Which speakers a
  room played on is not kept.
- Android's asset packer skips folders starting with `_` by default, which dropped the web
  app's `_app/`; `ignoreAssetsPattern` is overridden for that.

## Structure

- **Kotlin app** that contains the host core (when hosting), the on-device YTM module
  (Chaquopy), and a **WebView** that shows the shared Svelte frontend.
- The WebView talks to the native side through a **JS bridge**.
- When hosting, the app also runs the **HTTP/WebSocket server** (Ktor) that serves the web UI
  and the room to other devices on the network.
- Rooms are kept in a local SQLite database, settings in SharedPreferences (see
  [storage](../storage.md)).

## Audio playback: native

**Decision:** audio on Android is played **natively** with **Media3 / ExoPlayer**, not
inside the WebView.

- The WebView UI only **controls** playback through the JS bridge (play, pause, seek,
  volume) and receives state updates (position, buffering, errors).
- A Media3 **MediaSessionService** (foreground service) gives:
  - background playback with the screen off
  - lock screen and notification controls
  - headphone / Bluetooth / car buttons
- ExoPlayer can do **gapless** playback, **crossfade** (two players) and loudness
  normalisation. Not built yet: crossfade and loudness normalisation.
- **Your devices** ✅ ([feature](../../features/playback-and-outputs.md#your-devices)): while
  it plays a room, `PlaybackService` tells the room the phone's **media volume** (a
  `ContentObserver` on the system settings sees the volume buttons) over the player's own
  connection, and turns the media volume to what another device of yours set (`RemoteVolume`,
  watching `Participant.volumeChanges`), also with the page frozen. The page tells the room
  the phone's name (bridge `deviceName`, version 15: Android's device name, or the model).
  Switching *Play here* from another device is the page's (`lib/listenRequests.ts`): the
  phone is only listed while its page is connected.
- **Where the song comes from** ✅: `PlaybackService` tells the page on every load
  (`PlaybackHub.audioSource`, `kind:itemId`: `onStatus("source:…")`, and bridge `audioSource`,
  version 17, which the page asks again on every room change since a frozen page misses
  statuses): saved on the phone or served by itself as host → `device`, through the host or the
  host's own `/api/audio/…` → `host`, otherwise `youtube`. The page shows it only while that
  item is the room's current one: the next song's link can take seconds, and the app loads it
  only then.
- **Media controls while it plays on speakers** ✅
  ([feature](../../features/playback-and-outputs.md#media-controls-while-casting)): when the room
  has a song, *Play here* is off and it plays on the host's active outputs or on speakers this
  phone plays itself (`NearbySpeakers.playing`), `PlaybackService` swaps the session's player
  for `SpeakerPlayer` (a `SimpleBasePlayer` with nothing to play): the room's song, position
  and buttons as room commands, and a remote `DeviceInfo` whose volume is the speakers'
  (`SpeakerGroup`: the loudest one's level, changes scale all of them, the balance kept also
  through 0). The page says the room plays on outputs (`elsewhere`, so the player's own room
  connection follows it with the page frozen), may set their volume (`canSetOutputVolume`) and
  the setting (`volumeKeys`). While that player is in use, `MainActivity` sets the session as
  its `mediaController` (`PlaybackHub.speakerSession`), so the volume buttons go to it while
  the app is on screen and Android shows its volume panel for the speakers.
- **Home screen widget** ✅ ([feature](../../features/platforms.md#android-app)):
  `NowPlayingWidget` (an `AppWidgetProvider` with `RemoteViews`, `res/layout/widget_now_playing.xml`,
  `res/xml/widget_now_playing.xml`) and `Widget`, started by `YtmpApp`. What it shows comes from
  the media session: `PlaybackService` publishes `PlaybackHub.session` (the merged target's item,
  and the session player's `playWhenReady`, or the room's `playing` with nothing loaded here) on
  every player event and target change; without the service, from the page's
  `PlaybackHub.target`. The last song and its art (cut to a circle, 480 px, in `filesDir`) are
  kept in SharedPreferences `widget`, so it shows after a restart. Play/pause calls
  `PlaybackHub.sessionPlayPause`: the session player's own `play()`/`pause()` (so `RoomPlayer`'s
  rules apply, as on the lock screen), or a room `Play`/`Pause` with nothing loaded here; with
  no room in the app its button opens the app. The thumbs up (`WidgetLikes`) uses
  `PUT /api/me/likes/{songId}` like the page: the page says where (bridge `setLikes`: its own
  origin with its host token, or your server and token after `useYoutubeFrom`; only accepted
  from the app's pages), and both sides tell each other about likes (`likeChanged` and
  `onLiked`), so the full player and the widget agree. From Android 12 the colours are the
  system's dynamic ones (`values-v31/colors.xml`: `system_accent1_*` for play/pause,
  `system_accent3_*` for the like) and `Widget.fit` scales the circle and buttons to the
  widget's size (`setViewLayoutWidth`); Android 11 gets fixed colours and a 140 dp widget.
- The **sync logic** (clock offset, drift correction, see
  [playback-sync](../outputs/playback-sync.md)) is implemented twice: in TypeScript for browsers, and in
  Kotlin for the native player.

In the browser, the frontend plays audio itself with HTML audio / the Web Audio API.

## Ready at start ✅

`LocalHost.start()` starts Python and the YTM module in the background (`OnDeviceYtm.warmUp()`:
imports, `YtmCore`, YouTube Music's visitor ID), so the first search or page after the app
starts doesn't wait for it: 2.2 s → 0.8 s for the first search on a Pixel 7. Then it starts
yt-dlp's JavaScript engine and BotGuard (~1.3 s and ~1 s), which the first song's lookup
started before (estimated; not measured on a phone yet). The phone's own music (with *Music on
this phone* on) is read then too.

## Debug builds next to the real app ✅

A debug build (`./gradlew :android:assembleDebug`) is its own app, *YTMP debug*
(`dev.trashpanda.ytmp.debug`, `applicationIdSuffix`), with its own data, and its host on port
**8766** instead of 8765 (`BuildConfig.HOST_PORT`), so it installs and runs next to a release
build on one phone. The web app asks the app for its own pages' address
(`YtmpNative.homeOrigin()`) instead of assuming port 8765.

## App updates ✅

`Updates.kt`: at app start (once per process, not in debug builds: they're signed with
another key) the app asks the GitHub API for the releases (pre-releases included: every 0.x
is one) and compares the newest one with an APK to its own version code (`1.2.3` →
`1002003`, as in `android/build.gradle.kts`; up to 999 minors and patches, and higher than
every code of the old `10203` kind up to 0.60.2). A newer one is offered in a dialog with the
release notes (without their Install part); *Skip this version* is remembered. Update
downloads the APK into the cache (`updates/`) with a progress dialog and opens Android's
installer through the FileProvider (`REQUEST_INSTALL_PACKAGES`; Android asks once to allow
installs from YTMP). The settings call it through the bridge (version 5: `appVersion`,
`checkForUpdates`).

## Logs ✅

- `assets/logback.xml`: logcat, plus files in `files/logs/` (a file per day, split at 2 MB,
  7 days, at most 20 MB), not in backups. The app's own lines go through `Log.kt` (slf4j,
  same API as `android.util.Log`), the shared code logs through slf4j, and the Python
  module's `logging` is sent there too (`core.log_to` → `PythonLog`), yt-dlp included.
- The player logs each song it loads (direct or through the host, link host and expiry, never
  the whole URL), player errors with their cause, and buffering longer than 3 s. Errors and
  long buffering in rooms on another host are also sent to that host (`HostReport`,
  `POST /api/log`), so the server's log shows what listeners hear.
- *Send logs* (bridge `shareLogs`) puts all files in one text file with the app version and
  phone at the top, and opens the share sheet.
