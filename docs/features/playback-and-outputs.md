# Playback & Outputs

Audio can be played in two kinds of places: on **host outputs** and on **clients**.

## Client playback

**Any client can play the room's audio** on its own device, unless the room's
permissions say otherwise (permission: *Play audio locally*).

- All playing clients stay **in sync** with the room's playback position.
- **A new song starts together** ✅: it waits until every phone, browser, TV and speaker
  playing the room has loaded it, then starts for all of them from the beginning, so nobody
  misses its first seconds. How long it waits for everyone is a room setting (*Starting a
  song*: 2 s by default, up to 10 s, or 0); a slower one joins late. It never starts before
  at least one of them has it, however long that takes, so alone you always hear it from the
  start. When none of them can play it, it's skipped (three in a row: the room pauses).
- **A song ends when its audio ends** ✅: a phone, browser or the desktop app that plays a
  song to its end tells the room, and the next one starts for everyone, also when the
  listing's length was wrong or missing (the room used to wait for that length, or play on
  until someone skipped). Only near the end of the song and where the room is, so a device
  that's behind or whose song broke off can't skip it for the others.
- This is the main way to hear a **server-hosted** room, because the server may be a
  remote machine without speakers.
- Each client can turn local playback on or off at any time, and controls its own
  local volume.
- **Solo rooms play on your device by default** ✅ when you open them (in a browser, from
  your first tap or key press, since browsers only allow audio after one). Switching
  *this device* off in a solo room is remembered for that room. Another app taking the
  audio stops it for now but doesn't count as switching off.
- **Press play to play here** ✅ (*Settings → Playback*, on by default): in a solo room
  where the music isn't playing anywhere (no device with *Play here* on, no speaker or TV),
  YTMP's Play button (and the space bar) also switches *this device* on, so pressing Play is
  always heard. Not in a party room, and not while it plays on another device, speaker or TV:
  then Play just plays the room there.
- **Next while paused** ✅ (*Settings → Playback*): **Plays the next song**
  (default, like YouTube Music) or **Stays paused** (the next song loads, the room stays
  paused). Also for the notification's, lock screen's and keyboard's Next. It needs *Play /
  pause*; without it Next only skips. (`Skip` with `play`; an older host just skips.)
- **Start radio** ✅ (*Settings → Playback*): **Keep played songs** (default) or
  **Clear played songs**: Start radio also clears the history above the current song, like
  YouTube Music (see [queue](rooms/queue.md#autoplay-queue)).
- **Headphones disconnected** (unplugged, Bluetooth gone) is a setting in the app (profile
  menu): **Pause** (default; pauses the room like YTM when you're the only one listening,
  otherwise stops playing here), **Stop here**, or **Keep playing** on the speaker.
- **Earbuds taken out, lock screen pause** ✅: earbuds (and a tap on them) send *pause*.
  While others listen along, that and the notification's and lock screen's pause stop the
  music on your phone only, like unplugging, and it goes on for everyone else; alone, they
  pause the room like YTM. (A browser's media keys do the same.) **Putting the earbuds back
  in** plays it on your phone again, and so does the lock screen's Play after its own pause
  (the song stays there, paused): for 30 minutes, and not once you switched *Play here* on or
  off yourself. After the lock screen's pause the earbuds don't start it. **Not playing on your phone**, the
  earbuds' and lock screen's pause ask first like YTMP's own Pause (below) when that would
  pause the others: with the app open the question shows, otherwise nothing happens.
- **Lock screen Next, Previous and seeking** ✅ only show for whoever may skip or seek right
  away (the *Skip* and *Seek* permissions: the owner and DJs by default, not listeners).
  With the app open (the notification pulled down over it) they ask first like YTMP's own
  buttons; from the lock screen they just happen. A browser's media keys likewise: asked with
  the tab on screen.
- <a id="media-controls-while-casting"></a>**Media controls while it plays on speakers** ✅ (app):
  when the room plays on speakers or TVs (the host's, or ones near your phone) and not on your
  phone, the notification and lock screen still show the song with Play/pause, Next, Previous
  and seeking, like YouTube Music while casting. Their volume slider is the speakers' volume.
  Pause asks first in a party like above (from the lock screen it doesn't pause the others).
  The desktop app does the same in the system's media controls for speakers near the computer
  ([platforms](platforms.md#desktop-app-)).
- **Volume buttons control speakers** ✅ (*Settings → Sound*, app, on by default): in that
  case the phone's volume buttons change the speakers' volume while the app is open, with
  Android's volume panel. Several speakers go up and down together, like a speaker group: the
  panel shows the loudest one, and each press changes all of them by the same share, so the
  balance you set per speaker under *Play on* stays (also for speakers that are louder at the
  same percentage). They act on the room the app has open. Changing speakers' volume needs the
  *Speaker Volume* permission; speakers your phone plays on itself don't.
- **Room volume** ✅: with two or more of the room's speakers or TVs playing, *Play on* starts
  with one **Room volume** slider for all of them, in the same way: it shows the loudest, and
  moving it changes each by the same share, so their balance stays. Each speaker's own slider
  stays under it; with one speaker there's only that one. It needs the *Speaker Volume*
  permission (Admin and DJ by default); without it the slider shows but can't be moved.
  Speakers someone's phone plays on itself (a room on a server) count too: the phone tells the
  room how loud they play, and the room volume turns them up or down on that phone, keeping
  their balance. That needs the app version that has it on that phone; an older app keeps its
  speakers' volume to itself. The party **Room** tab shows the same room volume.
- **Pause only stops it here** ✅ (*Settings → Playback*, on by default): in a party room
  while others listen along, YTMP's own Pause button stops the music on your device and it
  goes on for everyone else. When it isn't playing on your device, Pause pauses the room
  (asked first, below). Without the *Play / pause* permission (the default Listener), Pause
  always works this way.
- **Ask before interrupting a party** ✅ (*Settings → Playback*, on by default): in a party
  room, while others listen along and the music plays, pausing, seeking, skipping, going back
  or playing something else (Play now, a song in Up next, Start radio), an episode's speed,
  and switching off a speaker or TV that plays, first asks *"Pause for everyone?"* with
  **No**, **Just once** and **Always** (does it, and stops asking; the setting switches it
  back on). Not when everyone else in the room is logged in with your account (your own
  devices), unless a speaker or TV plays: whoever is near it hears it. The lock screen and the
  sleep timer don't ask.
- **Who did it** ✅: in a party room the others see a short note, like *Anna paused*, *Bram
  skipped "Song"*, *Anna jumped to 1:23*, *Bram is playing "Song" now* or *Anna stopped the
  music on Living room* (not when everyone else is on your account).
- Listening **alone**, a device that starts a song late (buffering) doesn't jump ahead: the
  room moves to where the device is, so there's no audible skip.
- Other rooms remember your last choice in the app.
- **Your devices** ✅: see [below](#your-devices).
- **Where the audio comes from** ✅: straight from YouTube when possible. YouTube's links
  only work on the internet connection of the host that asked for them, so elsewhere:
  - **the app** looks songs up itself, on the phone, and plays them straight from YouTube;
  - **a browser** does the same with **your own YouTube Music module** on your computer, if
    you set one up (*Settings → Where songs play from*: its address and key). It can be
    switched off (kept for later) or removed. It's checked when the page opens and every
    minute while it doesn't answer; meanwhile the room says so and songs play another way;
  - otherwise, or when that fails, the host streams the song to you (if the server allows
    that on your network, see [server admin](accounts/server-admin.md)).
  - **The order** ✅: in a browser, *Settings → Where songs play from* sets which way is
    tried first: the room's link, your own module or through the server (for example your
    module first). By default your own module comes first (the app's too), when there is
    one. When one doesn't work for a song, the next one is tried; through the
    server is always the last try.
    The room follows that ✅: when everyone playing along looks songs up first (and no
    speaker plays the room), the server doesn't look them up at all; and when the server
    can't look a song up (say YouTube stopped it for a while), the room plays on for those
    who can look it up themselves instead of pausing.
  - **The badge** ✅ next to the song (in the player bar and the full player) says where the
    sound playing on your device comes from: *YouTube* (the room's link), *Your module* (your
    phone, browser or computer looked the song up itself), *Server* / *Host phone* (saved there:
    its song cache, downloads or music files), *YouTube via server* / *YouTube via host phone*
    (the server gets it from YouTube right now and streams it to you), *This phone* or *This
    computer* (on your device: saved there or its own music). A song your phone or computer
    gets from YouTube right now, also in a room on your phone, says *Your module*: its song
    cache keeps it as it plays, so next time it says *This phone* / *This computer*. So does
    the next song the computer fetched while one played: you hadn't heard it yet. No badge
    when it plays on a speaker.
  - **Search and pages from your own module** ✅: with your own module on, search (and
    the suggestions while typing), Home, artist, album, playlist and podcast pages, pasted
    links and YouTube Music's lyrics come from it too, so YouTube sees your computer rather
    than the room's server. When it doesn't answer (or YouTube stops it for a while), they
    come from the room's server as before. What's yours stays with your YouTube Music
    sign-in on the server: your library, your Home, and your searches when *Use your account
    for search* is on. Radio and autoplay always come from the room.
  - When YouTube won't send a song for a while, the app tries it again a few times and the
    player says so, instead of staying quiet.

### Your devices

Signed in with your account on more than one device (a phone, a laptop) in the same room?
*Play on* lists your **other devices that play the room** under *Your other devices*, by
their name ("Pixel 8", "Firefox on Windows"), each with its own **volume slider**. Turn the
laptop down from your phone, like Spotify Connect.

- On a phone with the app, it's the phone's **media volume**, the one its volume buttons
  change; the slider moves along when someone presses them.
- In a browser it's the page's own volume slider.
- Only your own devices: someone else's, or a guest's, isn't listed. It needs no permission.
- Only devices in the same room. A device on an older version of YTMP shows without a slider.

**Switch *Play here* there** ✅: each of your other devices in the room has a checkbox that
switches *Play here* on or off on it, also when it doesn't play yet, like Spotify Connect.
The volume slider shows while it plays.

- A browser may only start sound after a click or key press on its page (unless the site may
  autoplay). Until then its checkbox can't be ticked, and *Play on* says to click once in
  YTMP on that device. The app always can.
- Each device decides: *Settings → Playback → Your other devices can switch Play here on*
  (the default) or *Only from here*. Then it's listed only while it plays.

## Host outputs

The host can also send audio to **output modules**. Outputs are **modular**.

| Output | Description |
|--------|-------------|
| Local device | The host's own speakers. On a phone host the phone plays as a client (*this device*); a server's own speakers: planned |
| Sonos ✅ | Streams to Sonos speakers over HTTP (see [implementation](../implementation/outputs/sonos.md)) |
| Chromecast ✅ | Casts to Chromecast / Google Cast devices: TVs, Nest speakers, speaker groups (see [implementation](../implementation/outputs/chromecast.md)). A TV or display can show the [party screen](ui/party-screen.md) while it plays |
| MPD ✅ | Plays on MPD (Music Player Daemon), e.g. a Raspberry Pi on a speaker or an amplifier, wired or over Bluetooth (see [implementation](../implementation/outputs/mpd.md)) |
| Amplifier zones ✅ | The rooms of a multi-room amplifier, each a speaker of its own, with a player (an MPD) on one of its inputs (see below and [implementation](../implementation/outputs/zones.md)) |
| TV with the YouTube app ✅ | TVs and projectors without Chromecast that phones cast to from the YouTube app: the room plays there in the TV's own YouTube app, with the video (YouTube songs only; see [implementation](../implementation/outputs/youtube-tv.md)) |
| Snapcast | Future idea: precise multi-room sync through a Snapcast server (see [future ideas](future-ideas.md#snapcast-output)) |
| Discord bot | Future idea: plays into a Discord voice channel (see [future ideas](future-ideas.md#discord-bot-output)) |
| … | Future output modules |

Outputs like Sonos, Chromecast, MPD, amplifier zones and YouTube TVs must be on the **same network as the host**. A phone
host or a home server can use them, a server in a datacenter can't.

*Play on* lists the speakers and TVs that are there now: one that's switched off, or that's
on the network your phone just left (another Wi-Fi), goes from the list. If the room was
playing there, it's switched off with a notice.

**Speakers near your phone** ✅: in a room on another host (a server), the app's *Play on*
also lists the Sonos speakers, Chromecasts, MPDs, amplifier zones and YouTube TVs on your phone's network that the host doesn't
offer itself, under *Near this phone*. Switched on, the phone plays the room there: it
follows the room, looks the songs up itself and serves them to the speaker, so it works
wherever the server is. They have their own volume slider, and a Chromecast TV can show the
[party screen](ui/party-screen.md) instead. It needs *play on your own device*; the room
keeps playing while they play, and everyone sees *plays on Woonkamer* next to your name.
The phone must stay on that Wi-Fi with the app running (it shows a notification, like
hosting); when it goes away, so do its speakers.

**Speakers near your computer** ✅: the same in the desktop app, under *Near this computer*:
the Chromecasts, Sonos speakers, MPDs, amplifier zones and YouTube TVs on your computer's
network, found while the app runs. Switched on, the computer plays the room there, with the
songs from your computer (its own music and song cache too). The first time, Windows asks
whether YTMP may use the network: allow it on private networks, or the speakers can't get
the songs. On Linux, a firewall has to let mDNS in (UDP 5353, firewalld's `mdns` service) or
no Chromecasts show up. A TV with Chromecast can also show the room's party screen from the
computer, like from the phone app, with a slider for the TV's volume (also from the phone).

**Amplifier zones** ✅: a house with a multi-room amplifier and a player on one of its inputs
(say a Raspberry Pi) describes them once, in a file on its own network. Every phone or home
server on that Wi-Fi then lists each room of the amp in *Play on* (*Keuken*, *Zithoek voor*),
with nothing to set up. Switching a room on switches it to the player on the amp; several
rooms play the same music together. Each has its own volume slider, which is that room's
volume on the amp. Switched off, the room goes back to what it had (the TV, muted or not), and
so it does when the music has been paused for 10 seconds: then it stays on in *Play on* and
switches to the player again when the music plays.
Picking something else for a room on the amp itself switches it off in YTMP. One player plays
one room's music: when another room switches on one of its zones, it gets the player, also
a room on another phone. Either way, when the last one is done the amp's rooms go back to
what they had before the first. A room can be left out of *Play on* (say the amp's
headphones).

Changing host outputs is a permission (see [room management](rooms/room-management.md#permissions)).

When **another app takes a speaker or TV** (someone plays Spotify on the Sonos, or casts to
the TV), the room lets go of it: it's switched off in the room, everyone sees *"Kitchen is
playing something else now"*, and the room doesn't take it back at the next song (it also
doesn't stop the other app). Switching it on again in *Play on* takes it back.

Implementation: [implementation/playback-sync.md](../implementation/outputs/playback-sync.md).

## Audio

> Planned. Built: songs follow each other without waiting for the next one to load (the
> host looks up the next song's stream ahead of time).

- **Loudness normalisation**: songs from different sources (YTM, local files, media
  servers) can differ a lot in volume. YTMP evens out the loudness so the volume does
  not jump between songs. Can be turned off.
- **Gapless playback**: no silence between songs (for example live albums or DJ mixes).
- **Crossfade**: optional fade between songs, with a configurable length. Off by default.

## Playing next to other apps ✅

Normally the app works like any music app: when an audiobook or a video starts, the music
stops playing on the phone, and starting music stops the other app. *Settings → Sound → Keep
playing with other apps* (in the app, off by default) lets both play at the same time:

- The music doesn't stop or get quieter when another app plays sound, and starting or resuming
  the music doesn't stop the other app. Nobody else in the room notices anything.
- **Calls** (a phone call or an internet call like WhatsApp, also while it rings) still make
  the music quiet on this phone, until the call is over. The room goes on, like without the
  setting.
- Unplugging headphones or Bluetooth disconnecting does what *Headphones disconnected* says,
  as always. Music and podcasts are treated the same.
- Other apps' sounds, like a navigation voice, don't make the music quieter either.

Implementation: [implementation/android-app.md](../implementation/apps/android-app.md).

## Equalizer ✅

Changes the sound of **your own device's playback**, like a phone's or a car's equalizer. In
*Settings → Playback*, where YouTube Music has it.

- **Ten bands** (31 Hz to 16 kHz), each 12 dB up or down, and **presets**: Flat, Bass boost,
  Less bass, Treble boost, Less treble, Spoken word (for podcasts), Loudness, Pop, Rock,
  Hip-hop, Electronic, Acoustic, Classical. Moving a slider makes it *Custom*.
- Boosting turns the whole sound down by the biggest boost, so it doesn't distort.
- **Per device**: in the app, the phone's speaker, wired headphones and **each Bluetooth
  device** (headphones, the car, a Bluetooth speaker) have their own setting. Connecting other
  headphones switches to theirs at once; settings shows which one you're changing. A device
  you haven't set has it off. In a browser it's one setting for that browser.
- It doesn't change the room or anyone else's sound, and not the speakers and TVs under
  *Play on* (Sonos, Chromecast, MPD, zones): only what plays on this device.
- In a browser, with the equalizer on, songs whose own link doesn't allow it come from your
  own module or through the host instead (see [implementation](../implementation/outputs/playback-sync.md#equalizer-in-a-browser)).

## Buffering ✅

When the only device or speaker playing a room runs out of data in the middle of a song, the
room waits there (the progress bar stops and shows *buffering…*) and goes on from the same spot
when the data is back: nothing is skipped. With several outputs on, they keep playing and the
slow one catches up, as before.

**On the phone** ✅ ([how](../implementation/outputs/playback-health.md)):

- A song loads **in one go** when it starts, and then the phone's radio can sleep: on mobile
  data that saves a lot of battery. A podcast episode loads 10 minutes at a time, so a long
  one you skip doesn't use up your data.
- The **next song** comes onto the phone while one plays (in the song cache), so it starts at
  once, also in a room on the phone, without waiting for YouTube.
- When the phone switches between **Wi-Fi and mobile data**, or loses the network for a
  while, the song plays on from what it has and loading goes on where it stopped.
- A song that was just kept in the song cache plays on as it is, without a hiccup.

## Skip silence in podcasts ✅

*Settings → Playback → Skip silence* (the app, off by default) skips the quiet
parts of an episode. Only while you're the only one listening: the room's position follows
your phone, as it does when your phone starts a song a moment late. With others listening,
or music playing, nothing is skipped. Not tried on a phone yet (see
[playback sync](../implementation/outputs/playback-sync.md)).

## Speed per podcast show ✅

*Settings → Playback → Podcasts → Speed per show* (off by default): the speed you pick for an
episode is kept for its show, and when an episode of that show starts, the room plays it at
that speed again. The room has one speed for everyone, so in a party it changes theirs too
(whoever has the setting on and may change the speed). Kept on your account, up to 200 shows.

## Sleep timer ✅

Stops the music automatically, for example when falling asleep. Like YouTube Music's, it's
in the ⋮ menu of the song that's playing (*Sleep timer*).

- Stop after a set time (5 / 10 / 15 / 30 / 45 minutes, 1 hour, or your own number of
  minutes), or **at the end of the current song** (*End of episode* for an episode).
- The volume fades out over the last 10 seconds.
- In a **solo room** it pauses the room. At the end of the song that means the next song,
  waiting at its start.
- In a **shared room** it only stops **your own device's playback**, and the room keeps
  playing for everyone else. So there it needs this device to be playing.
- One timer per device. While it runs, the full player shows how long is left (a moon on
  the player bar on computers); tap it to see it, change it or turn it off.
- In the app it keeps going with the screen off (the app's player runs it). In a browser
  it runs while the room's page is open.
- It fades this device's sound; speakers a solo room plays on just pause at the end.

## Known problems

### Firefox on Windows freezes while it plays

After 10–30 minutes of playing, the whole Firefox window stops responding (tabs, menus,
everything), while the music keeps playing. Seen on Windows 10 with Firefox 159; not on Linux.

It isn't YTMP. Windows has a service that passes "now playing" and play/pause to Bluetooth
headphones, the **AVCTP service**. On some PCs it stops answering after a while, even with no
Bluetooth device connected (a newer Bluetooth driver didn't help). Every update about what's
playing then waits for it forever, in Firefox and in Windows itself (the taskbar), until
Firefox's window freezes. Any site that plays music does this; YTMP can't leave it out without
losing media keys, and playing less often only makes it happen later.

**Fix:** open *Services* (Win + R, `services.msc`), open **AVCTP service**, set *Startup
type* to **Disabled** and click *Stop*. If it hangs on *Stopping*, restart the PC. Bluetooth
audio keeps working; only the headphones' own tap and button controls stop working, and
Bluetooth devices no longer show the song. To undo it, set it back to *Manual*.

Without changing Windows: in Firefox, `about:config` → `media.hardwaremediakeys.enabled` =
`false`. Firefox then doesn't freeze, but loses media keys and the Windows media overlay, and
Windows' own taskbar can still get stuck.

How it was found: [implementation/playback-sync.md](../implementation/outputs/playback-sync.md#known-problem-windows-media-controls-freeze-firefox).
