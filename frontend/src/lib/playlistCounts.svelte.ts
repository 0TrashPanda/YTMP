// How many songs the playlists in search results have: YouTube Music's search doesn't say it for
// community playlists, so it's read from their pages (docs/implementation/sources/ytm-module.md).
import { SvelteMap } from 'svelte/reactivity';
import { getPlaylist } from './api';

/** At a time: 20 rows take about a second, and other requests still get a turn. */
const AT_ONCE = 4;

/** The counts read so far, by playlist ID; null: being read, or it couldn't be. */
const counts = new SvelteMap<string, number | null>();
let waiting: string[] = [];
let busy = 0;

export const playlistCount = (id: string): number | null => counts.get(id) ?? null;

/** Reads the count of [id], once. Returns how to give up waiting for its turn (its row is gone). */
export function readPlaylistCount(id: string): () => void {
	if (!counts.has(id) && !waiting.includes(id)) {
		waiting.push(id);
		next();
	}
	return () => {
		waiting = waiting.filter((w) => w !== id);
	};
}

function next(): void {
	while (busy < AT_ONCE && waiting.length) {
		const id = waiting.shift()!;
		busy++;
		counts.set(id, null);
		getPlaylist(id)
			.then(
				(page) => counts.set(id, page.songCount ?? (page.more ? null : page.songs.length)),
				() => {} // Stays empty: only a detail.
			)
			.finally(() => {
				busy--;
				next();
			});
	}
}
