<script lang="ts">
	// An artist page: top songs, albums and singles, videos and playlists (most of a YouTube
	// channel's page, opened as an artist), and what of theirs is in your library
	// (librarySearch.svelte.ts), in the order of Settings → Artist pages (sectionOrder.svelte.ts).
	// The library section never holds up the page: it joins once your library is there.
	import { smallUrl, thumbUrl } from '../images.svelte';
	import Picture from './Picture.svelte';
	import { getArtist, topSongs } from '../api';
	import { whileBusy } from '../busy.svelte';
	import { addToQueue, playNext, startRadio } from '../songActions';
	import { itemCard } from '../cards';
	import { librarySearch } from '../librarySearch.svelte';
	import { artistOrder, LIBRARY_SECTION } from '../sectionOrder.svelte';
	import type { AlbumRef, AlbumSummary, ArtistPage, PodcastRef } from '../protocol.gen';
	import type { RoomConnection } from '../room.svelte';
	import AlbumGrid from './AlbumGrid.svelte';
	import CardGrid from './CardGrid.svelte';
	import Icon from './Icon.svelte';
	import Skeleton from './Skeleton.svelte';
	import PinButton from './PinButton.svelte';
	import type { MenuTarget } from './SongMenu.svelte';
	import SongList from './SongList.svelte';

	let {
		room,
		id,
		name,
		onToast,
		onMenu,
		onAlbum,
		onPlaylist,
		onPodcast,
		onReorder
	}: {
		room: RoomConnection;
		id: string;
		/** Shown while loading. */
		name: string;
		onToast: (text: string) => void;
		onMenu: (target: MenuTarget) => void;
		onAlbum: (album: AlbumRef) => void;
		/** Opens all the artist's songs, as a playlist page (or [personal]: one of your own playlists). */
		onPlaylist: (playlist: { id: string; title: string }, personal?: boolean) => void;
		onPodcast: (podcast: PodcastRef) => void;
		/** Opens the setting for the order of the sections. */
		onReorder?: () => void;
	} = $props();

	let artist = $state<ArtistPage | null>(null);
	let error = $state<string | null>(null);
	let showAllSongs = $state(false);
	let showAllMine = $state(false);
	let showAllVideos = $state(false);
	let showBio = $state(false);

	$effect(() => {
		const artistId = id;
		artist = null;
		error = null;
		showAllSongs = false;
		showAllMine = false;
		showAllVideos = false;
		getArtist(artistId)
			.then((a) => artistId === id && (artist = a))
			.catch((e) => (error = e instanceof Error ? e.message : "Couldn't load the artist"));
	});

	// Your library, read once and kept (most often no request at all): from an effect, it is
	// looked at again once you turn out to be signed in.
	$effect(() => librarySearch.ensure());

	/** What of theirs is in your library. */
	const mine = $derived(artist ? librarySearch.ofArtist({ id, name: artist.name }) : { songs: [], items: [] });
	const mineCards = $derived(
		mine.items.flatMap(
			(item) => itemCard(item, { onArtist: () => {}, onAlbum, onPlaylist: (p) => onPlaylist(p, true), onPodcast }) ?? []
		)
	);

	const openAlbum = (album: AlbumSummary) => onAlbum({ id: album.id, name: album.title });

	// A server or phone from before they came sends neither.
	const videos = $derived(artist?.videos ?? []);
	const playlistCards = $derived(
		(artist?.playlists ?? []).flatMap((item) => itemCard(item, { onArtist: () => {}, onAlbum, onPlaylist: (p) => onPlaylist(p), onPodcast }) ?? [])
	);

	/** The sections with something to show, in your order. */
	const sections = $derived.by(() => {
		if (!artist) return [];
		const shown = [
			...(mine.songs.length || mineCards.length ? [LIBRARY_SECTION] : []),
			...(artist.songs.length || artist.songsPlaylistId ? ['songs'] : []),
			...(artist.albums.length ? ['albums'] : []),
			...(artist.singles.length ? ['singles'] : []),
			...(videos.length ? ['videos'] : []),
			...(playlistCards.length ? ['playlists'] : [])
		];
		return artistOrder.arrange(shown, (key) => key);
	});

	async function radio() {
		// A channel has no songs: its first video.
		const first = artist?.songs[0] ?? videos[0];
		if (!first) return;
		await startRadio(room, first, onToast, artist!.name);
	}

	async function addAll(position: 'next' | 'end') {
		const a = artist;
		if (!a?.songs.length) return;
		const songs = await whileBusy(`Adding songs by ${a.name}…`, topSongs(a));
		const name = `${songs.length} songs by ${a.name}`;
		await (position === 'next' ? playNext : addToQueue)(room, songs, name, onToast);
	}
</script>

<div class="flex flex-col gap-6">
	<!-- A wide banner with the artist's picture, the name on it at the bottom left (the design the owner liked, 2026-12-24). -->
	<header class="flex flex-col gap-4">
		<div class="relative -mx-3 h-52 overflow-hidden bg-raised sm:-mx-6 sm:h-72">
			{#if artist?.thumbnails.at(-1)}
				<Picture src={thumbUrl(artist.thumbnails, 1200)!} small={smallUrl(artist.thumbnails, 400)} lazy={false} class="h-full w-full object-cover object-[center_30%]" />
			{/if}
			<div class="absolute inset-0 bg-gradient-to-t from-bg via-bg/30 to-transparent" aria-hidden="true"></div>
			<div class="absolute inset-x-0 bottom-0 px-5 pb-3 sm:px-8 sm:pb-5">
				<p class="text-xs font-medium tracking-wide text-[#dddddd] uppercase">Artist</p>
				<h1 class="truncate text-3xl font-black sm:text-5xl">{artist?.name ?? name}</h1>
			</div>
		</div>
		<div class="flex flex-wrap items-center gap-x-2 gap-y-3 px-2">
			{#if room.can('start_radio')}
				<button class="hit flex items-center gap-2 rounded-full bg-white px-4 py-2 text-sm font-medium text-black disabled:opacity-40" disabled={!artist || (!artist.songs.length && !videos.length)} onclick={radio}>
					<Icon name="radio" size={18} /> Start radio
				</button>
			{/if}
			{#if room.can('add_songs')}
				<button class="hit flex items-center gap-2 rounded-full bg-raised px-4 py-2 text-sm hover:bg-line max-sm:p-[11px] disabled:opacity-40" disabled={!artist?.songs.length} onclick={() => addAll('end')}>
					<Icon name="playlistAdd" size={18} /> <span class="max-sm:sr-only">Add top songs</span>
				</button>
			{/if}
			<PinButton pin={artist ? { kind: 'artist', id, title: artist.name, art: thumbUrl(artist.thumbnails, 120) } : null} {onToast} />
		</div>
	</header>

	{#if error}
		<p class="px-2 text-accent">{error}</p>
	{:else if !artist}
		<Skeleton rows={5} />
	{:else}
		{#if artist.description}
			<button class="px-2 text-left text-sm text-muted {showBio ? '' : 'line-clamp-2'}" onclick={() => (showBio = !showBio)}>{artist.description}</button>
		{/if}
		{#each sections as key (key)}
			{#if key === LIBRARY_SECTION}
				<section class="flex flex-col gap-1" aria-label="From your library">
					<h2 class="px-2 pb-1 text-xl font-bold">From your library</h2>
					{#if mine.songs.length}
						<SongList {room} songs={showAllMine ? mine.songs : mine.songs.slice(0, 5)} page={{ artist: id }} {onToast} {onMenu} />
						{#if mine.songs.length > 5}
							<button class="self-start rounded-full px-3 py-1.5 text-sm text-muted hover:bg-raised hover:text-white" onclick={() => (showAllMine = !showAllMine)}>
								{showAllMine ? 'Show less' : `Show all ${mine.songs.length}`}
							</button>
						{/if}
					{/if}
					{#if mineCards.length}
						<div class={mine.songs.length ? 'pt-2' : ''}><CardGrid cards={mineCards} /></div>
					{/if}
				</section>
			{:else if key === 'songs'}
				<section class="flex flex-col gap-1">
					<h2 class="px-2 pb-1 text-xl font-bold">Songs</h2>
					<SongList {room} songs={showAllSongs ? artist.songs : artist.songs.slice(0, 5)} page={{ artist: id }} {onToast} {onMenu} />
					{#if artist.songsPlaylistId}
						{@const all = { id: artist.songsPlaylistId, title: `Songs by ${artist.name}` }}
						<!-- Like YTM: all their songs on a page of their own. -->
						<button class="self-start rounded-full border border-line px-4 py-1.5 text-sm font-medium hover:bg-raised" onclick={() => onPlaylist(all)}>Show all</button>
					{:else if artist.songs.length > 5}
						<button class="self-start rounded-full px-3 py-1.5 text-sm text-muted hover:bg-raised hover:text-white" onclick={() => (showAllSongs = !showAllSongs)}>
							{showAllSongs ? 'Show less' : `Show all ${artist.songs.length}`}
						</button>
					{/if}
				</section>
			{:else if key === 'albums'}
				<section class="flex flex-col gap-3">
					<h2 class="px-2 text-xl font-bold">Albums</h2>
					<AlbumGrid albums={artist.albums} onOpen={openAlbum} />
				</section>
			{:else if key === 'singles'}
				<section class="flex flex-col gap-3">
					<h2 class="px-2 text-xl font-bold">Singles & EPs</h2>
					<AlbumGrid albums={artist.singles} onOpen={openAlbum} />
				</section>
			{:else if key === 'videos'}
				<section class="flex flex-col gap-1">
					<h2 class="px-2 pb-1 text-xl font-bold">Videos</h2>
					<SongList {room} songs={showAllVideos ? videos : videos.slice(0, 5)} page={{ artist: id }} {onToast} {onMenu} />
					{#if videos.length > 5}
						<button class="self-start rounded-full px-3 py-1.5 text-sm text-muted hover:bg-raised hover:text-white" onclick={() => (showAllVideos = !showAllVideos)}>
							{showAllVideos ? 'Show less' : `Show all ${videos.length}`}
						</button>
					{/if}
				</section>
			{:else if key === 'playlists'}
				<section class="flex flex-col gap-3">
					<h2 class="px-2 text-xl font-bold">Playlists</h2>
					<CardGrid cards={playlistCards} />
				</section>
			{/if}
		{/each}
		{#if onReorder && sections.length > 1}
			<button class="flex items-center gap-2 self-start rounded-full px-3 py-2 text-sm text-muted hover:bg-raised hover:text-white" onclick={onReorder}>
				<Icon name="tune" size={18} /> Change the order of these sections
			</button>
		{/if}
	{/if}
</div>
