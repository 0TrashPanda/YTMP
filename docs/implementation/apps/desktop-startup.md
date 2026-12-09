# Desktop app: how long the start takes

What happens between launching the desktop app and a window you can use, part by part, with
times; then what could make it faster and what each change would cost. Measured on the
owner's Windows PC (Windows 10, YTMP 0.60.2 installed) on 2026-12-08. **Measured** means timed
here; **estimated** means read from the code and general numbers, not timed. The tables below
describe the start as it was in 0.60.2; what has changed since is under *Done* at the end
(the owner chose A–E, E done during the update rather than shipped precompiled).

## The start, step by step

Two things run side by side from the first moment: the **window chain** (splash → update check
→ window → your server's page) and the **two programs** next to it (the YouTube Music module
and this computer's host). `main.rs` starts both programs before it opens the splash window.

| # | Step | Code | Time | In the way of the window? |
|---|---|---|---|---|
| 1 | `ytmp.exe` starts, Tauri, WebView2 starts, splash window | `main.rs`, `updates::open_splash` | ~0.3–0.8 s (estimated) | yes |
| 2 | Update check: GitHub's release list, then `latest.json` | `updates::install_at_start` | **0.9 s** (measured, cold: 0.5 s + 0.4 s); 6 s per request when the network hangs | **yes**, the window isn't made until it's done |
| 3 | Main window and its two web views (title bar, page) | `frame::open` | ~0.2–0.5 s (estimated; WebView2 is already up from the splash) | yes |
| 4 | The setup page loads, **the window shows it** ("Opening…") and the splash closes | `desktop/setup/index.html`, `frame::show` | ~0.1 s (estimated) | yes |
| 5 | Is your server there? One GET to it | `main.rs` `open_saved` → `reachable` | ~10–50 ms on the home network, ~0.2–0.5 s over the internet (estimated); **2 s** when it's off (measured: a refused connection takes 2 s on Windows), up to **8 s** when nothing answers | yes |
| 6 | Your server's web app loads (1.4 MB of JS, the biggest piece 316 KB) | the page | ~0.2–0.5 s at home, longer from far (estimated); WebView2 caches the `immutable` files | yes |
| 7 | The page fills in: sign-in and room from the server; Home, search and pages from the module first | `frontend/src/lib/ownModule.svelte.ts` | Home: ~1–2 s of YouTube (estimated) after the module is ready | the content, not the window |

The two programs, side by side with the steps above:

| Program | Time to answer (`/health`) | What the time goes to |
|---|---|---|
| YTM module (bundled Python 3.13) | **1.1 s** (measured, 3 runs, ±0.01) | Python itself 0.05 s; imports 0.81 s (fastapi 0.27, ytmusicapi+yt-dlp via `core` 0.31, httpx 0.12, uvicorn 0.07); the rest (making the YTMusic client, the app, the web server) 0.15 s |
| … the first start after an install or update | **3.35 s** (measured) | Python compiles every file to bytecode once (16 MB, into the app's cache folder: `PYTHONPYCACHEPREFIX`); later starts read it |
| This computer's host (bundled Java 21) | **1.15 s** (measured, 4 runs) | the JVM and Ktor; the song cache index and the music folders took a few ms (an empty cache, no music folders: a big music folder would add its scan) |

What the module doesn't do at the start, already: the yt-dlp update check waits 60 s
(`update.py`, `_FIRST_CHECK_AFTER_S`) and runs in a thread; Deno only starts for a song's
stream lookup; YouTube's visitor ID is fetched in the background (`warm_up`).

**When the app sees them ready.** The app asks each program's `/health` with a 2 s timeout and
waits 250 ms between tries (`module.rs`, `wait_ready`). On Windows a connection to a port
nobody listens on yet isn't refused at once: Windows retries for 2 s (measured). So a try
started before the program listens hangs and only succeeds at Windows' next retry: the app
counted the module ready at **1.55 s** for a module that answered at 1.1 s (measured with the
same kind of polling), about **0.45 s late**, and later still after a slow first start. Pages
that ask the module or the host wait for that (`Module::wait`). Linux refuses at once, so
there it's 250 ms at most.

**Adding it up** (a normal start, Windows, server at home): the window shows the setup page
after steps 1–4, about **1.5–2.5 s**, then your server's page after steps 5–6, about
**2–3 s**; Home's songs come about **1–2 s** later. The module and host (ready ~1.5 s) are
usually ready before the page asks, so on a normal start they aren't what you wait for. They
are on the first start after an update (the module takes 3.35 s) and on the offline page (it
waits for the host).

**When it's slow**, it's mostly one of these:

- **The network hangs** (not off: hanging, like a captive Wi-Fi or a VPN coming up): the update
  check waits 6 s for GitHub's list, then 6 s for the feed it falls back to, then 6 s for
  `latest.json`: up to ~18 s of splash before the window is even made.
- **Your server is off or unreachable**: 2 s (refused) to 8 s (no answer) before the app goes
  to the offline page, which then waits for the host.
- **The first start after an update**: the update itself, then the module's 3.35 s.

Seen in the owner's host log, not part of the start: about 30 s after it starts, the host
downloads the song graph (60 MB) from your server (`DesktopAccount`), and the log shows it
breaking off partway several times a day. It doesn't hold up the window, but it shares the
connection with the first songs. A separate thing to look at.

Not measured: the Tauri shell itself (this PC can't build it), WebView2's start, and Linux
(WebKitGTK, and the AppImage reading everything from its compressed image).

## Step timings in the logs

Since this change the app writes its start's steps, with seconds since it started, to its own
log next to the host's and module's (`app-<day>.log`, also in *Copy logs*):

```
----- 21:37:33 0.00 s: starting the module and the host -----
----- 21:37:33 0.41 s: splash window made -----
----- 21:37:34 1.32 s: update check done -----
----- 21:37:34 1.70 s: window made (hidden until its page loads) -----
----- 21:37:34 1.55 s: YTM module answers -----
----- 21:37:34 1.60 s: Host answers -----
----- 21:37:34 1.75 s: page loading: http://tauri.localhost -----
----- 21:37:34 1.81 s: page loaded: http://tauri.localhost -----
----- 21:37:34 1.81 s: window shown -----
----- 21:37:34 1.85 s: your server answers -----
----- 21:37:34 1.86 s: page loading: https://ytmp.example.com -----
----- 21:37:35 2.40 s: page loaded: https://ytmp.example.com -----
```

(The times above are made up to show the format.) The host's and module's logs also say
`answers after 1.12 s` at each start. The first release with this gives the real numbers for
steps 1, 3 and 6, which are only estimated here.

## What could make it faster

| | Change | Gain | Cost | Effort |
|---|---|---|---|---|
| A | **Update check next to the window, not before it.** Open the window at once; check meanwhile. An update found before the window shows installs as now; one found later is offered (*Restart now* / *Later*), like the check every few hours. | ~0.9 s every start (measured); up to ~18 s on a hanging network | An update found late doesn't install before you're in the room: it's offered instead, or installs at the next start. A little more state in `updates.rs`. | small |
| B | **Shorter waits when it can't reach things**: the start's update check 6 s → 2 s per request; your server's check 8 s → 3 s. | up to ~12 s (update check) and 5 s (server) when something hangs | A slow but working connection may count as offline for that start (it opens the offline page, or misses an update until the next check). | tiny |
| C | **See the programs ready sooner on Windows**: a short connect timeout (~100 ms) for the `/health` tries instead of 2 s. | ~0.45 s (measured) before a page's first module or host request goes through; more after a slow start; matters most offline and after an update | none | tiny |
| D | **Go to your server's page straight away**, without the setup page in between: open the saved server as the page's first address and check it while it loads; only when it fails to load go to the setup page or offline. Show the window when *that* page has loaded, not the setup page. | one page load and one round trip (~0.1–0.5 s, estimated); no setup page flashing by | The "can't reach your server" path moves to a failed page load, which WebView2 and WebKitGTK report differently; needs testing on both. | medium |
| E | **Precompiled Python in the bundle** (`compileall`, unchecked hashes, at bundle time). Done differently: compiled in the splash window on the first start of a version, see *Done*. | 3.35 → ~1.1 s for the module on the first start after each install or update (measured: a warm start is what precompiled gives) | ~16 MB more unpacked (less in the installer); `PYTHONPYCACHEPREFIX` changes. Only helps once per update, and the module is rarely what you wait for. | small |
| F | **AppCDS for the host**: a class archive of the host's own classes (Ktor, Kotlin, the host). | 1.15 → 0.83 s (measured, one archive made here) | ~22 MB more in the bundle, made in the release build on each system (it has to run the host once); or made on the computer at the first clean exit (no bundle cost, but the app kills the host now, so it needs a proper stop). Only the offline page waits for the host. | medium |
| G | **Lazy imports in the module** (yt-dlp only on the first stream lookup, …). | ~0.15–0.3 s of the module's 1.1 s (measured import times) | The first song pays it instead. The module isn't what the window waits for. | small |
| H | **A smaller JVM, or no JVM (GraalVM native image)** for the host. | maybe ~1 s of the host's start (estimated) | A much harder build (Ktor and the cast libraries' reflection), per system; the host's start isn't in the way of the window. | large |

Already fine, nothing to gain: the yt-dlp update check (after 60 s, in the background), Deno
(only for stream lookups), the visitor ID (in the background).

## Recommendation (2026-12-08, before the owner chose)

**A, B and C** first: together ~1–1.5 s off every start, and most of the very slow starts
(hanging network, server off) gone, for little code and almost nothing lost (an update found
late is offered instead of installed before the window). Then **D** if the setup page showing
for a moment bothers you. **E** is cheap but only helps once per update. Leave **F**, **G** and
**H**: the programs are already ready before the page needs them on a normal start.

## Done (2026-12-09)

- **A** ✅ The update check runs once the window is being made (`updates::check_at_start`). Found
  while the splash window still shows: the window is held (`frame::hold`), the page stops
  playing (`before_quit`), and it downloads and installs as before; found later: offered.
- **B** ✅ The start waits at most 3 s for your server (`START_CHECK`); *Connect* still 8 s.
  The update check's 6 s no longer holds up the window (A).
- **C** ✅ `/health` tries with a 150 ms connect timeout, every 100 ms.
- **D** ✅ (the safe half) Your server is asked as the app starts, next to everything else
  (`check_saved_server`); the setup page only uses the answer, and the window doesn't show the
  setup page unless it stays there. The setup page still loads first (a local file).
- **E** ✅ not shipped precompiled: on the first start of a version, the splash window says
  *Finishing the update…* (or *Getting YTMP ready…* after an install) with a progress bar while
  `compileall -j 0` compiles the bundled Python into the cache (2.6 s measured on all cores,
  8.8 s on one); a `compiled-<version>` file in the cache says it's done.

While a new version installs behind the splash window, nothing navigates the page (`frame::held`):
the setup page's `open_saved` may still be under way and would otherwise open your server's
page hidden, and it could start playing.

Checked: `cargo check --all-targets` and `cargo test` on Windows (with the MinGW toolchain that
comes with Vagrant: `PATH="/c/Program Files/Vagrant/embedded/mingw64/bin:$PATH"` and
`RUSTFLAGS="-C link-args=-Wl,--stack,16777216"`, else Tauri's build script overflows its
stack). Not yet run in the real app; the next release's `app-<day>.log` gives the new times.
