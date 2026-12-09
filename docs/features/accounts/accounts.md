# Accounts

YTMP accounts are **optional**. Everything basic (hosting, joining as a guest)
works without logging in.

> Status: built are accounts and logging in, custom roles, listening history, the linked
> YouTube Music account, moving your rooms between devices ([room sync](../rooms/room-sync.md)) and
> accounts-only servers, and your song menu layout. Not built yet: YTMP playlists, linked
> media servers, other saved preferences (theme, room defaults beyond roles) and per-room
> access control.

## What an account is for

### Room transfer
Move a room to another of your devices, for example from a phone to a PC, taking
everything with it. Can be started from the current device, the target device, or your account. See
[room lifecycle](../rooms/room-lifecycle.md#transfer).

### Access control
Room admins can restrict a room to **account holders only**
(see [room management](../rooms/room-management.md#access-control)).

### Custom roles
Edit the default roles and create your own. They are applied to rooms you create
(see [roles](../rooms/room-management.md#roles)).

### Playlists & preferences
YTMP playlists, your [song menu](../ui/menus.md#customisable-) layout ✅, your [theme](../ui/README.md#themes)
and your room defaults are saved to your account.

### YTMP playlists

- A playlist can contain songs from **different sources** (YTM, local files, media
  servers, …).
- Playlists are **private** or **public**.
- They can be **shared** with other people, with a permission per person: **view** or
  **edit**.
- Playlists can be [imported](../music/importing-playlists.md) from YouTube Music, a Spotify export
  and others; a YTMP playlist is then a choice next to a YouTube Music playlist.
- With a linked YouTube account you can also **create** YTM playlists.

### Friends ✅
Add friends on your server, make groups of them, and share songs that show on their Home
(see [friends](friends.md)).

### Linked media servers
Link a file server, Plex server or other music server to search and add songs from it.
A server can have several addresses (local first, internet as fallback), and can be
shared with a room (see [sources](../music/sources.md#where-sources-are-added)).

### Listening history
Optional history of every played song, used for recaps and radio/mix
(see [history](../music/history-and-recommendations.md)).

### Linked YouTube account
A YTMP account can be linked to a **YouTube account**. This lets the user:

- see their YouTube Music **playlists** and **likes**
- **edit** playlists and likes from within YTMP

**On your own phone** ✅ (first step): in the app, the avatar in the room's header (or
*Library*) signs in to YouTube Music on **Google's own sign-in page**; YTMP never sees the
password. The sign-in stays **on that phone** (not in backups) and is only used for the
phone's owner:

- **Home** shows your own suggestions (your quick picks, mixes, listen again).
- **Library** (bottom bar, like YTM): your playlists (Liked music first) and podcasts
  (including New episodes); they open like other playlist and podcast pages. A search field at the top finds them
  by name or author, also with typos (see [ui](../ui/README.md)).
- **Guests** in a room on your phone never see any of it: they get the general Home, and
  your library isn't reachable from other devices.
- **Like** ✅ (👍 next to the song in the full player; filled when you like it) and **Save to
  playlist** ✅ (also in the song menu): your own playlists, or a new private one.
- Playing songs doesn't use the sign-in (YouTube may flag accounts used for downloading).
- **YouTube Music history**: songs played on the phone (after 30 s, or to the end) are added
  to your YTM history, like YTM's own player does, so its suggestions learn from them. A
  setting in Settings → YouTube Music: **Off**, **Solo rooms** (default), or **All rooms** on this
  phone (also what friends add in a party).
- **Use your account for search and radio** ✅: your searches, the suggestions while typing
  and *Related* go through your YouTube Music account, and so do the radio and autoplay of
  rooms that are yours (every room on your phone; on a server, rooms your account owns), so
  they fit your taste like in YTM. **On** by default; a switch in Settings → YouTube Music. Friends'
  searches in your rooms never use it. If the sign-in stops working, search and radio carry
  on without it.
- **Like** ✅ is also in the song menu (right-click or ⋮).
- Signing out also forgets the sign-in page's session, so you can pick another account.

### YouTube Music on a server account ✅

On a YTMP server you can connect YouTube Music to **your YTMP account**: then your Home,
Library, likes, saving to playlists, the history setting and search and radio with your account work in rooms on that server, in
every browser where you're logged in. Only you see them.

- **Sign in with the YTMP app**: the app opens Google's sign-in page (after asking whether to
  send it to that server) and gives the sign-in to the server.
- **Paste from a browser**: copy the `Cookie` header of a music.youtube.com request (or the
  whole request, or *Copy as cURL*) from the developer tools and paste it.
- The server keeps the sign-in **encrypted** (with a key from its module key, not stored in
  its database) and only sends it to its YouTube Music module. Changing the module key
  means signing in again.
- History on a server: **Off**, **Solo rooms** (your solo rooms), or **All rooms** you're in.
- **One YouTube Music sign-in for both** ✅: in the app, a server page offers **"Use <name>
  from this phone"** when the phone is signed in (one confirm, no Google page). The other way,
  on the phone **"Use the one from your account on <server>"** takes the sign-in your server
  account has (one confirm). The server only gives the sign-in to you, logged in on its own
  pages; room hosts never get it.

### Your playlists and thumbs ✅

- **Dislike** (hold thumbs up, in the full player, the player bar and the song menu; or a
  thumbs-down button, which is off by default in the player and the song menu): like YouTube Music, it suggests fewer songs like it. In a **solo** room the
  playing song is also skipped (if you may skip); in a party it keeps playing, it's everyone's
  music. Settings → Player can show the dislike button (or show it dimmed), Settings →
  Song menu can show *Dislike* in the menu.
- **Your own playlists** (opened from your Library): remove songs (song menu → *Remove from
  this playlist*), drag them to another place, **rename** and **delete** the playlist (the ⋮
  next to its name). A deleted playlist leaves the Library and the sidebar right away, also
  while YouTube Music still lists it for a while. In Liked music, *Remove from Liked music*
  takes the like away.

### Your YouTube Music in rooms on other hosts ✅

When you log in to a room on someone else's phone or server with your account, your server
asks *"Also use my YouTube Music there"* (on by default, remembered per host). Then your Home,
Library, likes and saving to playlists in that room come **straight from your server**; the
host never gets your sign-in. The page there only gets a pass that's good for your YouTube
Music on your server: not a login, and it can't delete or change playlists, change settings
or sign out (do that on your own server). Your YouTube Music must be connected to your
account on your server for this. With *Use your account for search and radio* on (your
server's setting), your searches, suggestions and *Related* there go through your account
too, and so do radios **you** start there (Start radio, Autoplay this): your page brings the
songs. When that radio runs low, the room goes on with its own. Not yet: plays there going
into your YouTube Music history.

**Your own phones don't ask** ✅: a room on a phone that's logged in with your account (in the
app on that phone) opens straight away in your other browsers, with your YouTube Music and
history, without *"Join rooms on … as …?"*. It's not the phone's word for it: your server
checks that it's one of your phones (see [how](../../implementation/auth.md#your-own-phones)).
Phones logged in with someone else's account, and other servers, still ask. **Settings →
Account → Join my phones without asking** (on by default) turns it off: then your own phones
ask too. An answer you gave a host before in that browser stays (a yes, or a yes without your
YouTube Music); after *Not now*, the phone's page doesn't check by itself for a week, but its
**Log in** button goes straight in.

## Log in once ✅

- On a server, one login covers everything there: logging in on the account page also logs
  you in for its rooms (and your name is filled in when you join a room).
- In the app, logging in on your server's pages also logs in the phone's own pages, and the
  other way round. A browser on another device logs in once itself.
- **Another host's pages** (your phone on the Wi-Fi, in your laptop's browser): when they
  don't know you yet, they quickly check with your server whether this browser is logged in
  there. The first time, your server asks *"Join rooms on <host> as <name>?"* (or *Not now,
  join as a guest*); after a yes, that host logs you in by itself, without asking your name.
  Not logged in there, or the server can't be reached (no internet): the host asks your name
  as before, with a **Log in** button. *Not now* isn't asked again for a week. Your own
  phones don't ask at all ([above](#your-youtube-music-in-rooms-on-other-hosts-)).
- **Your phone's YouTube Music on your other devices**: the account the phone's own pages are
  logged in with is the phone's **owner**. Logged in with that account on another device (in a
  room on the phone), you get the phone's YouTube Music too: your Home, Library, likes, and
  search and radio with your account. Nobody else does.

## Accounts-only servers ✅

A server setting (`accounts.guests = false`): without an account, people only see the login
page. Joining or creating rooms, search and everything else needs an account (of this
server, or a server it trusts). Speakers and TVs still get the audio.

## Creating an account

Who can create an account on a server is set in the **server config**: open sign-up,
invite only (the default), or only the server admin creates accounts. The **first account**
made on a new server becomes the **server admin**, who makes invite links and accounts,
can set someone's password (there is no e-mail) and can make other accounts server admin
too (see the [admin page](server-admin.md#admin-page-)).

Accounts are a **username and password**, shown as `username@server`. You always log in on
your own server's page; a room on another host only gets proof of who you are, never your
password.

## Auth servers

There can be **multiple YTMP servers**, and each can act as an **auth server**. An
account belongs to one auth server.

- To join a room **with your account**, the room's host must use your account's auth
  server, **or** a server that **trusts** it. Servers can be configured to trust other
  servers.
- Otherwise, you can still join as a **guest** if the room allows guests.

## Authentication on phone hosts

A phone host has no account database of its own. It can:

- **use a YTMP server for authentication**, so account holders can join and
  "accounts only" rooms work, or
- **not use a server**, so only **guests** can join.

Implementation: [implementation/auth.md](../../implementation/auth.md).
