# Design guide

One page. Every rule has its reason, most of them measured (`tools/ui-bench`); a screen that needs an exception says why in its code.

## Principles

1. **The music first.** The cover, the title and what's next are the biggest things on a screen. Buttons stay quiet until you need them. *(Spotify and YouTube Music users complain most about clutter around the player.)*
2. **What's next is never hidden.** The queue is what YTMP is about, so a piece of it shows in the player. *(In YouTube Music, Spotify and Apple Music the closed player shows either no queue, or takes the lyrics and Save away for it.)*
3. **Common things in reach.** On a phone, what you do often sits in the bottom three quarters; the top is for where you are. *(A thumb doesn't reach the top of a 915 px screen.)*
4. **Nothing only by gesture.** Swiping and holding are faster ways to do something a button also does. *(Nobody finds a swipe that nothing shows.)*
5. **Answers within 100 ms**, even on a slow phone. Work that takes longer starts after the screen has changed. *(Beyond 100 ms a press feels ignored.)*
6. **One thing, one look.** The same row, sheet and button everywhere. *(Every exception is something to learn.)*

## Rules

| | Values | Reason |
|---|---|---|
| **Type** | 12 · 14 · 16 · 20 · 28 px; regular and bold only | 12 for times and labels, 14 for second lines and buttons, 16 for titles in rows, 20 for headings, 28 for the one title of a screen. Medium (500) isn't installed on every computer: on Windows the app then mixes two typefaces. |
| **Space** | 4 · 8 · 12 · 16 · 24 · 32 px | Steps you can see. Inside a row 12, page edges 16, between sections 32. |
| **Corners** | 4 px small covers · 8 px cards and panels · 16 px sheets · round for buttons and people | The corner grows with the thing. Songs and albums are square, artists and people round. |
| **Greys** | background, surface, raised, line, muted text, white | Higher up is lighter. No other greys, no see-through white on white. |
| **Colour** | Red: progress, and the one main action. Otherwise white on grey | Not done everywhere yet: red still also marks errors, leaving, and things that are switched on. The cover may colour the player's background. |
| **Contrast** | 4.5:1 for text, 3:1 for large text and icons | Readable in sunlight. Text on a cover always has a shade under it. |
| **Touch** | 48×48 px, also when the icon is 24 | Google's own minimum for Android; the space around an icon belongs to it. |
| **Motion** | 150 ms for a change in place, 250 ms for something that slides in; ease-out | Short enough never to wait for. Only position and opacity move. With reduced motion nothing slides. |
| **Text** | Plain words, sentence case. Small capitals only for the 12 px label above a title or list | Sentence case there was tried: none of three judges liked it better. |
| **Pressed** | With a finger, a button dims to 60% at once | You see it was felt, before anything loads. |

## Rows

A song row is 64 px high (60 px or less with a mouse): a 48 px cover, the title (16, bold when it's playing) over the artist (14, muted), then the time or ⋮. The whole row can be pressed, edges included. In the queue the handle comes last.

## Sheets

Everything that slides up from the bottom has the same handle, the same 20 px title, the same close button, and closes with a swipe down, a tap outside, or Back.

## Desktop

The same parts, with room: more columns, never bigger text. What's a sheet on a phone is a menu or a panel beside the page. Everything also works from the keyboard, with a focus ring you can see.

## Buttons in a row

On a phone an album's or playlist's *Play* and *Shuffle* share the first row, half each; the smaller ones go under them **with their words**. Only a button whose icon is clear by itself (the pin) goes without, with a name for screen readers. A button that looks small still takes 48 px (`.hit`, `.tap` in `app.css`). Nothing moves under your finger: what loads later has its place kept.
