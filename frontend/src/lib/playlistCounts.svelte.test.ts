import { beforeEach, describe, expect, it, vi } from 'vitest';

const answers = new Map<string, { resolve: (page: unknown) => void; reject: (e: Error) => void }>();
const getPlaylist = vi.fn((id: string) => new Promise((resolve, reject) => answers.set(id, { resolve, reject })));
vi.mock('./api', () => ({ getPlaylist }));

const settle = () => new Promise((r) => setTimeout(r, 0));

describe('song counts of playlists in search', () => {
	let c: typeof import('./playlistCounts.svelte');
	beforeEach(async () => {
		vi.resetModules();
		getPlaylist.mockClear();
		answers.clear();
		c = await import('./playlistCounts.svelte');
	});

	it('reads four at a time, each once', async () => {
		for (const id of ['a', 'b', 'c', 'd', 'e', 'a', 'e']) c.readPlaylistCount(id);
		expect(getPlaylist.mock.calls.map(([id]) => id)).toEqual(['a', 'b', 'c', 'd']);
		answers.get('a')!.resolve({ songCount: 56, more: null, songs: [] });
		await settle();
		expect(c.playlistCount('a')).toBe(56);
		expect(getPlaylist.mock.calls.map(([id]) => id)).toEqual(['a', 'b', 'c', 'd', 'e']);
	});

	it('counts the songs when the page has no count, unless there are more', async () => {
		c.readPlaylistCount('a');
		c.readPlaylistCount('b');
		answers.get('a')!.resolve({ songCount: null, more: null, songs: [1, 2] });
		answers.get('b')!.resolve({ songCount: null, more: 'NEXT', songs: [1, 2] });
		await settle();
		expect([c.playlistCount('a'), c.playlistCount('b')]).toEqual([2, null]);
	});

	it('goes on after a failure, and skips rows that are gone', async () => {
		const stops = ['a', 'b', 'c', 'd', 'e', 'f'].map((id) => c.readPlaylistCount(id));
		stops[4]();
		answers.get('a')!.reject(new Error('private'));
		await settle();
		expect(c.playlistCount('a')).toBeNull();
		expect(getPlaylist.mock.calls.map(([id]) => id)).toEqual(['a', 'b', 'c', 'd', 'f']);
	});
});
