import { describe, expect, it } from 'vitest';
import { libraryChanged, libraryChanges, playlistDeleted, withoutDeleted } from './libraryChanges.svelte';
import type { HomePage, SearchItem } from './protocol.gen';

const playlist = (id: string) => ({ kind: 'playlist', id, title: id, author: null, itemCount: null, thumbnails: [] }) as unknown as SearchItem;
const podcast = (id: string) => ({ kind: 'podcast', id, title: id, author: null, thumbnails: [] }) as unknown as SearchItem;
const library = (): HomePage => ({
	sections: [
		{ title: 'Playlists', items: [playlist('LM'), playlist('PLone'), playlist('PLtwo')], strapline: null, madeHere: false },
		{ title: 'Podcasts', items: [podcast('PLone')], strapline: null, madeHere: false }
	]
});
const ids = (page: HomePage) => page.sections.map((s) => s.items.map((i) => (i as { id: string }).id));

describe('library changes', () => {
	it('leaves a deleted playlist out, also when YouTube Music still lists it', () => {
		const now = 1_000_000;
		const page = library();
		expect(withoutDeleted(page, now)).toBe(page);
		playlistDeleted('VLPLone', now);
		// Only the playlist: a podcast with the same id stays.
		expect(ids(withoutDeleted(page, now + 60_000))).toEqual([['LM', 'PLtwo'], ['PLone']]);
		// After a while YouTube Music has caught up: nothing is left out anymore.
		expect(withoutDeleted(page, now + 31 * 60_000)).toBe(page);
	});

	it('counts changes', () => {
		const before = libraryChanges.count;
		libraryChanged();
		expect(libraryChanges.count).toBe(before + 1);
	});
});
