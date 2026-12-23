# YTMP

A shared music queue (like Spotify Jam) for YouTube Music: a Kotlin host core shared by a
Linux server and an Android app, one Svelte web app for both, and a Python module
(ytmusicapi + yt-dlp). The design is in `docs/` (start at `docs/README.md`); what's built and
what's planned is marked there.

## Layout

- `protocol/` message types (Kotlin is the source of truth) · `core/` rooms, queue, roles ·
  `host/` HTTP/WebSocket API, shared by server and phone · `cast/` Chromecast, DIAL and YouTube Lounge clients ·
  `server/` Linux server, accounts, room sync · `android/` the app (WebView, Media3, Chaquopy,
  its own host) · `desktop/` Windows/Linux app (Tauri; bundles the Python module and its own host, `desktop/host/`) ·
  `frontend/` Svelte 5 + Tailwind · `ytm-module/` Python · `deploy/` Docker
  Compose, Caddy, Proxmox guide · `tools/smoke-test.py`.

## Commands

- Tests: `./gradlew test`, `cd ytm-module && .venv/bin/python -m pytest -q` and `cd frontend && pnpm test`.
- Where a new feature goes: `docs/implementation/architecture.md#where-things-are-in-the-code`.
- Web app: `cd frontend && pnpm check && pnpm build` (the Android build bundles `frontend/build`).
- Chrome 90 (older Chromecasts showing the party screen): `pnpm build` checks the built-ins
  every time. Run `node tools/chrome90-test.mjs` (real Chromium 90, own server) only when a
  change touches what the Chromecast shows: the party/TV/cast screens, shared components,
  styles (`app.css`, Tailwind config), polyfills, or updated dependencies (Svelte, Vite,
  Tailwind); and once before a release. Skip it for screens the Chromecast never shows.
- The web player playing real audio (`frontend/src/lib/player.svelte.ts`, fake room, real
  Chromium/Chrome/Edge, headless and muted, ~1 min): `cd frontend && pnpm test:player`. Run it
  when a change touches the player (or `computer.svelte.ts`/`ownModule.svelte.ts`/`roomEvents.ts`
  where it loads songs) or what the room asks of players (PlayerReady/Ended/Stalled, lengths,
  `starting`, NowPlayingChanged); and once before a release.
- Android: `./gradlew :android:assembleDebug`; release lint: `./gradlew :android:lintRelease`.
- Desktop app: `python desktop/scripts/bundle_module.py` (the module and Deno, once) and
  `python desktop/scripts/bundle_host.py` (this computer's host and its Java runtime; needs a
  JDK 21, again after changing `host/` or `desktop/host/`), then
  `cd desktop && pnpm install && pnpm tauri dev`; an AppImage: `pnpm tauri build --bundles appimage`.
- After changing anything in `protocol/`: `./gradlew :protocol:generateTs` (new request types
  must also be added as roots in `protocol/.../tsgen/TsGenerator.kt`).
- The release build's time, measured on this PC before trying a change on GitHub: `tools/ci-bench/README.md`.
- Running the server locally needs Java 21 (`JAVA_HOME=/usr/lib/jvm/java-21-openjdk`):
  `./gradlew :server:installDist`, then `server/build/install/server/bin/server ytmp.toml`,
  with the module from `ytm-module/.venv/bin/ytmp-ytm` (`YTMP_MODULE_KEY`, `YTMP_YTM_PORT`,
  `YTMP_YTM_JS_RUNTIME=node`).
- Browser checks: `playwright-core` with the system `chromium`, from a scratch folder.

## Releasing

- A tag `vX.Y.Z` builds the signed APK (`.github/workflows/release.yml`) and the server
  images on ghcr.io (`docker.yml`). Servers update themselves nightly (Watchtower).
- The app's update dialog shows the release notes: replace GitHub's generated notes with short
  plain ones (`gh release edit --notes-file`), keeping an *Install* section at the end.
- Version numbers (0.x until the owner says 1.0): the size of the change doesn't count.
  - **Minor** (`0.61.0`): something new worth announcing, a feature people would want to hear
    about (genres in rooms, offline desktop rooms, Spotify import).
  - **Patch** (`0.61.1`): fixes, and small tweaks: a new setting, layout polish, a moved
    button, a small extra on an existing screen.
  - A release with both takes the higher one. A protocol change an older app can't follow
    bumps `PROTOCOL_VERSION` and says so in the notes; otherwise protocol changes stay additive
    (servers update nightly, phones later).
  - Notes in sections *New*, *Changed*, *Fixed* (leave out empty ones), then *Install*.
  - The Android version code is `major*1000000 + minor*1000 + patch`: minor and patch stay below 1000.
- Before picking the number, look at what's already out: other sessions release too.
  `git fetch --tags && gh release list --limit 3`, then count up from the newest, and write
  the notes from `git log <newest tag>..main` (only what that release didn't have).

## How the owner likes to work

- Always pull before starting work (`git pull`), so you build on the latest GitHub state.
- Commit locally freely. When the work is done and tested, push it to `main` without asking,
  unless it's high risk: protocol changes, storage changes (databases, saved files, migrations),
  the release workflow, or anything that could touch data on the owner's phone. Ask before
  those, and before releasing.
- Ask before any test that plays sound on the home speakers or TV (say which and how loud).
- The owner's own phone runs real release builds: never install a debug build over it (it
  would need an uninstall and lose its data). For tests on it, the owner builds a signed APK
  themselves (the key's password stays with them).
- Fixing a bug: follow `docs/implementation/debugging.md` (reproduce, cause, the same mistake
  elsewhere, the report), and add to its *Lessons* when a bug teaches something new.
- Asked to make something work in YTMP: build it, or say plainly that it isn't possible and
  why. No menus of workarounds unless asked.
- Make things feel like YouTube Music (mobile first); podcasts matter too.
- Speed people feel comes first. Don't trade seconds on every song for fewer YouTube requests
  unless a log shows the bot check. When choosing a pause, retry or fallback, compare what each
  wrong guess costs per song, and write that comparison next to the number.
- New YouTube work picks its level on the urgency scale (`docs/implementation/architecture.md#urgency`):
  a song someone waits for, what they're looking at, the next song, background.
- UI or layout changes: show the owner several versions first (mockups or screenshots) and
  let them pick.
- Replies: short and plain, little markdown.
- Docs are in English, features (what) separate from implementation (how); keep them in step
  with the code, and the README's *what works* / *what's next* too. Plain language in what
  users see.
- Reply in English, also when the owner writes in Dutch, unless asked to answer in Dutch.

## Gotchas

- Running the emulator next to Gradle overloads the PC: `./gradlew --stop` first, and start
  the emulator with `-memory 3072 -cores 4`.
- `pgrep -f`/`pkill -f` with a pattern that's also in the same shell command kills that shell.
  Use a pattern like `[j]ava .*server/build/install/server/lib` and run it on its own.
- Tests and debugging: many real YouTube lookups in a short time get the home network blocked
  for hours ("confirm you're not a bot"): keep real extraction tests sparing. This is about
  test runs, not a reason to make the app slower (the app's own pacing and pauses are in
  `docs/implementation/sources/ytm-module.md`).
- Kotlin: `/*` inside a KDoc comment starts a nested comment.
- The web app must keep working in Chrome 90: a newer built-in (like `structuredClone`) goes
  in `frontend/src/lib/polyfills.ts`, or the party screen on older Chromecasts breaks.
