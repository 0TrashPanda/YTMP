# Debugging

How a bug in YTMP gets fixed: not just the one that was reported, but the whole kind of
mistake it was. A bug isn't done when the error is gone. It's done when we know why it
happened, why nothing caught it, where else the same mistake sits, and what stops it from
coming back.

Steps 1–3 fix the bug. Steps 4–7 fix the *kind* of bug. Step 8 is the report.

**The two things that matter most, in this order:**

1. **Get to the bottom of it. Don't treat the symptom.** Keep going until the cause is
   something in our code or design, and fix it there. A fix at each place the bug shows up
   (resetting a checkbox after every switch) is treating the symptom; a design where it can't
   happen (a box that has no state of its own) is the fix.
2. **Fix all the related bugs.** Every bug is one sample of a mistake. Find every other place
   with the same mistake (step 4) and fix them in the same change.

## 1. Reproduce it first

- Make it happen on purpose before changing anything: in the runtime where it was seen (the
  desktop app's own Python in `AppData/Local/YTMP/resources/python`, the phone's Chaquopy,
  the server's image), not just in the dev setup.
- Then turn it into a **failing test**. If it can't be written as a failing test, the cause
  isn't understood yet.
- Look at what the app already knows: its logs (desktop: `AppData/Local/dev.trashpanda.ytmp.desktop/logs`),
  its state files, what the module says on `/info`.
- Keep the project's limits in mind: real YouTube lookups sparingly (the home network gets
  blocked), no sound on the home speakers or TV without asking, never a debug build on the
  owner's phone.

## 2. Find the cause, not the trigger

- **The trigger** is what set it off ("the app went back to the bundled yt-dlp").
  **The cause** is why that broke something ("loading yt-dlp a second time wraps urllib3's
  pattern a second time"). **Contributing factors** are why it could happen and why nothing
  stopped it ("the fallback reloads modules in the same process", "the test didn't check
  that lookups still worked").
- Keep asking *why* until the answer is something in our code or design that we can change.
- No fix before the cause is known. A fix that makes the error go away without explaining it
  usually moves the bug somewhere else.
- Check every explanation against evidence (a log line, a reproduction, a file's timestamp).
  When the evidence doesn't fit, say so instead of guessing.

## 3. Fix it, and prove the test catches it

- Fix it where the cause is, not where the error shows up.
- Run the new test **without the fix** (`git stash` the fix) and see it fail with the reported
  error, then **with the fix** and see it pass. A test that passes either way proves nothing.
- Run the whole test suite of the part you changed.

## 4. Name the kind of mistake, then find every other one

This is *variant analysis*: one bug is a sample of a pattern.

1. **Write the mistake down as a rule**, in general terms: "code that runs when a module loads
   and wraps whatever is there, run twice" — not "`Urllib3PercentREOverride` has no `sub`".
2. **Start with a search that finds only the known bug.** If it doesn't find it, the rule is
   wrong.
3. **Widen it one step at a time**, and look at every hit each time. Stop when most hits are
   noise.
4. **Search everywhere the pattern can live**, not just the file the bug was in: the other
   parts (`ytm-module/`, `host/`, `server/`, `android/`, `desktop/`, `frontend/`) and the
   libraries we depend on when they're part of the mistake (yt-dlp, ytmusicapi).
5. **Look at related names too**, not just the exact identifier: the same mistake under
   another name is still the same mistake.
6. Every hit is either fixed, or written down with why it's safe.

## 5. Make the mistake impossible, not just rarer

Finding every instance by hand doesn't scale and doesn't stop the next one. Prefer, in this
order:

1. **A design where the mistake can't be made**: an API, a type or a step that rules it out.
   (Trying a downloaded yt-dlp in a Python of its own means it's never reloaded in the app's
   process, whatever it patches when it loads.)
2. **A check that catches it automatically**: a test, a lint rule, a check in the build
   (like `pnpm build` checking for built-ins Chrome 90 doesn't have).
3. **A note where the next person will see it**: a comment at the risky spot, a line under
   *Gotchas* in `CLAUDE.md`, a line in these docs.

"Be more careful" is not a fix.

## 6. Fail soft

Ask how the app could have kept working, with a warning instead of an error:

- Does one broken part take down things that don't need it? (One broken album page is better
  than all lookups failing.)
- Does a fallback or recovery path leave the app in a working state, or just in *a* state?
- Does the user see a plain message with what to do, while the log has the details?
- Is there a cheap self-check (one real request after a fallback) that could notice the
  problem and pick the safe option?

Fallbacks and error handling are the code that runs least and is tested least, so they need
the most care.

## 7. Why didn't a test catch it?

There's always an answer, and it's usually one of these:

- **No test went through that path.** Add one.
- **A test went through it but checked the wrong thing**: which branch ran instead of whether
  the app still works. A test for a fallback has to check that real work succeeds afterwards.
- **The test ran in a different setup** than where it broke (another runtime, another
  library version, fakes instead of the real thing).
- **The failure needs an order of events** the tests never make (a second start, a restart
  after an update, two things at once).

Fix the test gap as well as the bug, and look for other tests with the same gap.

## 8. The report

Every fixed bug gets a short report: in the reply to the owner, and the key points in the
commit message. In plain language:

1. **What went wrong**: what the user saw, and the cause behind it.
2. **What could have prevented it**, and how the app could have kept working with a warning
   instead of an error.
3. **Why testing didn't catch it.**
4. **Other places with the same mistake**: what was searched, what was found, what was fixed
   or why it's safe.
5. **What changed so it can't come back**: the test, the design change, the check.
6. **What's not known or not verified**, said plainly.

Then add the case to *Lessons* below when it teaches something new.

## A prompt to start with

For an AI coding agent (or yourself), with the error or screenshot attached:

> Debug this following `docs/implementation/debugging.md`. Reproduce it first, ideally as a
> failing test, and find the cause before changing anything. After the fix, show that the
> test fails without it and passes with it. Then name the kind of mistake, search the whole
> codebase (and the libraries involved) for the same mistake, and prefer a change that makes
> it impossible over fixing instances one by one. End with the report from step 8.

## Lessons

What earlier bugs taught, so they aren't learned twice.

- **One retry, spent on the same mistake** (Dec 2026, 0.65.3). Songs stopped a third of the way
  in. YouTube cut the link off, the proxy asked for a fresh one, and the race gave it the same
  kind of link, cut off at the same byte: its one retry was gone, 5 s before the other player's
  link came. The phone's proxy had the same in two places.
  *Lessons:* a retry must be able to end up at something different; count it against the ways
  there are, not as "once". The test's fresh link always worked: also test one that fails again.

- **A flag the engine never takes back** (Dec 2026, 0.65.5). In the Linux app a song played
  about a second, fell silent for many seconds, and again, with the whole song on the computer.
  After a jump, the AppImage's WebKitGTK (2.50.4) says `waiting` and leaves `readyState` at 2
  ("no data") for good, while it plays on. The player told the room it had stalled
  (`PlayerStalled`); the room stopped and waited for data that was there all along (up to 30 s),
  started, and heard "stalled" again 0.6 s later. The player now also looks at what's loaded
  (`hasData`: `buffered`), wherever it asked `readyState`.
  *Lessons:* before stopping the music on what a browser says, check it against something else
  (what's loaded, whether time moves). The player test runs in Chromium only, and the check of
  the Linux app's engine only played a song from the start: jump, pause and go on there too.

- **A fallback that hid a broken first choice** (Dec 2026, 0.65.2). On Linux the desktop app
  skipped a song that was saved whole on the computer: *Couldn't play "…" here: skipped*.
  WebKitGTK can't play audio from the app's `ytmphost://` address (it hands audio to GStreamer,
  which doesn't know it), so the song cache never played a single song there. Nobody saw it,
  because the next way (YouTube's link) stepped in every time, until YouTube refused that one
  too. And that refusal was never told to the module: the player loads the link itself, so the
  module gave the same refused link again on every try (in 0 ms, the log said). Two earlier
  fixes the same day mended the YouTube ways and left the first one broken.
  *Lessons:* when the last way fails, ask why each way before it failed too, not only the last.
  A log where a saved song still asks YouTube is that sign. Whoever hits a refusal tells the one
  that keeps the link. Test audio in the engine that ships (the AppImage's WebKitGTK, muted, on
  `broadwayd`, with plain `http://` next to it as a check of the test itself): `fetch` working at
  an address says nothing about `<audio>`.

- **A reason lost on the way** (Dec 2026, 0.65). In the desktop app, YouTube's bot check (a
  2-minute pause) made the room skip three songs within a second and stop for good on the
  fourth: *Can't play "…" on this device*. Pausing on the song and trying again by itself was
  built and tested, but only for the host's lookups. Since players look songs up themselves,
  the refusal reached the player, which only told the room *failed*. And play did nothing: the
  player had given up on that song and never loaded it again.
  *Lessons:* when work moves to another part (a lookup from the host to the player), its error
  cases move too: check each special case the old place had. An error passed on keeps its
  reason and when to try again. A message that says "press play to try again" gets a test that
  presses play.

- **A library method that quietly stopped being called** (found Dec 2026). The phone's player
  was meant to stay in the foreground while paused, by overriding Media3's
  `onUpdateNotification(session, startInForegroundRequired)`. In Media3 1.11 that method only
  calls the deprecated one-argument version and the flag is read elsewhere, so the override
  compiled and never did anything. Lesson: when overriding a library hook to change a flag,
  read that version's source for where the flag is used, and check the effect (a log line), not
  only that it compiles.
- **Waiting for the error instead of the first sign** (Dec 2026). Songs went quiet about a
  minute in: YouTube refused the rest of a link after its first MB, but the player only failed
  once its buffer ran dry, and only then started the fallback (~10 s). The refusal itself came
  much earlier, in a load error. Lesson: start the fallback at the first sign, while what's
  buffered still plays.
- **A service alive only through the screen** (Dec 2026). A song tapped just before the screen
  went off waited until the app was opened again: the player's service had nothing loaded yet,
  so it had no notification and wasn't in the foreground, and it ended with the page. Lesson: a
  service that must outlive the screen comes to the foreground when the work is *asked for*, not
  when it starts producing.

- **A tap that showed, but was never sent** (Dec 2026, never released). Playing or adding a song
  from a page or search showed at once, but the room never got it. A speed-up had made the room
  keep a plain copy with `structuredClone`, which refuses Svelte's reactive objects, and the
  songs of a page are those. It threw after the change was shown and before it was sent. The
  tests passed because they used plain songs. Now a command is copied with `$state.snapshot`
  first. Lesson: test what a page really hands over (`$state`), and check what was *sent*, not
  only what shows: showing it early hides that nothing left.
- **A cache that two callers key differently** (Dec 2026). Song lookups on the phone went from
  ~3.5 s to ~8.5 s (picking a song waited that long). The log showed BotGuard running twice
  in every lookup although it said "for 714 min": once the TV player stood in for the usual
  one, it asked for PO tokens without an IP address (yt-dlp's built-in TV settings have none)
  and the mobile web player with one, so each took the other's minter for another network's
  and started over. The mobile web player also never gave a link there (SABR only) and cost
  another second. *Lessons:* a log line that says something is kept, followed by the same
  work again, is a cache miss worth chasing; check what a cache is keyed on for every caller,
  and whether some caller can't fill the key in. Timings per step (the `+ 1.2s` lines of a
  slow lookup) show where the time goes.

- **Reading a page by its words** (Dec 2026). Found by `tools/ytm-mess-hunt.py`, not by a
  user: on a server set to Japanese, Hindi or Portuguese, song search came back empty although
  YouTube sent 20 songs. ytmusicapi kept a search shelf only when its title had the English
  word in it ("song"), and the title is in the page's language (曲, गाने, Músicas). The module
  had the same mistake: the top result was recognized by its label "Top result". The same run
  found two more things nobody had reported: a playlist as the top result has only a
  `playlistId` (it was left out), and a YouTube channel opened as an artist has only Videos and
  Playlists, which the artist page didn't have (it showed a photo and nothing else).
  *Lessons:* read a page by its structure (where a shelf is, what kind of IDs it holds), never
  by words YouTube translates; where a library does, take care of it before the library reads
  the page. Tests that only feed English pages can't catch this: the saved pages in
  `tests/data` now include one in Hindi. Mess that users don't report (a section missing, a
  page that's just empty) is found by looking for it: run `ytm-mess-hunt.py` now and then.

- **A fresh page that speaks before it knows** (Dec 2026). On Android, music playing in the
  background stopped for a split second when the app was opened. The logs showed the page
  loading again (Android had stopped the screen in the background, or its page's process), and
  the new room page telling the phone's player "not playing here, no song" before it had even
  joined the room; the player stopped following the room and unloaded the song, and a moment
  later the page switched *Play here* on and the song loaded again. *Lessons:* a page that
  drives something already running (the app's player, a speaker) says nothing until it knows
  what it wants: the room page talks to the player only once the room has opened and *Play
  here* is decided.

- **A screen that comes back empty** (Dec 2026). Going back to the Android app sometimes showed
  a white screen until the app was closed for good. Reproduced on the emulator: leave the app
  while it is still starting, let Android stop it, open it from Recents; the WebView had saved
  no page, `restoreState` loaded nothing, and nothing else did either. Also, a crash of the
  page's process (shared by every WebView in the app, BotGuard's too) took the whole app down,
  music included, because `MainActivity` didn't handle `onRenderProcessGone`. *Lessons:* the
  app keeps the shown page's address itself and loads it (else home), never `restoreState`.
  Every WebView handles `onRenderProcessGone`; the main one gets a new WebView with the same page.

- **A setting that sets itself back** (Dec 2026). The dislike button set to Hidden kept coming
  back on the phone. Hidden is the default, and a setting back at its default is removed from
  your preferences, not saved. The change goes up to the account 600 ms later; when the app was
  closed (or offline) before that, nothing in this browser said it had changed, so the next start
  took the account's old "Dimmed" again. *Lessons:* what still has to go up is kept in storage
  too (`ytmp.preferencesPending`), and goes up at once when the app goes to the background. A
  removal needs a trace of its own: an absent key can't tell "never set" from "just cleared".
  The second, bigger cause was the same mistake on the account side: every device that opened
  the app put up each preference it had and the account didn't, taken as "set before logging
  in". A laptop or desktop app with the old "Dimmed" in its copy put it right back. Now only
  keys changed on that device go up.
- **A crash that asks for what made it crash** (Dec 2026, 0.61.x). Once the copy of the song graph
  arrived whole (the streaming fix below), it didn't fit in the desktop host's 256 MB: each link
  was a list of 11 `Long` objects. Out of memory the host exits, the app starts it again, and a
  start without a copy asks for one: every ~50 s the whole graph, until the server (no memory
  limit either) had filled its LXC in 6 minutes and stood still for 5 days. The log showed it at
  once: `GET /api/auth/graph` over and over, slower each time. Reproduced with 800,000 links in a
  JVM of 256 MB (`GraphCopyMemoryTest`, and `GraphCopyServerMemoryTest` for the server).
  *Lessons:* big data is kept as numbers (`GraphRows`), not objects, and tested at a real size in
  the memory it really has. Work done at every start that can stop the app counts its interrupted
  tries on disk (`GraphCopyStore.underWay`). Every service has a memory limit, so one can't take
  the others down. A fix that makes something arrive for the first time also runs what comes
  after it for the first time: test that too.

- **A retry that asks the same way gets the same answer** (Dec 2026, 0.61.x). From late
  November YouTube often refused the usual player's (`visionos`) links after their first MB
  (403 for any later range): songs stopped after ~64 s and loaded again and again. The host
  did ask for a fresh link on a 403, but the module resolved it the same way, so the fresh link
  was cut off at the same byte, every ~13 s, until the listener skipped. The log said so 9 times
  a song (*403 at byte 1048576, resolving again*), but nothing counted it as one failure.
  *Lessons:* a retry after a refusal changes what it asks (here: another YouTube player for an
  hour, `_CutOff` in `core.py`). When a log shows the same warning at the same spot over and
  over, look for the retry loop around it. Splicing a stream from two links needs both to be
  the same file (the proxies check the size).

- **Loading a Python library twice in one process** (Dec 2026, 0.60.2). The desktop app's
  yt-dlp updater fell back to the bundled yt-dlp by removing it from `sys.modules` and
  importing it again. yt-dlp wraps urllib3's `_PERCENT_RE` when it loads, so the second load
  wrapped the wrapper, and every request with a `%` in its address failed with
  *"'Urllib3PercentREOverride' object has no attribute 'sub'"*. The test for that fallback ran
  through exactly this path but only checked which version was picked.
  *Lessons:* don't reload libraries in a running process; try them in a process of their own.
  Patches that wrap what's there must keep the original, so running them twice is harmless
  (`core.py`'s ytmusicapi patch now does). Tests for fallbacks check that real work still
  succeeds afterwards.

- **A card drawn on its own misses what the shared card does** (Dec 2026). Search's top
  result is a big card of its own (`SearchResults.svelte`), not a `CardGrid` card; it took the
  card's look and *open* but handled holding and right-clicking only for songs, so holding an
  artist, album, playlist or podcast on top did nothing on a phone, while the same artist a
  little lower (a `CardGrid` card) opened its menu.
  *Lessons:* a component that draws an item its own way takes all of the item's actions from
  the shared code (`itemCard`'s `menu`), and its type requires them (`top()` must return a
  `menu` for every kind). For browser checks: desktop Chromium never sends `contextmenu` for an
  emulated long touch (CDP touch events, `synthesizeTapGesture`), which Android does; send
  `contextmenu` yourself after holding the touch ~500 ms, then cancel the touch (no click).

- **Giving up on something, but only in memory** (Dec 2026, 0.60.x). The song cache's
  background jobs fetched songs YouTube will never give (age-restricted, *Please sign in*,
  *Video unavailable*) again every round, for a week: `SongCache.fetch` only logged the failure,
  and the one place that remembered failures (`CachePrefill.unkeepable`) forgot at every app
  start, which on a phone is often. Its Takeout lookups of gone songs started over at each start
  the same way. Three such songs in a row in a kept playlist also ended its round as if there were
  no internet.
  *Lessons:* a failure that lasts (YouTube said so about the song) is remembered where the
  rest of the state is saved, with when and why, and given up on for a while, not forever.
  Tell lasting failures from passing ones (bot check, no internet) by what the source said, and
  keep "N failures in a row means we're offline" counters from counting the lasting kind.

- **A big answer sent in one piece** (Dec 2026, 0.60.2). The desktop host's copy of the song
  graph never arrived: the server built the ~60 MB of JSON as one string and wrote it at once,
  and Netty (the server's engine) closes a connection when one write isn't done in 10 s
  (`responseWriteTimeoutSeconds`). Any client slower than ~6 MB/s got part of it (*"Content-Length
  mismatch"*), every hour; a start asked three times at once besides. Reproduced on a real Netty
  with a slow reader (`StreamedJsonTest`). The history export had the same mistake. *Lessons:*
  answers that can be tens of MB are streamed (`respondJsonStream`, gzipped when asked) and read
  while they come (`decodeJsonStream`); a test with `testApplication` can't show this, only the
  real engine and a slow client. A refresh that several things can ask for runs once at a time.
  Then reading it as a stream hid the cut-off: Ktor's streamed body just ends where the
  connection did, so an older server's cut answer showed as a JSON error (*"Trailing comma
  before the end of JSON array"*). `decodeJsonStream` now counts what came against the
  Content-Length and says *"The answer was cut off: N of M bytes"*. A stream gives up the
  checks a whole read did: put them back where it's read.

- **A priority given by what a call is, not by who waits for it** (Dec 2026, 0.60.2). On the
  phone a stream lookup went before all other Python work, so a song that has to start
  isn't slowed down. The song cache's background fetches are stream lookups too, so while
  the cache filled, the like button, lyrics and Home waited up to 8 s each (35% of like
  lookups over 3 s in a week of logs). *Lessons:* decide priority by whether someone is
  waiting (`BackgroundWork` marks work nobody waits for), at the place the work starts.

- **Every player error read as "this source can't play"** (Dec 2026, 0.60.1). The Android
  app's player service was stopping (the phone had lost its network); `exo.release()` timed
  out, and Media3 reports that as a player error (`ERROR_CODE_TIMEOUT`, *"Player release
  timed out"*) to the listeners still attached. The listener moved every error to the next
  source, so the song left the song cache for direct, on a service that was already gone
  (loading again on a released player, telling the host its file failed). The fallback was
  tested nowhere, and its one rule ("an error means the source") was never written down.
  *Lessons:* an error handler first asks what the error is about (the source, the network,
  the player itself) before it acts; Media3's error codes say. Detach listeners before
  releasing what they listen to. Recovering "in place" has a limit, so a misread error still
  ends in the old fallback.

- **A ticked box for a speaker that didn't switch on** (Dec 2026). In *Play on*, a speaker
  or TV that couldn't be reached stayed ticked after the error. A native checkbox ticks itself
  when clicked, and Svelte only writes `checked={x}` when `x` changes: a failed switch leaves
  `x` as it was, so the box kept the click. The first fix reset each box after its switch
  (a symptom fix, at six places). *Lessons:* the cause is UI state the browser keeps apart
  from ours. Play on's boxes are now `SwitchBox`, which has none: it draws what is true, and
  the click only while the switch runs. (Blocking the click doesn't work: the browser undoes
  it after Svelte has written the new value.) Settings' `Switch` was already drawn like that.

- **Where the music plays, counted in four places** (Dec 2026). The full player's *Playing on*,
  the lit Play on icon and whether the room asks *"… for everyone?"* each counted the speakers
  and TVs themselves, and each forgot some: speakers near a phone or computer, TVs showing the
  party screen from one. So the player said *Not playing here. Tap to listen* while a speaker
  near the computer played, and pausing didn't ask while a party screen played for a room full
  of people. *Lessons:* one function says what plays the room (`frontend/src/lib/playingOn.ts`).

- **A cut-off note on songs without a cover** (Dec 2026). `Art`'s `size` meant two things: the
  picture size to ask for, and the placeholder note's size in pixels. In a box smaller than the
  picture (a small TV, the phone's player) the note overflowed. *Lessons:* draw sizes come from
  the box, not from a number that means something else.

- **Checked on a stand-in, not on what ships** (Dec 2026, after 0.60.2). The desktop app left
  Linux's media controls to WebKitGTK's own MPRIS, because a throwaway Tauri window on Arch's
  WebKitGTK showed them. The real app (the AppImage's WebKitGTK from Ubuntu 22.04, two web
  views, the page from a server) showed no song and its buttons did nothing; the docs even
  said the AppImage's WebKitGTK was "still to check". *Lessons:* a platform feature counts as
  working only once seen in the build users get; where the platform's own can't be relied on,
  the app does it itself, the same way on every system (now `media.rs` on Windows and Linux).

- **yt-dlp's challenges failed on every phone** (Dec 2026, found testing 0.61.0 in the
  emulator). yt-dlp 2026.12.06 (which phones update to by themselves) pins yt-dlp-ejs 0.9.0,
  whose solver calls `structuredClone`. yt-dlp adds a fallback, but as a function declared
  inside an `if`; the phone's engine (the WebView's JavaScript sandbox) runs the script as
  strict code, where that function exists only inside the block. Every lookup lost its
  challenges ("Signature solving failed", fewer formats), and V8's error message carried the
  70 KB minified line, logged three times per song: 4 MB of logs in 8 minutes, enough to push
  a week of logs out of the 20 MB. *Lessons:* scripts made for Deno/Node run in a bare engine
  get what they use put on `globalThis` (`jsc.py`); a test runs yt-dlp's real wrapper in bare
  strict V8 (Node's `vm`, `tests/test_jsc.py`); errors that end up in logs are cut to a line.

- **Stopping didn't stop a round** (Dec 2026, same test). Stopping *Keep offline* on a 20-song
  playlist after its first song: the round still fetched the other 19, because it went through
  the list it made at its start. The song cache's YouTube Music round did the same with
  settings turned down. *Lessons:* a long background job checks, before each step, that what it
  started for still holds.
- **Fetched once, missing forever** (Dec 2026). Some cached songs and music files showed an
  empty square in lists. A cached song's cover was fetched once, when the song was kept; when
  that failed (no internet, a copy from another device) nothing asked again, and the art
  route answered 404. Music files without a picture in them did the same, though most were
  matched to a YouTube Music song with a cover. Now the route fetches a missing cover again
  (now and then) and else sends YouTube's picture; a file falls back to its match's. *Lessons:* anything
  kept "for offline" needs a way to come in later.
- **A row that never showed** (Dec 2026). *Listen again* made from your YouTube Music history
  (when its Home leaves the row out) asked for songs played at least twice in 30 days, and never
  showed: that history lists a replayed song once (it moves to the top), so nothing counts
  twice. The tests' made-up history had repeats. Now the count comes from the YTMP history,
  which has every play; YouTube Music's gives the newest songs. *Lessons:* a fake of an outside
  service copies what it really sends, not what the code hopes for; check a rule against real
  data once before relying on it.
- **Search and lyrics waited for the next song** (Dec 2026). On the phone, every song's start
  held up search, lyrics, Home and likes for ~5 s: the room looks up the next song right away,
  and that lookup counted as a song someone waits for, so all other Python work waited for it
  (`PlaybackFirst`, up to 8 s). It got worse when the TV player (~5 s a lookup) stood in for
  the usual one. The server had the same kind of mistake the other way round: no order at
  all, so a cache fill could take one of the two JavaScript engines a tapped song needed.
  *Lessons:* one urgency scale for all work on a source ([architecture](architecture.md#urgency)),
  set where the work starts by who waits for it. A retry or pause length comes from comparing
  what each wrong guess costs per song (a refused try: one request; a pause: minutes without
  music), not from copying a backoff found elsewhere in the code.

- **Search missed the obvious song** (Dec 2026). "karmachameleon" showed covers but no Culture
  Club, which YouTube Music's own app put on top. YouTube answered "Did you mean: karma
  chameleon" with results for the misspelling, and ytmusicapi drops that suggestion, so the
  module never saw it. *Lessons:* when YTMP and YTM disagree, compare the raw page
  (`_send_request`), not what ytmusicapi made of it: it leaves out parts it doesn't read.

## Sources

- Trail of Bits, [variant analysis](https://new.trailofbits.com/skills/variant-analysis/):
  from the root cause, start with an exact search, widen step by step, search the whole
  codebase.
- Microsoft MSRC on [variant hunting](https://msrc-blog.microsoft.com/page/26/?m=20106) after
  root cause analysis: fix all variants at once.
- Google, [Safe Coding](https://research.google/pubs/safe-coding-rigorous-modular-reasoning-about-software-safety/)
  and Christoph Kern's [safe-by-design APIs](https://www.usenix.org/conference/usenixsecurity15/symposium-program/presentation/kern):
  remove whole kinds of bugs with APIs that can't be misused.
- Google SRE workbook, [postmortem culture](https://sre.google/workbook/postmortem-culture/),
  and [incident.io on postmortems](https://incident.io/blog/sre-incident-postmortem-best-practices):
  contributing factors over a single root cause, concrete follow-ups, no blame.
- Cursor, [finding and fixing bugs](https://cursor.com/learn/finding-fixing-bugs), and
  [reproduce first](https://www.producthunt.com/p/vibecoding/i-stopped-asking-an-ai-agent-to-fix-the-bug-and-started-asking-it-to-reproduce-it-first):
  with an AI agent, a reproduction or failing test first and the cause before the patch.
