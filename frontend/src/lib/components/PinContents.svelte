<script lang="ts">
	// A pin shown on Home with its songs (Settings → Home): the first songs of the playlist or
	// album, the artist's top songs, or the podcast's newest episodes. More opens its page.
	import { getAlbum, getArtist, getPlaylist, openPlaylist, getPodcast, topSongs } from '../api';
	import { youtube } from '../youtube.svelte';
	import type { Layout, Pin } from '../home.svelte';
	import type { Song } from '../protocol.gen';
	import type { RoomConnection } from '../room.svelte';
	import { songTiles } from '../dial';
	import SongCarousel from './SongCarousel.svelte';
	import SpeedDial from './SpeedDial.svelte';
	import SongList from './SongList.svelte';
	import type { MenuTarget } from './SongMenu.svelte';

	let {
		room,
		pin,
		layout,
		onToast,
		onMenu,
		onScrolls
	}: { room: RoomConnection; pin: Pin; layout: Layout; onToast: (text: string) => void; onMenu: (target: MenuTarget) => void; onScrolls?: (scrolls: boolean) => void } = $props();

	/** A carousel holds five pages of four, a speed dial two of nine; a list stays short (More shows the rest). */
	const SHOWN: Record<Layout, number> = { carousel: 20, list: 10, dial: 18 };

	let songs = $state<Song[] | null>(null);
	let error = $state(false);

	async function load(): Promise<Song[]> {
		switch (pin.kind) {
			case 'playlist':
				return pin.personal ? (await getPlaylist(pin.id, true)).songs : (await openPlaylist(pin.id, () => !!youtube.account)).page.songs;
			case 'album':
				return (await getAlbum(pin.id)).songs;
			case 'artist':
				return topSongs(await getArtist(pin.id));
			case 'podcast':
				return (await getPodcast(pin.id)).episodes.map((e) => e.song);
		}
	}

	$effect(() => {
		void pin.id;
		load()
			.then((s) => (songs = s))
			.catch(() => (error = true));
	});
</script>

{#if error}
	<p class="px-2 text-sm text-muted">Couldn't load it.</p>
{:else if !songs}
	<div class="flex animate-pulse flex-col gap-2 px-2">
		{#each [0, 1, 2, 3] as i (i)}
			<div class="h-12 rounded-md bg-raised"></div>
		{/each}
	</div>
{:else if !songs.length}
	<p class="px-2 text-sm text-muted">Nothing in it yet.</p>
{:else if layout === 'dial'}
	<SpeedDial tiles={songTiles(songs.slice(0, SHOWN.dial), room, onToast, onMenu)} />
{:else if layout === 'list'}
	<SongList {room} songs={songs.slice(0, SHOWN.list)} {onToast} {onMenu} />
{:else}
	<SongCarousel {room} songs={songs.slice(0, SHOWN.carousel)} {onToast} {onMenu} {onScrolls} />
{/if}
