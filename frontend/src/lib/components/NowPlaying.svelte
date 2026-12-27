<script lang="ts">
	import { genrePageOf, loadYtmGenres } from '../ytmGenres.svelte';
	import { motionMs } from '../motion.svelte';
	import { playerPull, pullOpens } from '../playerPull';
	// The full player, like YTM's. Phones (and tablets): the whole screen, with the album art,
	// the song, the position, the controls and where it plays; "Up next" and "Related" slide up
	// over it. Swipe down (or the chevron, or Back) closes it. Desktop: above the player bar,
	// which keeps the controls and the song; the art on the left, Up next and Related on the right.
	import { hold } from '../hold';
	import NextPeek from './NextPeek.svelte';
	import { toggleDislike } from '../dislike';
	import LikeButton from './LikeButton.svelte';
	import { playOnLast } from '../playOn';
	import { playingOnText, speakersPlaying } from '../playingOn';
	import { holds } from '../songMenu.svelte';
	import { fly } from 'svelte/transition';
	import { cubicOut } from 'svelte/easing';
	import { MediaQuery } from 'svelte/reactivity';
	import { settings } from '../settings.svelte';
	import { skipBySwipe, SKIP_SWIPE_PX, startRadio } from '../songActions';
	import { getLyrics, prefetch } from '../api';
	import { images } from '../images.svelte';
	import { likes } from '../likes.svelte';
	import { isYoutubeSong } from '../ownModule.svelte';
	import { shows } from '../soloLook.svelte';
	import { youtube } from '../youtube.svelte';
	import type { PageHandlers } from '../cards';
	import { canPause, pause, play, type RoomPlayer } from '../player.svelte';
	import SourceBadge from './SourceBadge.svelte';
	import type { CommandUpdateSettings, GenreLink, Song } from '../protocol.gen';
	import type { RoomConnection } from '../room.svelte';
	import Art from './Art.svelte';
	import { sleepTimer } from '../sleepTimer.svelte';
	import Icon from './Icon.svelte';
	import Lyrics from './Lyrics.svelte';
	import Marquee from './Marquee.svelte';
	import NextButton from './NextButton.svelte';
	import RepeatButton from './RepeatButton.svelte';
	import ShuffleButton from './ShuffleButton.svelte';
	import OutputsSheet from './OutputsSheet.svelte';
	import PlayerVolume from './PlayerVolume.svelte';
	import Progress from './Progress.svelte';
	import QueuePanel from './QueuePanel.svelte';
	import SearchResults from './SearchResults.svelte';
	import SkipButtons from './SkipButtons.svelte';
	import SpeedButton from './SpeedButton.svelte';
	import type { MenuTarget } from './SongMenu.svelte';

	let {
		room,
		player,
		positionMs,
		onClose,
		onToast,
		onMenu,
		onSongMenu,
		onSave,
		onSleepTimer,
		startWithQueue = false,
		...open
	}: {
		room: RoomConnection;
		player: RoomPlayer;
		positionMs: number;
		onClose: () => void;
		onToast: (text: string) => void;
		onMenu: (target: MenuTarget) => void;
		/** Right-click or ⋮ on the current song. */
		onSongMenu: (event: MouseEvent) => void;
		/** Save to one of your YouTube Music playlists. */
		onSave: (song: Song) => void;
		/** The sleep timer's sheet (the chip that shows while it runs). */
		onSleepTimer: () => void;
		/** YouTube Music's page for the song's genre (the genre under the title). */
		onGenre?: (genre: GenreLink) => void;
		/** Opens with Up next showing (the bottom bar's Queue). */
		startWithQueue?: boolean;
	} & Omit<PageHandlers, 'onPlaylist'> = $props();
	loadYtmGenres();

	const current = $derived(room.state?.nowPlaying ?? null);
	// The lyrics, looked up while the player is open: the Lyrics tab then shows them right away.
	const lyricsSong = $derived(current?.item.song ?? null);
	$effect(() => {
		if (lyricsSong && !lyricsSong.podcast) getLyrics(lyricsSong).catch(() => {});
	});
	// Minutes left on the sleep timer: its own clock, only while it runs.
	let wallNow = $state(Date.now());
	$effect(() => {
		if (!sleepTimer.active) return;
		wallNow = Date.now();
		const clock = setInterval(() => (wallNow = Date.now()), 10_000);
		return () => clearInterval(clock);
	});
	const sleepMinutes = $derived(sleepTimer.minutesLeft(wallNow));
	const song = $derived(current?.item.song ?? null);
	const playback = $derived(room.state?.playback);
	// A new song whose stream is being looked up, or that waits for everyone's players to load it, counts as playing (and loading).
	const playing = $derived(!!playback?.playing || !!playback?.starting || !!playback?.loading);
	// A paused room may not have the stream yet (a restored room gets it on play): only loading while playing.
	const loading = $derived(current !== null && (current.streamUrl === null || !!playback?.starting) && playing);
	/** Under the artist: who added it (alone in a solo room it's always you), and that it's loading. */
	const status = $derived(
		[
			!current || (room.state?.room.visibility === 'private' && current.item.addedBy === room.participantId) ? '' : `Added by ${current.item.addedByName}`,
			loading ? 'loading…' : player.buffering && playing ? 'buffering…' : ''
		]
			.filter(Boolean)
			.join(' • ')
	);

	/** Desktop shows the tabs next to the art, always open. */
	const wide = new MediaQuery('min-width: 1024px');
	// A big screen taller than wide (a monitor turned upright): the art above Up next (Settings → Look).
	const upright = new MediaQuery('orientation: portrait');
	const stacked = $derived(wide.current && upright.current && settings.tallPlayer.value === 'stacked');
	type Tab = 'queue' | 'lyrics' | 'related';
	let tab = $state<Tab>('queue');
	// Up next first like YTM, or swapped with Related (a setting).
	const TABS = $derived<[Tab, string][]>(
		images.tabOrder === 'related'
			? [
					['related', 'Related'],
					['lyrics', 'Lyrics'],
					['queue', 'Up next']
				]
			: [
					['queue', 'Up next'],
					['lyrics', 'Lyrics'],
					['related', 'Related']
				]
	);

	// Karaoke mode (a room setting): the lyrics take the album art's place, large.
	const karaoke = $derived(!!room.state?.settings.karaoke);
	function setKaraoke(on: boolean) {
		const unchanged: Omit<CommandUpdateSettings, 'karaoke'> = {
			kind: 'UpdateSettings',
			name: null,
			defaultGuestRole: null,
			defaultAccountRole: null,
			autoplay: null,
			alwaysOn: null,
			fairOrder: null,
			voteSkip: null,
			voteSkipPercent: null,
			maxSongsPerPerson: null,
			maxSongMinutes: null,
			noRepeatMinutes: null,
			noDuplicates: null,
			startWaitSeconds: null
		};
		room.run({ ...unchanged, karaoke: on });
	}

	// Desktop: clicking the art plays or pauses, and shows which for a moment ([flash], a new object per click).
	let flash = $state<{ icon: 'play' | 'pause' } | null>(null);
	function artClick() {
		const pausing = playing;
		flash = { icon: pausing ? 'pause' : 'play' };
		(pausing ? pause(room, player) : play(room, player));
	}

	// Thumbs up, with your YouTube Music sign-in.
	// The next song's too, so its button is right as soon as it starts.
	const nextId = $derived(room.state?.queue[0]?.song.id);
	$effect(() => {
		if (song?.id) likes.load(song.id);
		if (nextId) likes.load(nextId);
	});

	const rating = $derived(likes.rating(song?.id));
	/** Phones: Up next / Related slid up over the player. */
	let sheet = $state(false);
	/** What's in it comes after the sheet itself is on the screen: a press shouldn't wait for a whole list of songs. */
	let filled = $state(false);
	$effect(() => {
		if (!sheet) return;
		let frame = requestAnimationFrame(() => (frame = requestAnimationFrame(() => (filled = true))));
		return () => (cancelAnimationFrame(frame), (filled = false));
	});
	/** Swiping the tabs up: the sheet comes along with the finger from where the tabs are (`from`, once it moves). */
	let tabsSwipe: { x: number; y: number; from: number | null; t: number; v: number } | null = null;
	let tabsBox = $state<HTMLElement>();
	/** The sheet is being pulled up: no slide in of its own. */
	let sheetPulled = $state(false);
	let showOutputs = $state(false);

	/** The room's speakers and TVs that are on, and those this device plays the room on itself (Near this phone / computer). */
	const activeOutputs = $derived(speakersPlaying(room.state));
	const playingOn = $derived(playingOnText(activeOutputs, player.enabled));

	// Swipe down to close (phones): the player follows the finger, springs back when let go
	// early, and slides on down from where it is when far enough or flicked. Sideways (the
	// seek bar, the art) doesn't move it.
	let swipe: { x: number; y: number; t: number; start: number; down: boolean | null; art: boolean; onArt: boolean } | null = null;
	// Opened by swiping the mini player up: it starts where the bar is and follows the finger (the bar tells it).
	let dragY = $state(playerPull.from === null ? 0 : playerPull.y);
	// Sideways on the art: next (left) or back (right), like YTM (Settings → Taps and swipes → Swipe to skip).
	let artX = $state(0);
	const artSkips = $derived(['both', 'art'].includes(settings.swipeSkips.value));
	let dragging = $state(playerPull.from !== null);
	let closing = false;
	$effect(() => {
		playerPull.move = (y) => {
			dragging = true;
			dragY = y;
		};
		playerPull.end = (open) => {
			dragging = false;
			if (open) dragY = 0;
			else {
				// Slides back down from where the finger left it.
				closing = true;
				onClose();
			}
		};
		return () => {
			playerPull.move = null;
			playerPull.end = null;
		};
	});

	function onTouchStart(e: TouchEvent) {
		if (closing) return;
		const onArt = !!current && !(karaoke && song && !song.podcast) && !!(e.target as Element).closest('[data-art]');
		const art = artSkips && onArt;
		swipe = { x: e.touches[0].clientX, y: e.touches[0].clientY, t: e.timeStamp, start: e.timeStamp, down: null, art, onArt };
	}

	function onTouchMove(e: TouchEvent) {
		if (!swipe) return;
		const dy = e.touches[0].clientY - swipe.y;
		const dx = e.touches[0].clientX - swipe.x;
		if (swipe.down === null) {
			if (Math.abs(dx) < 8 && Math.abs(dy) < 8) return;
			swipe.down = dy > 0 && dy > Math.abs(dx);
			if (!swipe.down) return;
			// Start from here, so it doesn't jump the first few pixels.
			swipe.y = e.touches[0].clientY;
			swipe.t = e.timeStamp;
		}
		if (!swipe.down) {
			if (swipe.art) artX = dx;
			return;
		}
		dragging = true;
		dragY = Math.max(0, e.touches[0].clientY - swipe.y);
	}

	function onTouchEnd(e: TouchEvent) {
		const flick = swipe && dragY > 40 && dragY / Math.max(1, e.timeStamp - swipe.t) > 0.6;
		// A short tap on the art that didn't move: a double tap seeks.
		if (swipe?.onArt && swipe.down === null && !artX && e.timeStamp - swipe.start < 300) artTap(swipe.x, e.timeStamp);
		else if (swipe) lastTap = null;
		swipe = null;
		dragging = false;
		if (artX) {
			const skips = Math.abs(artX) >= SKIP_SWIPE_PX;
			const forward = artX < 0;
			artX = 0;
			if (skips) skipBySwipe(room, forward);
			return;
		}
		if (dragY > 120 || flick) {
			// Keep dragY: the slide out starts from where the finger left it.
			closing = true;
			onClose();
		} else dragY = 0;
	}

	// Phones, like YouTube: double-tap the left half of the art to go back 10 s, the right half
	// to go ahead 10 s. More taps right after add 10 s each ([seekTaps] shows the total).
	const SEEK_TAP_MS = 10_000;
	let artBox = $state<HTMLElement>();
	let lastTap: { t: number; forward: boolean } | null = null;
	/** The seek in progress: from where, how far, and a new object per tap (restarts the indicator). */
	let seekTaps = $state<{ forward: boolean; from: number; deltaMs: number } | null>(null);
	let seekTapsEnd: ReturnType<typeof setTimeout> | undefined;

	function artTap(x: number, t: number) {
		if (wide.current || !artBox || !song) return;
		const box = artBox.getBoundingClientRect();
		if (x < box.left || x > box.right) return;
		const forward = x > box.left + box.width / 2;
		const again = lastTap && lastTap.forward === forward && t - lastTap.t < 400;
		// Still tapping on the same side: one more 10 s on the same seek.
		const going = seekTaps && seekTaps.forward === forward ? seekTaps : null;
		lastTap = { t, forward };
		if (!again && !going) return;
		if (!room.can('seek')) return;
		const from = going?.from ?? positionMs;
		const deltaMs = (going?.deltaMs ?? 0) + (forward ? SEEK_TAP_MS : -SEEK_TAP_MS);
		const end = song.durationMs > 0 ? song.durationMs - 1000 : Infinity;
		room.run({ kind: 'Seek', positionMs: Math.round(Math.max(0, Math.min(end, from + deltaMs))) });
		seekTaps = { forward, from, deltaMs };
		clearTimeout(seekTapsEnd);
		seekTapsEnd = setTimeout(() => (seekTaps = null), 700);
	}

	/** Slides in from below the screen, and out from where it was dragged to. */
	function slideUp(_node: HTMLElement) {
		// Pulled up by the finger: it is already where it should be.
		if (playerPull.from !== null) return { duration: 0 };
		const from = dragY;
		const to = window.innerHeight;
		return { duration: motionMs(250), easing: cubicOut, css: (t: number) => `transform: translateY(${from + (1 - t) * (to - from)}px)` };
	}

	// Swipe Up next / Related down to close it: from the handle and tabs, or from the list
	// while it is scrolled to the top (like YTM). Not while dragging a song in the queue.
	let sheetSwipe: { x: number; y: number; ok: boolean } | null = null;
	let sheetY = $state(0);

	function tabsMove(e: TouchEvent) {
		if (!tabsSwipe) return;
		const up = tabsSwipe.y - e.touches[0].clientY;
		if (tabsSwipe.from === null) {
			const sideways = Math.abs(e.touches[0].clientX - tabsSwipe.x);
			if (Math.hypot(up, sideways) < 10) return;
			if (up <= sideways) {
				tabsSwipe = null;
				return;
			}
			// The tab under the finger.
			const label = (document.elementFromPoint(tabsSwipe.x, tabsSwipe.y) as HTMLElement | null)?.closest('[role=tab]');
			// Or always Up next (a setting).
			tab = images.swipeOpens === 'upnext' ? 'queue' : (TABS.find(([, name]) => name.toLowerCase() === label?.textContent?.trim().toLowerCase())?.[0] ?? 'queue');
			// The sheet's top (under the player's header) at the top of the tabs.
			const sheetTop = (tabsBox?.offsetParent?.getBoundingClientRect().top ?? 0) + 3.5 * parseFloat(getComputedStyle(document.documentElement).fontSize);
			tabsSwipe.from = Math.max(0, (tabsBox?.getBoundingClientRect().top ?? sheetTop) - sheetTop);
			sheetPulled = true;
			sheet = true;
		}
		const y = Math.min(tabsSwipe.from, Math.max(0, tabsSwipe.from - up));
		tabsSwipe.v = (y - sheetY) / Math.max(1, e.timeStamp - tabsSwipe.t);
		tabsSwipe.t = e.timeStamp;
		sheetY = y;
	}

	function tabsEnd() {
		const pulled = tabsSwipe?.from != null ? tabsSwipe : null;
		tabsSwipe = null;
		if (!pulled) return;
		sheetPulled = false;
		if (pullOpens(sheetY, pulled.from!, pulled.v)) sheetY = 0;
		else sheet = false;
	}

	function sheetTouchStart(e: TouchEvent) {
		const target = e.target as HTMLElement;
		let scrolled = false;
		for (let el: HTMLElement | null = target; el && el !== e.currentTarget; el = el.parentElement) {
			if (el.scrollTop > 0) scrolled = true;
		}
		sheetSwipe = { x: e.touches[0].clientX, y: e.touches[0].clientY, ok: !scrolled && !target.closest('.touch-none') };
	}

	function sheetTouchMove(e: TouchEvent) {
		if (!sheetSwipe?.ok) return;
		const dy = e.touches[0].clientY - sheetSwipe.y;
		const dx = e.touches[0].clientX - sheetSwipe.x;
		// Scrolling the list up first, or swiping a song away: not closing.
		if (sheetY === 0 && (dy < 0 || Math.abs(dx) > Math.abs(dy))) sheetSwipe.ok = false;
		else sheetY = Math.max(0, dy);
	}

	function sheetTouchEnd() {
		if (sheetY > 100) sheet = false;
		sheetY = 0;
		sheetSwipe = null;
	}

	function pickTab(next: Tab) {
		if (sheet && tab === next) sheet = false;
		else {
			tab = next;
			if (!sheet) sheetY = 0;
			sheet = true;
		}
	}
	// svelte-ignore state_referenced_locally
	if (startWithQueue) pickTab('queue');

	function moreButton(e: MouseEvent) {
		const r = (e.currentTarget as HTMLElement).getBoundingClientRect();
		onSongMenu(new MouseEvent('contextmenu', { clientX: r.right - 256, clientY: r.bottom }));
	}
</script>

<!-- [bottom]: the phone's tabs under the player, with more room to tap. -->
{#snippet tabs(bottom = false)}
	<div class="flex shrink-0 {bottom ? 'pb-2' : 'border-b border-white/10'}" role="tablist">
		{#each TABS as [value, label] (value)}
			<button
				class="flex flex-1 items-center justify-center gap-2 {bottom ? 'py-2' : 'py-4'} text-sm font-bold {tab === value && (sheet || wide.current) ? 'border-b-2 border-white text-white' : bottom ? 'text-white/90' : 'text-muted'}"
				role="tab"
				aria-selected={tab === value}
				onclick={() => pickTab(value)}
			>
				<!-- Phones: an icon each, so they read as buttons that open a sheet (the design, 2026-12-24). -->
				{#if bottom}<Icon name={value === 'queue' ? 'queue' : value === 'lyrics' ? 'note' : 'similar'} size={20} class="shrink-0" />{/if}
				{label}
			</button>
		{/each}
	</div>
{/snippet}

{#snippet tabContent()}
	{#if tab === 'queue'}
		<QueuePanel {room} {onMenu} title={false} />
	{:else if tab === 'lyrics' && song}
		<div class="flex h-full flex-col">
			{#if room.can('change_settings') && shows(room, 'karaoke')}
				<div class="flex shrink-0 justify-end px-3 pt-3">
					<button
						class="hit flex items-center gap-1.5 rounded-full px-3 py-1.5 text-sm font-medium {karaoke ? 'bg-white text-black' : 'bg-white/10 hover:bg-white/20'}"
						aria-pressed={karaoke}
						title="Karaoke mode: the lyrics large on the party screen and in everyone's player"
						onclick={() => setKaraoke(!karaoke)}
					>
						<Icon name="mic" size={18} /> Karaoke
					</button>
				</div>
			{/if}
			<div class="min-h-0 flex-1">
				<Lyrics {room} {song} {positionMs} />
			</div>
		</div>
	{:else if song}
		<div class="h-full overflow-y-auto p-2">
			<SearchResults {room} query="" similarTo={song} plain={settings.relatedFrom.value === 'plain'} {onToast} {onMenu} />
		</div>
	{/if}
{/snippet}

<div
	class="fixed inset-0 z-50 isolate flex flex-col overflow-hidden bg-bg pt-[env(safe-area-inset-top)] pb-[env(safe-area-inset-bottom)] lg:absolute lg:top-14 lg:z-30 {dragging ? '' : 'transition-transform duration-200 ease-out'}"
	style:transform={dragY ? `translateY(${dragY}px)` : undefined}
	transition:slideUp
	role="dialog"
	aria-label="Now playing"
>
	<!-- The album art, blurred, as the background (YTM uses its colours). -->
	{#if song}
		<div class="pointer-events-none absolute inset-0 -z-10 overflow-hidden opacity-40">
			<Art {song} size={96} class="h-full w-full scale-125 blur-3xl" />
		</div>
		<div class="pointer-events-none absolute inset-0 -z-10 bg-gradient-to-b from-transparent to-bg"></div>
	{/if}

	<div
		class="flex h-14 shrink-0 touch-none items-center gap-2 px-2"
		role="presentation"
		ontouchstart={onTouchStart}
		ontouchmove={onTouchMove}
		ontouchend={onTouchEnd}
		ontouchcancel={onTouchEnd}
	>
		<button class="tap rounded-full p-2 hover:bg-white/10" aria-label="Close the player" onclick={onClose}>
			<Icon name="collapse" size={28} />
		</button>
		<div class="min-w-0 flex-1 truncate text-center text-sm text-white lg:hidden">{shows(room, 'roomName') ? room.state?.room.name : ''}</div>
		{#if sleepTimer.active}
			<!-- While the sleep timer runs: how long is left (it opens the timer). -->
			<button class="flex shrink-0 items-center gap-1 rounded-full bg-white/10 px-3 py-1 text-sm hover:bg-white/20 lg:ml-auto" aria-label="Sleep timer" onclick={onSleepTimer}>
				<Icon name="sleep" size={16} />
				{sleepMinutes === null ? 'End of song' : `${sleepMinutes} min`}
			</button>
		{/if}
		<div class="ml-auto flex items-center lg:hidden">
			{#if shows(room, 'cast') && !shows(room, 'playingOn')}
				<!-- "Playing on" under the controls does the same, closer to the thumb. -->
				<button
					class="tap rounded-full p-2 hover:bg-white/10 {activeOutputs.length ? 'text-accent' : ''}"
					aria-label="Play on"
					onclick={() => (showOutputs = true)}
					use:hold={holds('playOn') ? () => void playOnLast(room, onToast).then((done) => done || (showOutputs = true)) : null}
				>
					<Icon name="cast" />
				</button>
			{/if}
			{#if current}
				<button class="tap rounded-full p-2 hover:bg-white/10" aria-label="More for {current.item.song.title}" onclick={moreButton}>
					<Icon name="more" />
				</button>
			{/if}
		</div>
	</div>

	<div
		class="flex min-h-0 flex-1 lg:grid lg:gap-8 lg:px-8 lg:pb-6 {stacked
			? 'lg:grid-cols-1 lg:grid-rows-[minmax(0,2fr)_minmax(0,3fr)] lg:gap-6'
			: 'lg:grid-cols-[minmax(0,1fr)_minmax(360px,32rem)]'}"
	>
		<!-- The song: everything on phones, only the art on desktop (the player bar has the rest, like YTM). -->
		<div
			class="flex min-h-0 min-w-0 flex-1 touch-pan-x flex-col items-center justify-center pb-3 lg:pb-2 gap-5 px-4"
			role="presentation"
			ontouchstart={onTouchStart}
			ontouchmove={onTouchMove}
			ontouchend={onTouchEnd}
			ontouchcancel={onTouchEnd}
		>
			<!-- Always square: as big as both the width and the height allow (desktop: no other limit, the song is in the player bar). -->
			<div
				class="flex min-h-0 w-full flex-1 items-center justify-center [container-type:size] {artX ? '' : 'transition-[translate,opacity]'}"
				style:translate={artX ? `${artX}px 0` : undefined}
				style:opacity={artX ? Math.max(0.4, 1 - Math.abs(artX) / 300) : undefined}
				data-art
				role="presentation"
				oncontextmenu={onSongMenu}
			>
				{#if karaoke && song && !song.podcast}
					<Lyrics {room} {song} {positionMs} large />
				{:else if wide.current}
					<!-- Desktop, like YTM: click the art to play or pause. -->
					<button
						class="relative size-[min(100cqw,100cqh)] rounded-lg disabled:cursor-default"
						disabled={(playing ? !canPause(room, player) : !room.can('play_pause')) || !song}
						aria-label={playing ? 'Pause' : 'Play'}
						onclick={artClick}
					>
						<Art {song} size={1200} class="h-full w-full rounded-lg shadow-2xl" />
						<!-- What the click did, for a moment. -->
						{#key flash}
							{#if flash}
								<span class="art-flash pointer-events-none absolute inset-0 m-auto grid size-24 place-items-center rounded-full bg-black/60">
									<Icon name={flash.icon} size={56} />
								</span>
							{/if}
						{/key}
					</button>
				{:else}
					<div bind:this={artBox} class="relative overflow-hidden size-[min(100cqw,100cqh,36rem)] rounded-lg shadow-2xl">
						<Art {song} size={1200} class="h-full w-full rounded-lg" />
						<!-- Double tap: how far it went, on the side tapped (like YouTube). -->
						{#key seekTaps}
							{#if seekTaps}
								<span
									class="seek-tap pointer-events-none absolute inset-y-0 flex w-1/2 flex-col items-center justify-center gap-1 bg-black/40 text-sm font-semibold {seekTaps.forward
										? 'right-0 rounded-l-[50%]'
										: 'left-0 rounded-r-[50%]'}"
								>
									<Icon name="replay" size={32} class={seekTaps.forward ? '-scale-x-100' : ''} />
									{Math.abs(seekTaps.deltaMs) / 1000} seconds
								</span>
							{/if}
						{/key}
					</div>
				{/if}
			</div>

			{#if song && current}
				<div class="flex w-full max-w-[36rem] min-w-0 shrink-0 flex-col lg:hidden" role="presentation" oncontextmenu={onSongMenu}>
					<h1 class="text-2xl font-bold"><Marquee text={song.title} /></h1>
					<!-- The title gets the whole width; like, dislike and save sit next to the artist and "Added by". -->
					<div class="flex min-w-0 items-center gap-1">
						<div class="min-w-0 flex-1">
							<!-- The album shortens ("…"), the names stay whole (unless one is longer than the line). Not one truncated line: a too-long button in it vanishes whole. -->
							<!-- The space around the line is theirs to press too (more above it: the genre is close below). -->
							<p class="-mt-3 -mb-1 flex min-w-0 overflow-hidden whitespace-pre text-muted [&>button]:pt-3 [&>button]:pb-1 [&>span]:pt-3">
								{#if song.podcast}
									{@const podcast = song.podcast}
									<button class="max-w-full shrink-0 truncate hover:text-white hover:underline" onclick={() => open.onPodcast(podcast)} onpointerenter={() => prefetch('podcast', podcast.id)}>{podcast.name}</button>
								{/if}
								{#each song.artists as artist, i (i)}
									{#if i > 0}<span class="shrink-0">{', '}</span>{/if}<button class="max-w-full shrink-0 truncate hover:text-white hover:underline" onclick={() => open.onArtist(artist)} onpointerenter={() => artist.id && prefetch('artist', artist.id)}>{artist.name}</button>
								{/each}
								{#if song.album}
									{@const album = song.album}
									<span class="shrink-0">{' • '}</span><button class="min-w-0 truncate hover:text-white hover:underline" onclick={() => open.onAlbum(album)} onpointerenter={() => album.id && prefetch('album', album.id)}>{album.name}</button>
								{/if}
							</p>
							<p class="mt-0.5 flex min-h-5 min-w-0 items-center gap-1.5 text-xs text-muted">
								{#if song.genre && !song.podcast && song.genre !== 'Podcast'}
									<!-- The song's genre: YouTube Music's page for it, when it has one. -->
									{@const genrePage = open.onGenre ? genrePageOf(song) : null}
									{#if genrePage}
										<button class="shrink-0 rounded-full bg-white/10 px-2 py-0.5 text-white/80 hover:bg-white/20" onclick={() => open.onGenre?.(genrePage)}>{song.genre}</button>
									{:else}
										<span class="shrink-0 rounded-full bg-white/10 px-2 py-0.5 text-white/80">{song.genre}</span>
									{/if}
								{/if}
								{#if status}<span class="truncate">{status}</span>{/if}
								<SourceBadge source={player.audioSource} />
							</p>
							{#if player.error}
								<p class="mt-0.5 text-xs text-accent">{player.error}</p>
							{/if}
						</div>
						{#if youtube.account && isYoutubeSong(song.id)}
							{@const shown = song}
							<!-- Held: Dislike (and leave it out of radios). -->
							<LikeButton {room} song={shown} {onToast} size={26} class="shrink-0 rounded-full p-[11px] hover:bg-white/10 disabled:opacity-40" />
							<!-- Settings → Player: dimmed, or hidden (the default: hold thumbs up). -->
							{#if images.dislikeButton !== 'hidden'}
								<button
									class="shrink-0 rounded-full p-2.5 hover:bg-white/10 disabled:opacity-40 {images.dislikeButton === 'dim' ? 'opacity-35 hover:opacity-100' : ''}"
									disabled={rating === null}
									aria-label={rating === 'dislike' ? 'Remove dislike' : 'Dislike'}
									aria-pressed={rating === 'dislike'}
									onclick={() => toggleDislike(room, shown, true, onToast)}
								>
									<Icon name={rating === 'dislike' ? 'disliked' : 'dislike'} size={26} />
								</button>
							{/if}
							<button class="shrink-0 rounded-full p-[11px] hover:bg-white/10" aria-label="Save to playlist" onclick={() => onSave(shown)}>
								<Icon name="save" size={26} />
							</button>
						{/if}
					</div>
				</div>

				<!-- Phones: the controls (desktop has them in the player bar). -->
				<div class="flex w-full max-w-[36rem] shrink-0 flex-col gap-3 lg:hidden">
					<Progress {room} {positionMs} times />
					<div class="flex items-center justify-between">
						{#if !song.podcast}
							<!-- Like YTM: shuffle and repeat on either side of the controls. -->
							<ShuffleButton {room} {onToast} size={26} class="p-[11px]" />
						{:else}
							<!-- Episodes: the speed instead. -->
							<SpeedButton {room} {onToast} up />
						{/if}
						<button class="rounded-full p-2 disabled:opacity-40" aria-label="Previous" disabled={!room.canPrevious} onclick={() => room.run({ kind: 'Previous' })}>
							<Icon name="previous" size={36} />
						</button>
						{#snippet playPause()}
							<button
								class="mx-2 grid size-[72px] shrink-0 place-items-center rounded-full bg-white max-[360px]:mx-0 max-[360px]:size-[60px] text-black disabled:opacity-40"
								disabled={playing ? !canPause(room, player) : !room.can('play_pause')}
								aria-label={playing ? 'Pause' : 'Play'}
								onclick={() => (playing ? pause(room, player) : play(room, player))}
							>
								<Icon name={playing ? 'pause' : 'play'} size={40} />
							</button>
						{/snippet}
						{#if song.podcast}
							<SkipButtons {room} {positionMs} size={32}>{@render playPause()}</SkipButtons>
						{:else}
							{@render playPause()}
						{/if}
						<NextButton {room} size={36} class="p-2" />
						{#if !song.podcast}
							<RepeatButton {room} size={26} class="p-[11px]" />
						{/if}
					</div>
					{#if settings.playerVolume.value}
						<PlayerVolume {room} {player} />
					{/if}
					<div class="flex items-center justify-center gap-2">
						{#if shows(room, 'playingOn')}
							<button
								class="flex h-12 min-w-0 items-center justify-center gap-2 rounded-full px-4 text-sm text-white"
								onclick={() => (showOutputs = true)}
								use:hold={holds('playOn') ? () => void playOnLast(room, onToast).then((done) => done || (showOutputs = true)) : null}
							>
								<Icon name={player.enabled ? 'headphones' : 'cast'} size={18} class="shrink-0" />
								<span class="truncate">{playingOn ? `Playing on ${playingOn}` : 'Not playing here. Tap to listen'}</span>
							</button>
						{/if}
						{#if !song.podcast && room.can('start_radio')}
							<button class="flex h-10 shrink-0 items-center justify-center gap-2 rounded-full border border-white/30 px-4 text-sm font-medium text-white hover:bg-white/10" title="Start radio: songs like this one" onclick={() => void startRadio(room, song, onToast)}>
								<Icon name="radio" size={18} />
								Start radio
							</button>
						{/if}
					</div>
				</div>
			{:else}
				<p class="text-muted">Nothing playing. Search for a song to start the music.</p>
			{/if}
		</div>

		<!-- Desktop: Up next and Related next to the art (an upright screen: below it). -->
		{#if wide.current}
			<div class="flex min-h-0 flex-col overflow-hidden rounded-xl bg-surface/60">
				{@render tabs()}
				<div class="min-h-0 flex-1">{@render tabContent()}</div>
			</div>
		{/if}
	</div>

	<!-- Phones: the tabs at the bottom, edge to edge, a card that fades into the player; tapping one slides it up over the player. -->
	<!-- Swipe them up to open, like YTM (a tap works too). -->
	<div
		class="shrink-0 lg:hidden touch-none rounded-t-[20px] border-t border-white/10 bg-gradient-to-b from-white/10 to-transparent to-85%"
		role="presentation"
		bind:this={tabsBox}
		ontouchstart={(e) => (tabsSwipe = { y: e.touches[0].clientY, x: e.touches[0].clientX, from: null, t: e.timeStamp, v: 0 })}
		ontouchmove={tabsMove}
		ontouchend={tabsEnd}
		ontouchcancel={tabsEnd}
	>
		<!-- A handle: it's a sheet you pull up. -->
		<div class="mx-auto mt-2 h-1 w-8 rounded-full bg-white/30"></div>
		<!-- What's next, always in view: Up next is what this app is about. -->
		<NextPeek {room} onOpen={() => pickTab('queue')} />
		{@render tabs(true)}
	</div>
	{#if sheet && !wide.current}
		<div
			class="absolute inset-x-0 top-14 bottom-0 z-10 flex flex-col rounded-t-2xl bg-surface shadow-2xl lg:hidden {sheetY ? '' : 'transition-transform'}"
			style:transform={sheetY ? `translateY(${sheetY}px)` : undefined}
			transition:fly={{ y: 600, duration: sheetPulled ? 0 : motionMs(200), opacity: 1 }}
			role="presentation"
			ontouchstart={sheetTouchStart}
			ontouchmove={sheetTouchMove}
			ontouchend={sheetTouchEnd}
			ontouchcancel={sheetTouchEnd}
		>
			<button class="flex shrink-0 justify-center hit h-6 items-center" aria-label="Close" onclick={() => (sheet = false)}>
				<span class="h-1 w-10 rounded-full bg-white/30"></span>
			</button>
			<!-- Like YTM: the song playing stays in reach above the tabs (Settings → Player can leave it out). -->
			{#if settings.upNextSongRow.value && current && song}
				<div class="flex shrink-0 items-center gap-1 pr-1 pb-1 pl-4">
					<button class="hit flex min-w-0 flex-1 items-center gap-3 text-left" aria-label="Back to the player" onclick={() => (sheet = false)}>
						<Art {song} size={96} class="h-10 w-10" />
						<span class="min-w-0 flex-1">
							<span class="block truncate text-sm font-medium">{song.title}</span>
							<span class="block truncate text-xs text-muted">{song.artists.map((a) => a.name).join(', ')}</span>
						</span>
					</button>
					<button
						class="tap shrink-0 rounded-full p-2 disabled:opacity-40"
						disabled={playing ? !canPause(room, player) : !room.can('play_pause')}
						aria-label={playing ? 'Pause' : 'Play'}
						onclick={() => (playing ? pause(room, player) : play(room, player))}
					>
						<Icon name={playing ? 'pause' : 'play'} size={28} />
					</button>
					<NextButton {room} size={24} class="tap shrink-0 p-2" />
				</div>
			{/if}
			{@render tabs()}
			<div class="min-h-0 flex-1">{#if filled}{@render tabContent()}{/if}</div>
		</div>
	{/if}

	{#if showOutputs}
		<OutputsSheet {room} {player} onClose={() => (showOutputs = false)} {onToast} />
	{/if}
</div>
