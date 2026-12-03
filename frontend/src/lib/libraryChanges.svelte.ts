// Your library changed in the app (a playlist made, renamed or deleted): what shows it (the
// Library page, the sidebar, library search) loads it again, and a deleted playlist stays away.
import type { HomePage } from './protocol.gen';

/** Goes up with every change: read it in an effect to load the library again. */
export const libraryChanges = $state({ count: 0 });

/**
 * Playlists deleted here, and when. YouTube Music can still list a playlist for a while after
 * it's deleted, so they're left out of what it says for [GONE_MS].
 */
const gone = new Map<string, number>();
const GONE_MS = 30 * 60_000;

const bare = (id: string) => (id.startsWith('VL') ? id.slice(2) : id);

export function libraryChanged(): void {
	libraryChanges.count++;
}

export function playlistDeleted(id: string, now = Date.now()): void {
	gone.set(bare(id), now);
}

/** [page] without the playlists deleted here lately (the same page when there are none). */
export function withoutDeleted<T extends HomePage>(page: T, now = Date.now()): T {
	for (const [id, at] of gone) if (now - at > GONE_MS) gone.delete(id);
	if (!gone.size) return page;
	const left = (item: HomePage['sections'][number]['items'][number]) => item.kind !== 'playlist' || !gone.has(bare(item.id));
	if (page.sections.every((s) => s.items.every(left))) return page;
	return { ...page, sections: page.sections.map((s) => ({ ...s, items: s.items.filter(left) })) };
}
