# The UI bench

Measures the web app: how many steps common things take, how soon it answers, what's wrong on its
screens, and how many different sizes and colours it uses. It runs the real, built web app against
a made-up host: fixed music, a clock that stands still, covers it draws itself. The same app gives
the same pictures and the same numbers, apart from the times.

Nothing is played: the browser is headless and muted, and the page's audio is a stand-in that never
loads. Nothing is looked up on YouTube.

## Running it

It needs Chromium, Chrome or Edge, and `playwright-core` in a folder outside the project (it isn't a
dependency):

```sh
mkdir -p /tmp/pw && cd /tmp/pw && npm install playwright-core
cd frontend && pnpm build && cd ..
YTMP_PW=/tmp/pw node tools/ui-bench/run.mjs --out /tmp/new --base /tmp/old/result.json
```

It takes about a minute and a half. `--only tasks`, `--only screens` or `--only speed` is one part.
`--holdout` uses other screen sizes and three more tasks. `--build folder` measures another build.

## What it measures

- **Tasks** (`tasks.mjs`): 14 common things at 360×800, 412×915 and 1440×900. For each task it tries
  several ways and keeps the one with the fewest steps. A step is a tap, a swipe, a hold, a field
  typed in, or a scroll. `far`: taps in the top quarter of a phone. `hidden`: swipes and holds that
  nothing on the screen tells you about; `seen` is the fewest steps without those.
- **Screens** (`screens.mjs`, `checks.mjs`): a picture of 22 screens, and what's wrong on each:
  - `small`: less than 48×48 px to press on a touch screen
  - `contrast`: below 4.5:1, or 3:1 for large text and icons
  - `clipped`, `overlap`, `sideways`: text cut through, text over text, a page that scrolls sideways
  - `unnamed`, `focus`: a control without a name, or that doesn't show it has the focus
  - `motion`: something moves with reduced motion on
  - `console`, `broken`: errors, or a screen that can't be reached
- **Sameness**: how many different font sizes, spaces, corners, greys and transition times the
  screens use. Transitions made in JavaScript aren't counted.
- **Speed**: the tasks on a 412×915 phone, with the processor slowed four times. `first` is from
  letting go to the first change on the screen; `done` is until nothing changes any more. Also
  layout shift, and dropped frames while scrolling Home, opening the player and opening Up next.

`--base` lists what's newly wrong against an earlier run. The app before the redesign didn't pass
every check, so a change passes when no screen gets more problems of a kind than it had.

## Judges

The bench can't see whether something looks good. `judge.mjs` puts an old and a new picture next to
each other as A and B, in an order the judges don't know. `YTMP_CSS=file.css` puts a style sheet
over the app, to check that the judges see when something is deliberately broken.

Checked on 19 December 2026: the same pictures twice gave "no clear difference" three times out of
three, and five deliberately broken versions all lost (one judge each).

## Noise

Five runs of the unchanged app: steps, reach and problems were the same every time. First response
67-75 ms, slowest 231-320 ms, done 4535-4931 ms, dropped frames 12-20 (player) and 9-21 (Up next).
A difference inside those is no difference. Pictures differ by at most 60 pixels, at the edges of covers.

Known fault: with the queue beside Home, `moveSong` can take a row with the same name on Home for the
one in the queue, and `queue-edit` then fails though the app is fine.

## Changing it

Never change the bench in the same commit as the app: the numbers from before and after wouldn't
compare any more. Change it on its own, and measure again what you compare with.
