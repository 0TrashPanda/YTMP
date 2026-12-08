<script lang="ts">
	import { modal } from '../modal';
	import { hold } from '../hold';
	import { playOnLast } from '../playOn';
	import { playingOnText, speakersPlaying } from '../playingOn';
	import { holds } from '../songMenu.svelte';
	import { wheelAdjust } from '../wheel';
	import { nativeBridge } from '../native';
	import { settings } from '../settings.svelte';
	import { skipBySwipe, SKIP_SWIPE_PX } from '../songActions';
	import { MediaQuery } from 'svelte/reactivity';
	import { getAlbum, prefetch } from '../api';
	import { artistNames, formatTime } from '../format';
	import { images } from '../images.svelte';
	import { likes } from '../likes.svelte';
	import { isYoutubeSong } from '../ownModule.svelte';
	import { shows } from '../soloLook.svelte';
	import { youtube } from '../youtube.svelte';
	import type { AlbumRef, ArtistRef, PodcastRef } from '../protocol.gen';
	import { canPause, pause, play, type RoomPlayer } from '../player.svelte';
	import SourceBadge from './SourceBadge.svelte';
	import type { RoomConnection } from '../room.svelte';
	import Art from './Art.svelte';
	import Icon from './Icon.svelte';
	import NextButton from './NextButton.svelte';
	import RepeatButton from './RepeatButton.svelte';
	import ShuffleButton from './ShuffleButton.svelte';
	import OutputsSheet from './OutputsSheet.svelte';
	import Progress from './Progress.svelte';
	import SkipButtons from './SkipButtons.svelte';
	import SpeedButton from './SpeedButton.svelte';
	import { sleepTimer } from '../sleepTimer.svelte';

	let {
		room,
		player,
		positionMs,
		expanded,
		onExpand,
		onToast,
		onSongMenu,
		onArtist,
		onAlbum,
		onPodcast,
		onSleepTimer
	}: {
		room: RoomConnection;
		player: RoomPlayer;
		positionMs: number;
		/** The full player is open. */
		expanded: boolean;
		/** Open (true) or close the full player. */
		onExpand: (open: boolean) => void;
		onToast: (text: string) => void;
		/** Right-click or ⋮ on the current song. */
		onSongMenu: (event: MouseEvent) => void;
		onArtist: (artist: ArtistRef) => void;
		onAlbum: (album: AlbumRef) => void;
		onPodcast: (podcast: PodcastRef) => void;
		/** The sleep timer's sheet (a moon shows while it runs). */
		onSleepTimer: () => void;
	} = $props();

	let showOutputs = $state(false);
	/** ? shows the keyboard shortcuts, like YTM. */
	let showKeys = $state(false);
	const KEYS: [string[], string][] = [
		[['Space', 'K'], 'Play or pause'],
		[['N'], 'Next song'],
		[['P'], 'Previous song'],
		[['←', '→'], '10 seconds back or ahead'],
		[['↑', '↓'], 'Volume'],
		[['/'], 'Search'],
		[['?'], 'These shortcuts']
	];
	/** The speakers and TVs it plays on: the room's, and those this computer plays it on itself (Near this computer). */
	const speakers = $derived(speakersPlaying(room.state, room.me));
	const activeOutputs = $derived(speakers.length);

	const current = $derived(room.state?.nowPlaying ?? null);
	const playback = $derived(room.state?.playback);
	const duration = $derived(current?.item.song.durationMs ?? 0);
	// A new song whose stream is being looked up, or that waits for everyone's players to load it, counts as playing (and loading).
	const playing = $derived(!!playback?.playing || !!playback?.starting || !!playback?.loading);
	// A paused room may not have the stream yet (a restored room gets it on play): only loading while playing.
	const loading = $derived(current !== null && (current.streamUrl === null || !!playback?.starting) && playing);
	// Buffering only while the room plays: paused (a restored room), the player may still be looking the song up.
	const status = $derived(loading ? ' • loading…' : player.buffering && playing ? ' • buffering…' : '');
	/**
	 * Desktop: the room plays but not on this device, nor on a speaker or TV it chose: says so next
	 * to Play here (the phone's player says "Not playing here"). Settings → Solo rooms can hide it.
	 */
	const silentHere = $derived(!!current && playing && !player.enabled && activeOutputs === 0 && shows(room, 'playingOn'));

	// Phones: swipe the mini player up to open the full player (a tap opens it too). Down
	// clears the room when Settings → Playback says so (Undo puts it back), like YTM's mini player.
	let swipeStart: number | null = null;
	let startX = 0;
	let drop = $state(0);
	const swipeClears = $derived(settings.clearRoomBy.value !== 'button' && room.can('remove_own'));
	const DROP_CLEARS_PX = 60;
	// Sideways skips (Settings → Taps and swipes → Swipe to skip): the first clear direction decides.
	let slide = $state(0);
	let axis: 'x' | 'y' | null = null;
	const swipeSkips = $derived(['both', 'mini'].includes(settings.swipeSkips.value));

	// Desktop, like YTM: "Artist • Album • Year". Songs don't carry their year, so it comes
	// from the album's page (remembered, so once per album).
	const wide = new MediaQuery('min-width: 640px');
	const albumId = $derived(current?.item.song.album?.id ?? null);
	let year = $state<string | null>(null);
	$effect(() => {
		const id = albumId;
		year = null;
		if (!id || !wide.current) return;
		let stale = false;
		getAlbum(id)
			.then((album) => {
				if (!stale) year = album.year;
			})
			.catch(() => {}); // just no year
		return () => (stale = true);
	});

	// Desktop: thumbs up next to the song, like YTM.
	const songId = $derived(current?.item.song.id);
	const liked = $derived(likes.get(songId));
	const rating = $derived(likes.rating(songId));
	/** Thumbs down; in a solo room the song is skipped too, like YouTube Music (not in a party: it's everyone's music). */
	async function toggleDislike(id: string) {
		if (rating === null) return;
		const disliking = rating !== 'dislike';
		const solo = room.state?.room.visibility === 'private';
		if ((await likes.rate(id, disliking ? 'dislike' : 'none', onToast)) && disliking && solo && room.can('skip')) await room.run({ kind: 'Skip', play: false });
	}
	// The next song's too, so its button is right as soon as it starts.
	const nextId = $derived(room.state?.queue[0]?.song.id);
	$effect(() => {
		if (songId && wide.current) likes.load(songId);
		if (nextId && wide.current) likes.load(nextId);
	});

	/**
	 * Keyboard shortcuts in a browser (not in the app; Space is in the room page): k play/pause, n next, p previous,
	 * ← → 10 seconds back/ahead, ↑ ↓ volume, / search. Not while typing or with Ctrl/Alt/Cmd.
	 */
	function shortcut(e: KeyboardEvent) {
		if (nativeBridge || e.ctrlKey || e.altKey || e.metaKey || e.defaultPrevented) return;
		const target = e.target as HTMLElement | null;
		if (target?.closest('input, textarea, select, [contenteditable="true"], [role="dialog"]')) return;
		const key = e.key.length === 1 ? e.key.toLowerCase() : e.key;
		const seek = (delta: number) => room.run({ kind: 'Seek', positionMs: Math.max(0, Math.min(duration, Math.round(positionMs + delta))) });
		let handled = true;
		if (key === 'k') {
			if (current && (playing ? canPause(room, player) : room.can('play_pause'))) (playing ? pause(room, player) : play(room, player));
		} else if (key === 'n') {
			if (current) room.next();
		} else if (key === 'p') {
			if (room.canPrevious) room.run({ kind: 'Previous' });
		} else if (key === 'ArrowRight') {
			if (current && room.can('seek')) seek(10_000);
		} else if (key === 'ArrowLeft') {
			if (current && room.can('seek')) seek(-10_000);
		} else if (key === 'ArrowUp') {
			player.setVolume(Math.min(1, Math.round((player.volume + 0.05) * 100) / 100));
		} else if (key === 'ArrowDown') {
			player.setVolume(Math.max(0, Math.round((player.volume - 0.05) * 100) / 100));
		} else if (key === '/') {
			document.querySelector<HTMLInputElement>('input[data-search]')?.focus();
		} else if (key === '?') {
			showKeys = true;
		} else {
			handled = false;
		}
		if (handled) e.preventDefault();
	}

	/**
	 * Phones: a tap on the song opens the full player as soon as the finger lifts. Not by its
	 * click: right after the player was swiped down, Chrome swallows the next tap's click (it
	 * takes it as stopping that swipe's fling), so it needed two taps.
	 */
	let tap: { x: number; y: number; at: number } | null = null;
	function tapEnd(event: TouchEvent) {
		const t = tap;
		tap = null;
		swipeStart = null;
		axis = null;
		if (slide) {
			const skips = Math.abs(slide) >= SKIP_SWIPE_PX;
			const forward = slide < 0;
			slide = 0;
			if (skips) skipBySwipe(room, forward);
			return;
		}
		if (drop) {
			const clears = drop >= DROP_CLEARS_PX;
			drop = 0;
			if (clears) void room.run({ kind: 'ClearRoom' });
			return;
		}
		if (!t || event.timeStamp - t.at > 500 || !current || !(event.target as Element).closest('[data-opens-player]')) return;
		// Instead of the click (if it comes), so it doesn't open twice.
		event.preventDefault();
		onExpand(true);
	}

	/** Desktop: a click anywhere on the bar that isn't on a button or link opens (or closes) the full player, like YTM. */
	function barClick(event: MouseEvent) {
		if ((event.target as Element).closest('button, a, input')) return;
		if (current || expanded) onExpand(!expanded);
	}
</script>

<svelte:window onkeydown={shortcut} />

<footer class="relative z-40 border-line bg-surface sm:border-t">
	<!-- Phones: YTM's mini player. The song (tap or swipe up for the full player), play/pause, next. -->
	<div
		class="sm:hidden"
		role="presentation"
		ontouchstart={(e) => {
			swipeStart = e.touches[0].clientY;
			startX = e.touches[0].clientX;
			axis = null;
			tap = { x: e.touches[0].clientX, y: e.touches[0].clientY, at: e.timeStamp };
		}}
		ontouchmove={(e) => {
			const dx = e.touches[0].clientX - startX;
			const dy = e.touches[0].clientY - (swipeStart ?? e.touches[0].clientY);
			if (tap && Math.hypot(e.touches[0].clientX - tap.x, e.touches[0].clientY - tap.y) > 10) tap = null;
			if (axis === null && Math.hypot(dx, dy) > 10) axis = Math.abs(dx) > Math.abs(dy) ? 'x' : 'y';
			if (axis === 'x') {
				if (swipeSkips && current) slide = dx;
				return;
			}
			if (swipeStart !== null && swipeStart - e.touches[0].clientY > 30) {
				swipeStart = null;
				drop = 0;
				if (current) onExpand(true);
			} else if (swipeStart !== null && swipeClears && current) {
				drop = Math.max(0, e.touches[0].clientY - swipeStart);
			}
		}}
		ontouchcancel={() => {
			drop = 0;
			slide = 0;
			axis = null;
			swipeStart = null;
		}}
		ontouchend={tapEnd}
	>
		<div
			class="flex h-16 items-center gap-1 pr-1 pl-2 {drop || slide ? '' : 'transition-[translate,opacity]'}"
			style:translate="{slide}px {Math.min(drop, 64)}px"
			style:opacity={drop ? Math.max(0.3, 1 - drop / 100) : slide ? Math.max(0.4, 1 - Math.abs(slide) / 200) : undefined}
		>
			<button class="flex min-w-0 flex-1 items-center gap-2.5 text-left" data-opens-player disabled={!current} onclick={() => onExpand(true)} oncontextmenu={onSongMenu}>
				<Art song={current?.item.song ?? null} size={96} class="h-10 w-10 shrink-0" />
				<div class="min-w-0 flex-1">
					<div class="truncate text-sm font-medium {current ? '' : 'text-muted'}">{current?.item.song.title ?? 'Search for a song to start'}</div>
					<div class="truncate text-xs text-muted">
						{#if current}{artistNames(current.item.song)}{status}{/if}
					</div>
				</div>
			</button>
			<button
				class="shrink-0 rounded-full p-1.5 disabled:opacity-40"
				disabled={!current || (playing ? !canPause(room, player) : !room.can('play_pause'))}
				aria-label={playing ? 'Pause' : 'Play'}
				onclick={() => (playing ? pause(room, player) : play(room, player))}
			>
				<Icon name={playing ? 'pause' : 'play'} size={32} />
			</button>
			<NextButton {room} size={26} class="tap shrink-0 p-1.5" />
		</div>
		<!-- At the bottom, between the mini player and the bottom bar, like YTM. -->
		<div class="h-0.5 bg-white/15">
			<div class="h-full bg-accent" style:width="{duration ? Math.min(100, (positionMs / duration) * 100) : 0}%"></div>
		</div>
	</div>

	<!-- Larger screens: controls left, the song in the middle (centered), outputs and "Play here" right. -->
	<div class="hidden sm:block">
		<Progress {room} {positionMs} />
		<div class="grid h-18 cursor-pointer grid-cols-[1fr_minmax(0,auto)_1fr] items-center gap-4 px-4" role="presentation" onclick={barClick}>
			<div class="flex items-center justify-self-start">
				<button class="rounded-full p-2 hover:bg-raised disabled:opacity-40" aria-label="Previous" disabled={!room.canPrevious} onclick={() => room.run({ kind: 'Previous' })}>
					<Icon name="previous" />
				</button>
				{#snippet playPause()}
					<button
						class="rounded-full p-2 hover:bg-raised disabled:opacity-40"
						disabled={!current || (playing ? !canPause(room, player) : !room.can('play_pause'))}
						aria-label={playing ? 'Pause' : 'Play'}
						onclick={() => (playing ? pause(room, player) : play(room, player))}
					>
						<Icon name={playing ? 'pause' : 'play'} size={36} />
					</button>
				{/snippet}
				{#if current?.item.song.podcast}
					<!-- Episodes: back 10 s and ahead 30 s around play, like YTM. -->
					<SkipButtons {room} {positionMs}>{@render playPause()}</SkipButtons>
				{:else}
					{@render playPause()}
				{/if}
				<NextButton {room} class="p-2 hover:bg-raised" />
				{#if current?.item.song.podcast}
					<SpeedButton {room} {onToast} up />
				{/if}
				{#if current}
					<span class="pl-2 text-xs whitespace-nowrap text-muted tabular-nums">
						{formatTime(Math.min(positionMs, duration))} / {formatTime(duration)}
					</span>
				{/if}
				<SourceBadge source={player.audioSource} class="ml-2" />
			</div>

			<div class="flex w-full max-w-xl min-w-0 items-center justify-center gap-3 justify-self-center" role="presentation" oncontextmenu={onSongMenu}>
				<div class="flex min-w-0 items-center gap-3" title={current ? `Added by ${current.item.addedByName}` : undefined}>
					{#if current}<Art song={current.item.song} size={96} class="h-12 w-12 shrink-0" />{/if}
					<div class="min-w-0">
						<div class="truncate font-medium {current ? '' : 'text-muted'}">{current?.item.song.title ?? 'Search for a song to start'}</div>
						{#if current}
							{@const song = current.item.song}
							<!-- The album shortens ("…"), the names stay whole (unless one is longer than the line). Not one truncated line: a too-long button in it vanishes whole and leaves a gap. -->
							<div class="flex min-w-0 overflow-hidden text-sm whitespace-pre text-muted">
								{#if song.podcast}
									{@const podcast = song.podcast}
									<button class="max-w-full shrink-0 truncate hover:text-white hover:underline" onclick={() => onPodcast(podcast)} onpointerenter={() => prefetch('podcast', podcast.id)}>{podcast.name}</button>
								{/if}
								{#each song.artists as artist, i (i)}
									{#if i > 0}<span class="shrink-0">{', '}</span>{/if}<button class="max-w-full shrink-0 truncate hover:text-white hover:underline" onclick={() => onArtist(artist)} onpointerenter={() => artist.id && prefetch('artist', artist.id)}
										>{artist.name}</button
									>
								{/each}
								{#if song.album}
									{@const album = song.album}
									<span class="shrink-0">{' • '}</span><button class="min-w-0 truncate hover:text-white hover:underline" onclick={() => onAlbum(album)} onpointerenter={() => album.id && prefetch('album', album.id)}>{album.name}</button>
								{/if}
								<span class="shrink-0">{#if year}{` • ${year}`}{/if}{status}</span>
							</div>
						{/if}
					</div>
				</div>
				{#if current && youtube.account && isYoutubeSong(current.item.song.id) && images.dislikeButton !== 'hidden'}
					{@const id = current.item.song.id}
					<button
						class="shrink-0 rounded-full p-1.5 text-muted hover:bg-raised hover:text-white disabled:opacity-40 {rating === 'dislike' ? 'text-white' : ''} {images.dislikeButton === 'dim' ? 'opacity-35 hover:opacity-100' : ''}"
						disabled={rating === null}
						aria-label={rating === 'dislike' ? 'Remove dislike' : 'Dislike'}
						aria-pressed={rating === 'dislike'}
						onclick={() => toggleDislike(id)}
					>
						<Icon name={rating === 'dislike' ? 'disliked' : 'dislike'} size={20} />
					</button>
				{/if}
				{#if current && youtube.account && isYoutubeSong(current.item.song.id)}
					{@const id = current.item.song.id}
					<button
						class="shrink-0 rounded-full p-1.5 text-muted hover:bg-raised hover:text-white disabled:opacity-40 {liked ? 'text-white' : ''}"
						disabled={liked === null}
						aria-label={liked ? 'Remove like' : 'Like'}
						aria-pressed={!!liked}
						onclick={() => liked !== null && likes.set(id, !liked, onToast)}
					>
						<Icon name={liked ? 'liked' : 'like'} size={20} />
					</button>
				{/if}
				{#if current}
					<button
						class="shrink-0 rounded-full p-1.5 text-muted hover:bg-raised hover:text-white"
						aria-label="More for {current.item.song.title}"
						onclick={(e) => {
							const r = e.currentTarget.getBoundingClientRect();
							onSongMenu(new MouseEvent('contextmenu', { clientX: r.left, clientY: r.top - 8 }));
						}}
					>
						<Icon name="more" size={20} />
					</button>
				{/if}
			</div>

			<div class="flex items-center gap-2 justify-self-end">
				{#if player.enabled}
					<input
						type="range"
						class="hidden w-24 accent-white md:block"
						min="0"
						max="1"
						step="0.01"
						value={player.volume}
						aria-label="Volume"
						use:wheelAdjust
						oninput={(e) => player.setVolume(Number(e.currentTarget.value))}
					/>
				{/if}
				<!-- Like YTM: repeat and shuffle next to the volume. -->
				{#if sleepTimer.active}
					<button class="hidden rounded-full p-2 text-accent hover:bg-raised md:block" aria-label="Sleep timer" title="Sleep timer" onclick={onSleepTimer}>
						<Icon name="sleep" size={20} />
					</button>
				{/if}
				<RepeatButton {room} size={20} class="hidden p-2 hover:bg-raised md:block" />
				<ShuffleButton {room} {onToast} size={20} class="hidden p-2 hover:bg-raised md:block" />
				{#if shows(room, 'cast')}
					<!-- Like the phone's player says "Playing on Kitchen": the names next to the icon on a wide screen. -->
					<button
						class="flex min-w-0 items-center gap-2 rounded-full p-2 hover:bg-raised {activeOutputs ? 'text-accent' : ''}"
						aria-label="Play on"
						title={activeOutputs ? `Playing on ${playingOnText(speakers, player.enabled)}` : 'Play on a speaker or TV'}
						onclick={() => (showOutputs = true)}
						use:hold={holds('playOn') ? () => void playOnLast(room, onToast).then((done) => done || (showOutputs = true)) : null}
					>
						<Icon name="cast" size={20} class="shrink-0" />
						{#if activeOutputs}
							<span class="hidden max-w-40 truncate text-sm xl:inline" aria-hidden="true">{playingOnText(speakers, false)}</span>
						{/if}
					</button>
				{/if}
				{#if silentHere}
					<span class="hidden text-sm whitespace-nowrap text-muted lg:inline">Not playing here</span>
				{/if}
				<button
					data-listen-toggle
					class="flex items-center gap-2 rounded-full px-3 py-2 text-sm font-medium whitespace-nowrap
						{player.enabled ? 'bg-white text-black' : silentHere ? 'bg-raised ring-1 ring-white/70 hover:bg-line' : 'bg-raised hover:bg-line'}"
					aria-pressed={player.enabled}
					aria-label="Play here"
					onclick={() => (player.enabled ? player.disable() : player.enable())}
					title={silentHere ? 'Not playing on this device: play the music here' : 'Play the music on this device'}
				>
					<Icon name="headphones" size={20} />
					<span class="{silentHere ? 'inline' : 'hidden lg:inline'}" aria-hidden="true">{player.enabled ? 'Playing here' : 'Play here'}</span>
				</button>
				<button
					class="rounded-full p-2 hover:bg-raised disabled:opacity-40"
					disabled={!current && !expanded}
					aria-label={expanded ? 'Close the player' : 'Open the player'}
					onclick={() => onExpand(!expanded)}
				>
					<Icon name={expanded ? 'collapse' : 'expand'} />
				</button>
			</div>
		</div>
	</div>
	{#if showOutputs}
		<OutputsSheet {room} {player} onClose={() => (showOutputs = false)} {onToast} />
	{/if}
	{#if showKeys}
		<div class="fixed inset-0 z-[70] flex items-center justify-center bg-black/60 p-4" role="presentation" onclick={() => (showKeys = false)}>
			<!-- Keys: use:modal (Escape, Tab). The click only keeps it from reaching the backdrop. -->
			<!-- svelte-ignore a11y_click_events_have_key_events -->
			<div class="w-full max-w-sm rounded-2xl bg-surface p-6 ring-1 ring-line" role="dialog" aria-label="Keyboard shortcuts" tabindex="-1" use:modal={() => (showKeys = false)} onclick={(e) => e.stopPropagation()}>
				<h2 class="mb-4 text-lg font-bold">Keyboard shortcuts</h2>
				<dl class="flex flex-col gap-2.5 text-sm">
					{#each KEYS as [keys, what] (what)}
						<div class="flex items-center justify-between gap-4">
							<dt class="text-muted">{what}</dt>
							<dd class="flex gap-1">
								{#each keys as k (k)}<kbd class="min-w-7 rounded bg-raised px-2 py-0.5 text-center font-sans text-xs ring-1 ring-line">{k}</kbd>{/each}
							</dd>
						</div>
					{/each}
				</dl>
				<div class="mt-5 flex justify-end">
					<button class="rounded-full px-4 py-2 text-sm font-medium hover:bg-raised" onclick={() => (showKeys = false)}>Close</button>
				</div>
			</div>
		</div>
	{/if}
	{#if player.error}
		<p class="px-4 pb-2 text-sm text-accent">{player.error}</p>
	{/if}
</footer>
