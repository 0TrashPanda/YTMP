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
