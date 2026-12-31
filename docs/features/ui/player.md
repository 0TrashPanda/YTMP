# Player

Like YTM:

- **Everything responds right away** ✅: play, pause, next, previous, seeking, playing a
  song, starting a radio and changing the queue show at once, without waiting for the room.
  When the room says no after all (not allowed, a song that's too long), it goes back and a
  message says why. A new song shows as loading while it's looked up, not as paused.

- **Mini player** ✅ (phones): at the bottom of every page, a card over the page. The song, **Play on**
  (cast icon), play/pause and next, and a thin progress line on a solid track. Under the
  title: what's next (*Next:* and its title) when something is queued or in autoplay, else the artist. **Tap it or swipe it up** to open the full player (in a party room it opens on Up next, so the queue is one tap away); swiped, the player comes up with the finger, like YTM, and slides back down when let go low (a quick flick up opens it).
- **Full player** ✅: the album art (with its blurred colours behind it), the song (the
  artist, album and podcast open their page), the position (click or drag to seek), previous,
  play/pause, next (and back 10 s / ahead 30 s for episodes, as set in *Settings → Playback →
  Podcasts*: back 5, 10, 15 or 30 s, ahead 10, 15, 30 or 60 s), with **shuffle** and
  **repeat** on either side for music, like YTM. At the top: close (˅) and the song menu (⋮).
  Below the controls it says where the music plays, which opens *Play on*, with **Start radio** (an outlined button)
  beside it (starts a radio from the song). On phones the **next song** shows under that, in
  the box with the tabs (each tab with its icon); tapping it opens Up next (not on a screen under 720 px high, where
  the cover gets that room). Who added the song shows only in party
  rooms. For example "Playing on this device and Kitchen", or *Not playing here. Tap to
  listen*; speakers this phone or computer plays the room on itself (*Near this phone*,
  *Near this computer*) and TVs showing the [party screen](party-screen.md) count too. On a computer, while the room plays but not on this device (also when speakers or TVs play it:
  *here* is this device), the player bar says **Not playing here** next to a highlighted **Play here**; while it plays
  on speakers or TVs, the bar's Play on icon is lit, with their names next to it on a wide screen. *Settings → Solo
  rooms → "Playing on" in the player* hides both in solo rooms. **Swipe down**, the ˅ or the phone's **Back** closes it.
- **The song's genre** ✅ ("Pop", from Apple or Deezer: [genres](../../implementation/sources/genres.md)):
  a small label before *Added by*, once it's known. Tapping it opens YouTube Music's page for
  that genre (its songs, playlists, music videos and albums), when YouTube Music has one.
- **Where the song comes from** ✅: while it plays on this device, a small label next to
  *Added by* (desktop: next to the time in the player bar): **YouTube** (straight from
  YouTube), **Server** or **Host phone** (the host sends it: saved there, its music files, or
  YouTube's link through it when the direct one doesn't work here), or **This phone** (saved
  on the phone, or its own music when it hosts the room). It shows once the song has loaded
  here (a new song's YouTube link can take a few seconds). In the app it can change during a
  song: *YouTube* becomes *This phone* when the whole song is saved on the phone, which it then
  plays from.
- **Up next / Related** ✅ tabs: at the bottom of the full player on phones (tapping one
  slides it up over the player, and so does **swiping a tab up**; swipe it down, from the tabs or from the list once it is
  scrolled to the top, or tap the handle to close it), next to the album art on desktop. *Up next* is the queue
  (see below); *Related* is [find similar](../music/history-and-recommendations.md#find-similar)
  for the current song. *Lyrics* ✅ sits between them (see [lyrics](#lyrics)). On a phone the
  open sheet keeps **the song playing** at its top ✅ (art, title, play/pause and next, like YTM;
  tap it to go back to the player). *Settings → Player → Song playing above Up next* (on by
  default) can leave it out.
- **The song playing is marked** ✅ in lists (search, albums, playlists, Quick picks, Up next)
  like YTM: bars over its art (instead of its number on an album), moving while it plays and
  standing still while paused.
- **Next when the room votes to skip** ✅: for people who may only vote, Next votes (red
  while you've voted, pressed again takes it back) and shows the votes so far, like *1/2*.
  See [vote to skip](../rooms/queue.md#vote-to-skip-).
- **Desktop** ✅: the player bar stays at the bottom (controls, the song, volume, repeat,
  shuffle, Play on, Play here, ˄ to open the full player); the full player opens above it. Like YTM,
  **clicking anywhere on the bar** (not on a button) opens or closes the full player,
  the position line along its top seeks where you click it (or drag it; it takes clicks a few
  pixels above and below the line too), and the song shows **Artist • Album • Year**; the
  artist and album open their page. A **like** button sits next to the song.
  With the full player open, the song is only in the bar (the
  full player shows the art and Up next / Related), the top bar (search) and the left side
  stay, and **clicking the
  art plays or pauses**, like YTM (a play or pause icon pops up on the art for a moment). The art is always square and never cut off at the top or
  bottom, as big as the space allows.
  **Upright screen** ✅ (*Settings → Look*, on by default): on a big screen that is taller
  than wide (a monitor turned on its side), the art is on top and Up next / Lyrics / Related
  below it, instead of side by side.
- **Image quality** ✅ (Settings → Look): **High** (default) loads sharp pictures, on
  big screens bigger than YTM lists them (like YTM, Google's pictures are asked for at the
  size shown, e.g. 1200 px album art in the desktop player); **Low** loads at most 300 px
  pictures, to save data.
- **Small pictures first** ✅: big pictures (cards on the home page and in search, the
  player's art, the top of album, playlist, podcast and artist pages) show a small version at
  once and the sharp one as soon as it's in, so a page fills quickly on a slow connection.
  Often the small one is there already, from a list or the player bar. Not on Low quality.
  Settings → Look → **Small pictures first**: **Small** (default, 120 px), **Tiny** (60 px:
  quickest, blurrier at first) or **Off** (wait for the sharp one).
- **Dislike button in the player** ✅ (Settings → Player): in the full player (next to like
  and save, beside the artist) and the player bar on computers. Hidden (the default: hold thumbs
  up to dislike), Dimmed (darker until you point at it) or Normal.
- **Swiping up on the player's tabs** ✅ (Settings → Player): opens **that tab**
  (default) or **always Up next**, wherever on the tabs you swipe The sheet comes up with the finger, like the player.
- **Order of the player's tabs** ✅ (Settings → Player): **Up next first** (default,
  like YTM: Up next · Lyrics · Related) or **Related first** (Related · Lyrics · Up next).
- **Related** ✅ (Settings → Player): **Fitted to you** (default: your YouTube Music account's
  radio and the song graph, like Find similar) or **Without your history** (YouTube Music's
  similar songs without your account, the same for everyone). Radio, autoplay and Find similar
  don't change.
- **Up next opens at the current song** ✅, right away (no scrolling down to it), with
  the last 3 played songs above it and what's next below. *Settings → Player → Song playing in
  Up next* puts it at the **top** (default), in the **middle** or at the **bottom**, with an
  **offset** in songs: 0 to 5 from the top or bottom (default 3), or up to 3 higher or lower
  than the middle. It sits higher while too little has played to fill the space above. When the song changes while it's open, it glides along.
- **Reduce motion** ✅ (Settings → Look): **Like this device** (default, the phone's or
  computer's own accessibility setting), **On** or **Off**. On, the player and sheets appear
  without sliding, nothing pops or scrolls smoothly, and the bars on the song playing stand
  still; what shows that something is loading stays, standing still.
- **Messages** ✅ (like "Added "One More Time" to the queue") show just above the player bar
  (and the phone's bottom bar). *Settings → Look → Combine messages* (on by default) shows one
  at a time, and ones that follow each other become one: three songs added quickly say *Added 3
  songs to the queue*, with one **Undo** that takes all three out again. *Where messages show*:
  **in the middle** (default) or, on a computer, **at the bottom left** like YTM. Swipe one down
  to hide it. Screen readers read them out. *How long messages stay* ✅ (4, 6, 8 or 12 s,
  default 6): how long one with **Undo** stays; a plain one stays half as long, what others in
  the room did and the Undo after removing songs 8/6 as long (so the default is as before), and
  closing a room from the room list keeps its Undo as long as a message with Undo.
- **Volume slider in the player** ✅ (*Settings → Player*, off by default; phones, computers
  have one in the player bar): under the controls. While speakers play (the room's own, or the
  ones near a phone that says its volume) it's the room volume, moving them together as in
  *Play on*; else this device's volume in YTMP.
- **Long titles slide** ✅ in the full player, like YTM: a song title too long to fit waits,
  slides along slowly to show the rest, and starts over. *Settings → Player → Slide long
  titles* (on by default) switches it off (cut off with "…" then); never with Reduce motion.
- **Rows on Home** ✅ (carousels) show dots for where you are; with a mouse, **‹ ›** next to the
  section's title move it along, like YTM.
- **With nothing playing** ✅ the player bar's controls are greyed and it says *Search for a song
  to start*.
- **Something missing** ✅ (a name, a room code): pressing Join, Solo or Party says so at that
  field (it gets the focus, shakes and says *Enter your name first*), instead of the buttons only
  looking faded.
- **Search and Home that couldn't load** ✅ say so, with **Try again**.
- **Phones with a notch or gesture bar** ✅: the top bar, the bottom bars, the full player,
  search and Settings keep clear of them; sheets are at most as tall as the part of the screen
  you can see.
- **Dialogs and sheets** ✅ (menus, Play on, Share, Settings): the keyboard stays inside while
  one is open (Tab goes round, the page behind can't be reached), Escape closes it, and closed,
  the keyboard is back where it was.
- **Video pictures** ✅ (Settings → Look): songs from a music video only have a
  wide picture. **Crop** (default, like YTM) fills the square; **Fit** shows all of it, with
  bars above and below.
- **The logo** ✅ always goes to Home (closing the full player); on Home already, it loads new
  suggestions, like pulling down.
- **Bottom bar** ✅ on phones: Home, Search, Library (with YouTube Music sign-in), Local (when
  there's [local music](../music/sources.md#local-music-)) and **Queue**, which opens the full
  player with Up next showing. A party room has **Room** in place of Queue: the room's name and
  settings, how to join (QR code, the code, Invite, copy the link), the people here with their
  role (or *App closed*; *See all* opens People), **Playing on** with the room volume
  (one slider for its speakers, read-only without the permission; *Play on* picks speakers), and
  Leave room. Desktop has Room on the left side. The page you're on has a light pill behind its icon, like YTM.
  (With only Home there's no bottom bar: search is at the top.)
- **Desktop layout** ✅, like YTM: a **left side** with the logo, Home, Library, Local and (wide
  screens) your playlists with their covers, and a search field above them; narrower screens get YTM's mini version (icons with small
  labels). No bottom bar on desktop, and the search box starts where the page does. From 1280 px
  wide, **Up next stays beside the page**, so you see the queue change while you search.
- **Space plays and pauses** ✅ the room, like YTM (not while typing). A button you click
  doesn't stay focused, so Space never presses it again; one reached with **Tab** does, and
  Space presses it.
- **Later: smoother swipe-down** of the full player. Now it only follows the finger and
  jumps closed (or back) on release; it should feel like YTM's: the player shrinks into
  the mini player as you drag, with momentum (a quick flick closes it), and an animated
  spring back when you let go too early.
- **Volume sliders** ✅ (player bar, *Play on*, speakers): **scrolling** over one moves it
  2% per wheel notch, finer than YTM's jumps.
- **Play on** ✅ lists **this device** first (on/off, its volume and its sync
  adjustment), then the speakers and TVs the host found.

## Moving and removing songs in Up next

- In *Up next*, **hold** a song (or right-click it) for its menu; with a mouse a ⋮ also shows
  on hover, in the place of the song's length, like YTM (touch screens: hold and let go, or ⋮
  there when the setting for it is on). Touch screens also have a drag handle at the end of each
  song that moves it straight away; with a mouse there is none. **Swipe a song left** to remove it, like YTM (the menu has *Remove* too,
  also for the current song: the next one plays). Both [settable](README.md#gestures).
- There is no *Move* action: songs are moved by **dragging** them in *Up next*, by any
  part of the song: with a mouse press and move up or down; with a finger hold it a moment
  (it lifts), then move (held and let go without moving: Hold's action). ↑ ↓ on a song move
  it with the keyboard. The song
  stays under the pointer while the list scrolls (the mouse wheel, or holding it near the
  top or bottom edge, which scrolls the list). Played
  songs, upcoming songs and autoplay songs are one list: any of them can be dragged
  anywhere in it. A played song dragged below the current one plays again; an autoplay
  song dragged into the queue becomes yours.
- **Tapping** a song in *Up next* jumps to it; tapping an **autoplay** song makes it play
  next instead.
- The **current song** keeps playing when it's dragged elsewhere, like YTM's one list: the
  songs it's dragged past change sides. Down past upcoming songs, they count as played
  (skipped); up past played songs, they play again after it. Removing it lets the next song
  play.

## Lyrics

> Built.

- The **Lyrics** tab of the full player (between *Up next* and *Related*, like YTM): the
  current song's lyrics, **synced** when they're timed (they open at the line being sung,
  which is white, and the list scrolls along; tap a line to go there, if you may seek),
  otherwise plain text. It
  says where they're from. Not for podcast episodes.
- Works for **every source**, including local files and media servers later.
- Sources: **[LRCLIB](https://lrclib.net)** (free, synced lyrics, looked up by title,
  artist, album and duration) first, then the source module's own lyrics (YouTube Music's,
  often timed too). Timed lyrics win over plain ones.
- **Karaoke mode** (a room switch: *Karaoke* in the Lyrics tab, or in the room settings, for
  people who may change them): the **party screen** and everyone's **full player** show the
  lyrics large instead of the album art: big lines that glide up as the song goes, the line
  being sung bright in the middle and the others dimmer, fading out at the top and bottom.
  Plain lyrics scroll along with the song. The party screen keeps the song, its progress
  and a smaller code to join, and leaves out what's next. Sizes are set in pixels from the
  space there is (a Chromecast's old Chrome has no container units), and only transform and
  opacity animate, so it stays smooth on a TV.
