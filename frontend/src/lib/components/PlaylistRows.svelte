<script lang="ts">
	// Playlists as rows with their details (search's playlist chips): the whole title, who made it,
	// how many songs and views: in columns where there's room, under the title on a phone. Song counts
	// the search didn't say are read once a row is on screen (playlistCounts.svelte.ts).
	import { prefetch } from '../api';
	import { cardActions, openCardMenu, type CardTarget } from '../cardMenu.svelte';
	import { smallUrl, thumbUrl } from '../images.svelte';
	import { hideIfBroken } from '../pictures';
	import { playlistCount, readPlaylistCount } from '../playlistCounts.svelte';
	import type { SearchItem } from '../protocol.gen';
	import type { RoomConnection } from '../room.svelte';
	import { menuAt } from '../songActions';
	import Icon from './Icon.svelte';

	let { room, items, onPlaylist }: { room: RoomConnection; items: SearchItem[]; onPlaylist: (playlist: { id: string; title: string }) => void } = $props();

	/** Room for columns: by the list's own width, as the sidebar and queue take their part of the window. */
	let width = $state(0);
	const columns = $derived(width >= 720);

	type Playlist = Extract<SearchItem, { kind: 'playlist' }>;
	// YouTube Music can list the same playlist twice: show it once.
	const playlists = $derived(items.filter((p, i): p is Playlist => p.kind === 'playlist' && items.findIndex((q) => q.kind === 'playlist' && q.id === p.id) === i));
	const anyViews = $derived(playlists.some((p) => p.views));

	function songs(p: Playlist): string | null {
		const count = p.itemCount ?? playlistCount(p.id);
		return count === null ? null : `${count.toLocaleString('en')} ${count === 1 ? 'song' : 'songs'}`;
	}

	const target = (p: Playlist): CardTarget => ({ kind: 'playlist', id: p.id, title: p.title, subtitle: p.author ?? 'Playlist', art: thumbUrl(p.thumbnails, 120) });

	function menu(event: MouseEvent, p: Playlist, atPointer: boolean) {
		event.preventDefault();
		openCardMenu(target(p), menuAt(event.currentTarget as HTMLElement, event, atPointer));
	}

	/** Reads the row's song count while it's on screen, if the search didn't say it. */
	function countWhenSeen(node: HTMLElement, p: Playlist) {
		if (p.itemCount != null) return;
		let stop = () => {};
		const observer = new IntersectionObserver(([entry]) => {
			stop();
			stop = entry.isIntersecting ? readPlaylistCount(p.id) : () => {};
		});
		observer.observe(node);
		return {
			destroy() {
				observer.disconnect();
				stop();
			}
		};
	}
</script>

<div class="flex flex-col" bind:clientWidth={width}>
	{#each playlists as p (p.id)}
		{@const count = songs(p)}
		{@const art = smallUrl(p.thumbnails, 400) ?? thumbUrl(p.thumbnails, 200)}
		<div class="group relative flex min-w-0 items-center rounded-xl hover:bg-raised" use:countWhenSeen={p}>
			<button
				class="flex min-w-0 flex-1 items-center gap-4 p-2 text-left"
				onclick={() => onPlaylist({ id: p.id, title: p.title })}
				oncontextmenu={(e) => menu(e, p, true)}
				onpointerenter={() => prefetch('playlist', p.id)}
				ontouchstart={() => prefetch('playlist', p.id)}
			>
				<div class="relative grid h-16 w-16 shrink-0 place-items-center overflow-hidden rounded-md bg-raised text-muted">
					<Icon name="note" size={24} class="absolute" />
					{#if art}
						<img src={art} alt="" use:hideIfBroken loading="lazy" referrerpolicy="no-referrer" class="relative h-full w-full object-cover" />
					{/if}
				</div>
				<div class="min-w-0 flex-1">
					<p class="truncate font-medium">{p.title}</p>
					<!-- A long name gives way: the numbers stay readable. -->
					<p class="mt-0.5 flex text-sm text-muted">
						<span class="truncate">{p.author ?? 'Playlist'}</span>
						{#if !columns}<span class="shrink-0 whitespace-pre">{[count, p.views].map((d) => (d ? ` • ${d}` : '')).join('')}</span>{/if}
					</p>
				</div>
				{#if columns}
					<span class="w-24 shrink-0 text-right text-sm text-muted tabular-nums">{count ?? ''}</span>
					{#if anyViews}<span class="w-28 shrink-0 text-right text-sm text-muted tabular-nums">{p.views ?? ''}</span>{/if}
				{/if}
			</button>
			{#if room.can('play_now')}
				<!-- With a mouse, like YTM: play on the cover (touch screens hold the row for its menu). -->
				<button
					class="absolute top-2 left-2 hidden h-16 w-16 place-items-center rounded-md bg-black/50 text-white opacity-0 group-hover:opacity-100 focus-visible:opacity-100 pointer-fine:grid"
					aria-label="Play {p.title}"
					oncontextmenu={(e) => menu(e, p, true)}
					onclick={() => cardActions.play?.(target(p))}
				>
					<Icon name="play" size={32} />
				</button>
			{/if}
			<button
				class="mx-1 hidden shrink-0 rounded-full p-2 text-muted opacity-0 group-hover:opacity-100 hover:bg-line hover:text-white focus-visible:opacity-100 pointer-fine:block"
				aria-label="More for {p.title}"
				onclick={(e) => menu(e, p, false)}
			>
				<Icon name="more" size={20} />
			</button>
		</div>
	{/each}
</div>
