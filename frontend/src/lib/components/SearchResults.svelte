<script lang="ts">
	// Search results with YTM's chips (all, songs, videos, albums, …), or "Find similar" for a
	// song. Songs (also a song as the top result): tap, swipe and hold = what they do in song lists, ⋮ or right-click = song menu. Albums, artists and
	// playlists open their page; holding them, a right-click or their ⋮ opens their card menu (also the
	// top result). All also has a section with what matches in your own library
	// (librarySearch.svelte.ts), the sections in the order of Settings → Search
	// (sectionOrder.svelte.ts); the Library chip shows only your library, without asking YouTube Music.
	import { smallUrl, thumbUrl } from '../images.svelte';
	import Picture from './Picture.svelte';
	import { getSong, search, similar } from '../api';
	import { parseLink } from '../links';
	import { addToQueue, menuAt, playNext, playNow, quoted, startRadio } from '../songActions';
	import { ACTION_ICONS, ACTION_NAMES, RowGestures, type QueueAction } from '../gestures.svelte';
	import { itemCard } from '../cards';
	import { openCardMenu } from '../cardMenu.svelte';
	import { artistNames } from '../format';
	import { librarySearch } from '../librarySearch.svelte';
	import { LIBRARY_SECTION, searchOrder, TOP_SECTION } from '../sectionOrder.svelte';
	import { settings } from '../settings.svelte';
	import { youtube } from '../youtube.svelte';
	import type { RadioFrom, AlbumRef, ArtistRef, PodcastRef, SearchItem, SearchPage, SearchType, Song } from '../protocol.gen';
	import type { RoomConnection } from '../room.svelte';
	import CardGrid from './CardGrid.svelte';
	import PlaylistRows from './PlaylistRows.svelte';
	import SongList from './SongList.svelte';
	import Icon from './Icon.svelte';
	import Skeleton from './Skeleton.svelte';
	import type { MenuTarget } from './SongMenu.svelte';

	let {
		room,
		query,
		type = 'all',
		library = false,
		onType = () => {},
		onLibrary = () => {},
		onReorder,
		similarTo = null,
		similarFrom = 'mix',
		plain = false,
		onToast,
		onMenu,
		onArtist = () => {},
		onAlbum = () => {},
		onPlaylist = () => {},
		onPodcast = () => {}
	}: {
		room: RoomConnection;
		query: string;
		type?: SearchType;
		/** A chip (or a section's "More") was picked. */
		onType?: (type: SearchType) => void;
		/** Only your library (the Library chip). */
		library?: boolean;
		/** The Library chip (or the library section's "More") was picked. */
		onLibrary?: () => void;
		/** Opens the setting for the order of the sections. */
		onReorder?: () => void;
		/** Show songs similar to this one instead of searching. */
		similarTo?: Song | null;
		/** Find similar from both YouTube Music and the song graph, or only one of them. */
		similarFrom?: RadioFrom;
		/** Similar songs from YouTube Music without your account or the song graph (Related without your history). */
		plain?: boolean;
		onToast: (text: string) => void;
		onMenu: (target: MenuTarget) => void;
		onArtist?: (artist: ArtistRef) => void;
		onAlbum?: (album: AlbumRef) => void;
		onPlaylist?: (playlist: { id: string; title: string }, personal?: boolean) => void;
		onPodcast?: (podcast: PodcastRef) => void;
	} = $props();

	const CHIPS: [SearchType | typeof LIBRARY_SECTION, string][] = [
		['all', 'All'],
		[LIBRARY_SECTION, 'Library'],
		['songs', 'Songs'],
		['videos', 'Videos'],
		['albums', 'Albums'],
		['artists', 'Artists'],
		['community_playlists', 'Community playlists'],
		['featured_playlists', 'Featured playlists'],
		['podcasts', 'Podcasts'],
		['episodes', 'Episodes']
	];

	let page = $state<SearchPage>({ sections: [] });
	/** A pasted song link: that song is the result. */
	const link = $derived(similarTo ? null : parseLink(query));
	let loading = $state(false);
	let error = $state<string | null>(null);
	/** Try again after an error: the search runs once more. */
	let attempt = $state(0);

	/** Only your library: nothing is asked of YouTube Music. */
	const libraryOnly = $derived(library && !!youtube.account && !similarTo && !link);
	/** Also what matches in your library: in All. */
	const withLibrary = $derived(!similarTo && !link && (libraryOnly || type === 'all'));
	const mine = $derived(
		withLibrary ? librarySearch.find(query, libraryOnly ? { songs: 100, items: 30, loose: true } : { songs: 4, items: 6, loose: false }) : { songs: [], sections: [] }
	);

	$effect(() => {
		if (withLibrary && query.trim()) librarySearch.ensure();
	});

	// Cancel searches that are no longer needed.
	$effect(() => {
		void attempt;
		const q = query.trim();
		const seed = similarTo;
		const asNobody = plain;
		const t = type;
		const songLink = link?.kind === 'song' ? link : null;
		if ((!q && !seed) || libraryOnly) {
			page = { sections: [] };
			loading = false;
			error = null;
			return;
		}
		const controller = new AbortController();
		const timer = setTimeout(async () => {
				loading = true;
				error = null;
				try {
					page = songLink
						? { sections: [{ title: 'From the link', type: null, items: [{ kind: 'song', song: await getSong(songLink.id, controller.signal), video: false }] }] }
						: seed
						? {
								sections: [
									{ title: `Similar to ${seed.title}`, type: null, items: (await similar(seed.id, controller.signal, similarFrom, asNobody)).map((song) => ({ kind: 'song', song, video: false })) }
								]
							}
						: await search(q, t, controller.signal);
				} catch (e) {
					if (!controller.signal.aborted) error = e instanceof Error ? e.message : 'Search failed';
				} finally {
					if (!controller.signal.aborted) loading = false;
				}
		}, 0);
		return () => {
			clearTimeout(timer);
			controller.abort();
		};
	});

	const pageEmpty = $derived(page.sections.every((s) => s.items.length === 0));

	/** A section as shown: YouTube Music's, or one with what matches in your library. */
	type Shown = { key: string; title: string; type: SearchType | null; items: SearchItem[]; big: boolean; mine: boolean };

	const asItems = (found: Song[]): SearchItem[] => found.map((song) => ({ kind: 'song', song, video: false }));

	const shown = $derived.by((): Shown[] => {
		if (libraryOnly) {
			return [
				{ key: 'liked', title: 'Liked music', type: null, items: asItems(mine.songs), big: false, mine: true },
				...mine.sections.map((s) => ({ key: s.title, title: s.title, type: null, items: s.items, big: false, mine: true }))
			];
		}
		const theirs = page.sections.map((s) => ({ key: s.type ?? TOP_SECTION, title: s.title, type: s.type, items: s.items, big: s.type === null && !similarTo, mine: false }));
		if (!withLibrary) return theirs;
		const items = [...asItems(mine.songs), ...mine.sections.flatMap((s) => s.items)];
		// Waiting for the first results it stays out, so they don't push it around when they come.
		const section = items.length && !(loading && pageEmpty) ? [{ key: LIBRARY_SECTION, title: 'From your library', type: null, items, big: false, mine: true }] : [];
		return searchOrder.arrange([...theirs, ...section], (s) => s.key);
	});

	const empty = $derived(shown.every((s) => s.items.length === 0));
	/** Your library is still being looked in, the first time. */
	const libraryBusy = $derived(libraryOnly && !librarySearch.ready);

	function songs(items: SearchItem[]): Song[] {
		return items.flatMap((i) => (i.kind === 'song' ? [i.song] : []));
	}

	const card = (item: SearchItem, yours = false) => itemCard(item, { onArtist, onAlbum, onPlaylist: (p) => onPlaylist(p, yours), onPodcast });

	/** The playlist chips: rows with details instead of cards. */
	const playlistRows = (section: Shown) => !section.mine && type !== 'all' && (section.type === 'community_playlists' || section.type === 'featured_playlists');

	const cards = (items: SearchItem[], yours: boolean) => items.flatMap((i) => card(i, yours) ?? []);

	// A song as the top result swipes and holds like the songs in lists (Settings → Taps and swipes).
	function allowed(action: QueueAction, song: Song): boolean {
		switch (action) {
			case 'playNow':
				return room.can('play_now');
			case 'playNext':
			case 'addToQueue':
				return room.can('add_songs');
			case 'radio':
				return room.can('start_radio') && !song.podcast;
			default:
				return false;
		}
	}
	function songMenu(song: Song, element: HTMLElement, event?: MouseEvent, atPointer = false) {
		onMenu({ song, place: 'search', ...menuAt(element, event, atPointer) });
	}
	function run(action: QueueAction, song: Song, event: MouseEvent | null, element: HTMLElement | null) {
		switch (action) {
			case 'menu':
				return songMenu(song, element ?? (event!.currentTarget as HTMLElement));
			case 'playNow':
				return playNow(room, song, onToast);
			case 'playNext':
				return playNext(room, [song], quoted(song), onToast);
			case 'addToQueue':
				return addToQueue(room, [song], quoted(song), onToast);
			case 'radio':
				return startRadio(room, song, onToast);
		}
	}
	const topGestures = new RowGestures<Song>(
		() => 'list',
		allowed,
		run,
		(song, event, atPointer) => {
			event.preventDefault();
			songMenu(song, event.currentTarget as HTMLElement, event, atPointer);
		}
	);
	const topSwipe = topGestures.swipe;

	/**
	 * The top result, as one big card: a song does what Tap does in song lists, anything else opens.
	 * Every kind has [menu], the one its item has elsewhere (the song menu, or the card menu), for
	 * holding it, a right-click ([atPointer]) or its ⋮.
	 */
	function top(item: SearchItem): {
		title: string;
		subtitle: string;
		art: string | undefined;
		small?: string;
		round: boolean;
		/** A song: it can be swiped, and held, like in song lists. */
		song?: Song;
		open: (event?: MouseEvent) => void;
		prefetch?: () => void;
		menu: (event: MouseEvent, atPointer: boolean) => void;
	} {
		if (item.kind === 'song') {
			const song = item.song;
			return {
				title: song.title,
				subtitle: `${song.podcast ? 'Episode' : item.video ? 'Video' : 'Song'} • ${artistNames(song)}`,
				art: thumbUrl(song.thumbnails, 400),
				small: smallUrl(song.thumbnails, 400),
				round: false,
				song,
				// Like a tap on a song in the lists: Song menu too, and only what this room lets you do.
				open: (event?: MouseEvent) => topGestures.act('tap', song, event ?? null, (event?.currentTarget as HTMLElement | undefined) ?? null),
				menu: (event, atPointer) => onMenu({ song, place: 'search', ...menuAt(event.currentTarget as HTMLElement, event, atPointer) })
			};
		}
		const c = card(item)!;
		const kind = item.kind === 'album' ? item.album.kind : item.kind === 'artist' ? 'Artist' : item.kind === 'podcast' ? 'Podcast' : 'Playlist';
		const target = c.menu!;
		return {
			...c,
			round: !!c.round,
			subtitle: item.kind === 'artist' ? kind : `${kind} • ${c.subtitle}`,
			menu: (event, atPointer) => openCardMenu({ ...target, subtitle: target.subtitle || c.subtitle }, menuAt(event.currentTarget as HTMLElement, event, atPointer))
		};
	}
</script>

<section class="flex flex-col gap-4">
	{#if !similarTo && !link}
		<div class="-mx-1 -mt-2 -mb-1 flex gap-2 overflow-x-auto px-3 py-2 [scrollbar-width:none]" role="toolbar" aria-label="What to search for">
			{#each CHIPS.filter(([value]) => value !== LIBRARY_SECTION || youtube.account) as [value, label] (value)}
				{@const picked = libraryOnly ? value === LIBRARY_SECTION : type === value}
				<button
					class="hit shrink-0 rounded-lg px-3 py-1.5 text-sm whitespace-nowrap {picked ? 'bg-white text-black' : 'bg-raised hover:bg-line'}"
					aria-pressed={picked}
					onclick={() => (value === LIBRARY_SECTION ? onLibrary() : onType(value as SearchType))}>{label}</button
				>
			{/each}
		</div>
	{/if}

	{#if error}
		<div class="flex flex-col items-center gap-3 py-12 text-center" role="alert">
			<p class="text-muted">Couldn't search: {error}</p>
			<button class="rounded-full bg-raised px-5 py-2 text-sm font-medium hover:bg-line" onclick={() => attempt++}>Try again</button>
		</div>
	{:else if (loading && pageEmpty) || libraryBusy}
		<Skeleton />
	{:else if empty && libraryOnly}
		<p class="px-2 text-muted">{librarySearch.reading ? 'Still reading your liked songs…' : `Nothing in your library matches “${query.trim()}”.`}</p>
	{:else if empty && (query.trim() || similarTo)}
		<p class="px-2 text-muted">No results.</p>
	{/if}

	{#each shown as section, i (section.key + i)}
		{#if section.items.length}
			<!-- Dimmed while the next results (another chip, more letters) load. -->
			<div class="flex flex-col gap-1 transition-opacity {loading ? 'opacity-50' : ''}">
				<div class="flex items-center justify-between gap-2 px-2 pb-1">
					<h2 class="truncate text-xl font-bold">{section.title}</h2>
					{#if type === 'all' && !libraryOnly && (section.type || section.key === LIBRARY_SECTION) && !similarTo}
						<button class="hit shrink-0 rounded-full px-3 py-1 text-sm text-muted hover:bg-raised hover:text-white" onclick={() => (section.type ? onType(section.type) : onLibrary())}>More</button>
					{/if}
				</div>
				{#if section.big}
					{@const t = top(section.items[0])}
					<!-- Its menu, whatever it is (a song's, or an album's, artist's, … card menu): ⋮, a right-click or holding it. -->
					{@const offset = t.song ? topSwipe.offset(TOP_SECTION) : 0}
					<div class="relative mx-2 overflow-hidden rounded-lg">
						<!-- Under a song while it's swiped: what letting go does. -->
						{#if t.song && offset !== 0}
							{@const action = topGestures.actionFor(t.song, offset)}
							<div
								class="absolute inset-0 flex items-center gap-2 px-5 text-sm font-medium text-white transition-colors
									{offset > 0 ? 'justify-start' : 'justify-end'} {topSwipe.far(TOP_SECTION) ? 'bg-good' : 'bg-line'}"
							>
								<Icon name={ACTION_ICONS[action]} size={22} />
								{ACTION_NAMES[action]}
							</div>
						{/if}
						<div
							class="relative touch-pan-y {offset !== 0 ? '' : 'transition-transform duration-200'}"
							style:transform="translateX({offset}px)"
							role="presentation"
							onpointerdown={(e) => topGestures.pressed(e)}
							ontouchstart={(e) => {
								t.prefetch?.();
								if (t.song) topSwipe.start(e, TOP_SECTION);
							}}
							ontouchmove={(e) => t.song && topSwipe.move(e, topGestures.canSwipe(t.song))}
							ontouchend={(e) => t.song && topGestures.swiped(t.song, e.currentTarget as HTMLElement)}
							ontouchcancel={() => topSwipe.cancel()}
						>
							<button
								class="group flex w-full items-center gap-4 rounded-lg p-4 pr-12 text-left {offset !== 0 ? 'bg-surface' : 'bg-raised hover:bg-line'}"
								onclick={(e) => t.open(e)}
								onpointerenter={t.prefetch}
								oncontextmenu={(e) => {
									if (t.song) return topGestures.held(e, t.song);
									e.preventDefault();
									t.menu(e, true);
								}}
							>
								<div class="h-20 w-20 shrink-0 overflow-hidden bg-line sm:h-24 sm:w-24 {t.round ? 'rounded-full' : 'rounded-md'}">
									{#if t.art}<Picture src={t.art} small={t.small} lazy={false} class="h-full w-full object-cover" />{/if}
								</div>
								<div class="min-w-0">
									<p class="truncate text-xl font-bold sm:text-2xl">{t.title}</p>
									<p class="truncate text-sm text-muted">{t.subtitle}</p>
								</div>
							</button>
							<button
								class="tap absolute top-1/2 right-2 -translate-y-1/2 rounded-full p-2 text-muted hover:bg-surface hover:text-white"
								aria-label="More for {t.title}"
								onclick={(e) => t.menu(e, false)}
							>
								<Icon name="more" />
							</button>
						</div>
					</div>
				{:else if playlistRows(section)}
					<PlaylistRows {room} items={section.items} {onPlaylist} />
				{:else}
					<SongList {room} songs={songs(section.items)} {onToast} {onMenu} />
					{#if cards(section.items, section.mine).length}
						<CardGrid cards={cards(section.items, section.mine)} />
					{/if}
				{/if}
			</div>
		{/if}
	{/each}

	{#if link?.kind === 'song' && link.playlist && !empty}
		{@const list = link.playlist}
		<button class="mx-2 flex items-center gap-2 self-start rounded-full bg-raised px-4 py-2 text-sm font-medium hover:bg-line" onclick={() => onPlaylist({ id: list, title: '' })}>
			<Icon name="library" size={18} /> Open the playlist it's in
		</button>
	{/if}

	{#if libraryOnly && query.trim()}
		{#if librarySearch.reading && !empty}
			<p class="px-2 text-sm text-muted">Still reading your liked songs ({librarySearch.songs.length} so far)…</p>
		{/if}
		<button class="mt-2 flex items-center gap-2 self-start rounded-full bg-raised px-4 py-2 text-sm font-medium hover:bg-line" onclick={() => onType('all')}>
			<Icon name="search" size={18} /> Search everywhere for "{query.trim()}"
		</button>
	{:else if !similarTo && query.trim() && !link}
		{#if onReorder && type === 'all' && !empty}
			<button class="mt-2 flex items-center gap-2 self-start rounded-full px-3 py-2 text-sm text-muted hover:bg-raised hover:text-white" onclick={onReorder}>
				<Icon name="tune" size={18} /> Change the order of these sections
			</button>
		{/if}
		<a
			class="mt-2 flex items-center gap-2 self-start rounded-full px-3 py-2 text-sm text-muted hover:bg-raised hover:text-white"
			href="https://music.youtube.com/search?q={encodeURIComponent(query.trim())}"
			target="_blank"
			rel="noopener"
		>
			<Icon name="open" size={18} /> Search "{query.trim()}" on YouTube Music
		</a>
	{/if}
</section>
