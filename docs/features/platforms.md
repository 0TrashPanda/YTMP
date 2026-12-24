# Platforms

| Platform | Host | Client | Notes |
|----------|:----:|:------:|-------|
| **Linux server** | ✅ | — | Serves the web interface. Rooms are created and joined through the browser. |
| **Android phone** | ✅ | ✅ | Can host (including solo) and join. Can work without a server. |
| **Web browser** | via server | ✅ | A browser is always a client, but through a server it can *create* a room or solo room and become its admin. |
| **Desktop app** (Windows, Linux) | via server | ✅ | Like a browser, but with its own window and it does its own YouTube Music lookups, see [below](#desktop-app-). |

Other platforms (macOS) use YTMP **through the web browser**. **iOS is not supported**: iPhones can open the web UI, but
playback in the background is unreliable in Safari and won't be worked around.

The Android app needs **Android 11 or newer**.

## Key properties

- **Hosting/joining from almost anywhere**: any device with a browser can create or
  join a room on a YTMP server.
- **Serverless use**: an Android phone can host on its own, including fetching music
  through an [on-device source module](music/sources.md), so YTMP works without a
  server.
- **Local network**: when a phone hosts, other devices on the same network can join it.
- **Accounts on phone hosts**: a phone host can use a YTMP server for authentication.
  Without one, only guests can join.

> Note: on a server, the *server process* is the actual host (it keeps the queue and
> controls playback), while the person who clicked "Start the party" (or "Start solo") in their browser is the **admin**
> of that room. On Android, the host device and the admin are the same.

## Android app

- **Background playback**: music keeps playing with the screen off or the app in the
  background.
- **Media controls**: lock screen and notification controls, and headphone / Bluetooth
  buttons (play/pause, next, previous).
- **Home screen widget** ✅: like YouTube Music's. The song's art in a circle, a play/pause
  button on its bottom left and a thumbs up on its top right, in the phone's own colours
  (Material You, from Android 12). Tap the art to open the app. Play/pause works like the lock
  screen's (in a party, pausing only stops it on your phone); the thumbs up adds the song to
  your Liked music (it only shows when you're signed in to YouTube Music, and not for your own
  music). It shows the song that plays here, on your speakers or in the room you're in, and
  keeps the last one (paused) when the app is closed. Resizable; long-press the home screen →
  *Widgets* → *YTMP*.
- **Offline** ✅: without internet, cached and downloaded
  songs (*Local → Cached on this phone*) and the phone's own music still play, in a solo room
  or in a room on the local network.
- **App updates**: the app is distributed through GitHub Releases, so it **checks for new
  versions itself** when it starts and offers to download and install them (Update / Later /
  Skip this version). The settings (avatar → App) show the version and have **Check for
  updates**. ✅
- **YouTube keeps working** ✅: when YouTube changes something, the app gets the fixed
  yt-dlp (the part that talks to YouTube) within a day, without an app update, and goes back
  to its own if the new one doesn't work.
- **Logs**: the app keeps a log of the last 7 days (at most 20 MB, deleted by itself);
  **Send logs** in the settings shares it, to report a problem. ✅ It also notes everything
  you could hear as a stutter (what happened, when, on which network) and sums up each song,
  so a stutter on the road can be looked at afterwards
  ([the stutter log](../implementation/outputs/playback-health.md#the-stutter-log)). ✅

## Desktop app ✅

An app for **Windows and Linux** that shows YTMP in its own window, next to the browser and
the Android app. Rooms, accounts and your rooms on all your devices come from your YTMP
server, like in a browser; **everything YouTube** happens on your own computer:

- **Songs play straight from YouTube on your computer**: it looks them up itself, so the
  server doesn't have to stream them to you and its links never fail because you're on
  another network. (*Settings → Where songs play from* can change the order, as in a browser.)
- **Search, Home and the pages** (artists, albums, playlists, podcasts, lyrics) come from
  your computer too, so they work the same when the server's YouTube is having a bad moment
  (or is blocked for a while). When your computer's lookups don't work, the server's are used.
- **Your YouTube Music sign-in** (next, not built yet): sign in in the app, or take the one from your account on
  the server (one confirm), like the Android app. It stays on your computer.
- **Media keys and the system's media controls** (Windows' media overlay, the Linux
  desktop's media widget) show the song as YTMP and play, pause and skip, also when the
  window is in the background, while the song plays on the computer, and also while the room
  plays on speakers near the computer (*Play on → Near this computer*) and not on it, like the
  phone app while casting (Pause asks first in a party; from the background it doesn't pause
  the others). On Linux they didn't up to 0.60.2 (no song, buttons did nothing); the app now
  has its own, still to be checked there.
- **Your music files and a song cache** on the computer, both off by default, see
  [sources](music/sources.md#local-music-): they play from your own disk.
- **Opens the room you were in** when it starts (*Settings → App*), like the Android app.
- **Logs** (*Settings → App*): the app keeps a log of the last 7 days (at most 20 MB, deleted by
  itself), like the Android app. *Open logs folder* shows the folder with the logs in the
  file manager; *Copy logs* puts them on the clipboard (the app's version, its host's and its
  module's log), to paste where you report a problem. Song names and requests, no passwords.
- **Speakers near this computer**: *Play on → Near this computer* lists the Chromecasts,
  Sonos speakers, MPDs and TVs on the computer's network, also when your server can't reach
  them.
- **Nearby rooms**: the start page lists the public rooms phones on the computer's network
  host, like the Android app; click one to join. *Back to your server* on the phone's page
  goes back.
- **Songs from your phone**: *Copy from my phone* (YTMP open on the phone), or *Send songs to
  my computer* on the phone, copies the songs the phone keeps over Wi-Fi.
- **The first start** asks for your server's address, like the Android app.
- **Its own title bar**, dark like the rest of the app, with the window's buttons. *Settings →
  App → Show the title bar* can hide it: the window then gets the system's own frame (Windows'
  title bar; on tiling desktops like Hyprland none at all).
- **Updates itself, like Discord**: when it starts, a small window checks for a new version
  and installs it right away, with a progress bar, before the app opens; with *Settings → App
  → Ask before updating* on, the app opens and asks first. A new version found while the app
  is open (it looks every few hours, when your server was updated, and with *Check for
  updates*) shows right away in a dialog with the release notes, *Restart now* and *Later*;
  after *Later*, the green arrow in the title bar brings it back. Its YouTube part updates itself more often,
  because YouTube changes often.
- **Closing it stops playing here**: the room hears at once that this computer stopped (and
  pauses when nothing else plays it), instead of playing on for a minute to nobody.
  *Play here* stays on for next time; after an update it opens in the same room and plays on.
- **Offline** ✅ (built, not yet tried in the released app): when your server can't be
  reached at the start (no network, say), the app opens its own page and goes straight into a
  solo room on this computer. The songs saved here play: the song cache (*Local → Cached on
  this computer*) and your music folders; its radio takes YouTube Music's when there's internet,
  else the songs here (with the copy of your song graph). Search and new songs need the
  internet. Your settings come along (a copy from the last time you were on your server), and
  *Settings → App* works as always. *Try your server again* on its start page goes back when the
  server answers; the first start page also has *Play offline*.
- **Carrying on when the connection drops** ✅ (built, tried against a local server, not yet in
  the released app): in a room on your server, a short drop changes nothing (the page
  reconnects). When the connection stays gone for 15 seconds and the song has ended, a room
  that only you play here moves to this computer, with the same code, queue and history, and
  plays the next song (1–2 s for the window to switch). Songs not saved here are skipped and
  marked *not on this computer*; with internet but your server down, every song plays. When
  others are in the room, a speaker or TV plays it, or it's paused, nothing moves: *Keep
  listening on this computer* offers it. When your server answers again the room goes back at
  the next song (right away when paused), with what changed here; plays here count in your
  history. If someone else used the room on your server meanwhile, nothing is overwritten:
  *Your server's room went on without you* opens it, and the one here stays yours.
- **Download**: an installer for Windows, and one file (AppImage) for Linux that runs on
  every distribution.

Not planned: party rooms on the computer itself (a server or the phone does that; offline
it's a solo room), and macOS.

## Install from the browser ✅

On https (a server behind Caddy, say) the web app can be installed from the browser's menu
(*Install* / *Add to Home screen*): it gets an icon and opens in its own window without the
address bar. The app's own files are kept on the device, so it opens fast, and the page is
still shown when the server can't be reached for a moment. Music and rooms always need the
server. Not in the Android app (it has its own), and not on a TV's party screen. On plain
http (`http://<ip>:8080`) browsers don't allow it.
