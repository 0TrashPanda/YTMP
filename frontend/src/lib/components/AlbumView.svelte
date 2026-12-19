<script lang="ts">
	import Skeleton from './Skeleton.svelte';
	// An album page: its songs, in order.
	import { smallUrl, thumbUrl } from '../images.svelte';
	import Picture from './Picture.svelte';
	import { getAlbum } from '../api';
	import { formatTime } from '../format';
	import type { AlbumPage, ArtistRef } from '../protocol.gen';
	import type { RoomConnection } from '../room.svelte';
	import PinButton from './PinButton.svelte';
	import PlayAllButtons from './PlayAllButtons.svelte';
	import type { MenuTarget } from './SongMenu.svelte';
	import SongList from './SongList.svelte';

	let {
		room,
		id,
		title,
		onToast,
		onMenu,
		onArtist
	}: {
		room: RoomConnection;
		id: string;
		/** Shown while loading. */
		title: string;
		onToast: (text: string) => void;
		onMenu: (target: MenuTarget) => void;
		onArtist: (artist: ArtistRef) => void;
	} = $props();

	let album = $state<AlbumPage | null>(null);
	let buttons = $state<PlayAllButtons>();
	let error = $state<string | null>(null);

	$effect(() => {
		const albumId = id;
		album = null;
		error = null;
		getAlbum(albumId)
			.then((a) => albumId === id && (album = a))
			.catch((e) => (error = e instanceof Error ? e.message : "Couldn't load the album"));
	});

	const total = $derived(album?.songs.reduce((sum, s) => sum + s.durationMs, 0) ?? 0);
</script>

<div class="flex flex-col gap-6">
	<!-- Phones: the cover beside the title and the buttons under both, so the songs start higher. -->
	<header class="grid grid-cols-[8rem_minmax(0,1fr)] items-center gap-x-4 gap-y-2 px-2 sm:flex sm:items-end sm:gap-5">
		<div class="aspect-square w-32 shrink-0 overflow-hidden rounded-lg bg-raised shadow-2xl sm:w-56">
			{#if album?.thumbnails.at(-1)}
				<Picture src={thumbUrl(album.thumbnails, 544)!} small={smallUrl(album.thumbnails, 544)} lazy={false} class="h-full w-full object-cover" />
			{/if}
		</div>
		<div class="min-w-0 max-sm:contents">
			<div class="min-w-0">
				<p class="text-xs font-medium tracking-wide text-muted uppercase">{album?.kind ?? 'Album'}</p>
				<h1 class="text-2xl font-black break-words sm:text-4xl">{album?.title ?? title}</h1>
				{#if album}
					<p class="mt-1 text-muted">
						{#each album.artists as artist, i (i)}
							{#if i > 0}{', '}{/if}
							{#if artist.id}
								<button class="hit font-medium text-white hover:underline" onclick={() => onArtist(artist)}>{artist.name}</button>
							{:else}{artist.name}{/if}
						{/each}
						<!-- Phones: the artists on their own line, beside the cover there's no room for both. -->
						<span class="max-sm:hidden">{' • '}</span><span class="whitespace-nowrap max-sm:block">{album.year ? `${album.year} • ` : ''}{album.songs.length} songs • {formatTime(total)}</span>
					</p>
				{/if}
			</div>
			<div class="max-sm:col-span-2">
				<PlayAllButtons bind:this={buttons} {room} songs={album?.songs ?? null} name={album?.title ?? title} {onToast}>
					<PinButton pin={album ? { kind: 'album', id, title: album.title, art: thumbUrl(album.thumbnails, 120) } : null} {onToast} />
				</PlayAllButtons>
			</div>
		</div>
	</header>

	{#if error}
		<p class="px-2 text-accent">{error}</p>
	{:else if !album}
		<Skeleton art={false} />
	{:else}
		<section class="flex flex-col gap-1">
			<SongList {room} songs={album.songs} numbered showAlbum={false} playFrom={(i) => buttons?.playFrom(i)} page={{ album: id }} {onToast} {onMenu} />
		</section>
	{/if}
</div>
