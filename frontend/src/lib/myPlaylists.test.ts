import { describe, expect, it, vi } from 'vitest';

// YouTube Music can list one of your playlists twice; a server that hasn't updated passes that on.
// Save to playlist shows them by ID, and a list showing one twice stops the page ("500 Internal Error").
const stored = new Map<string, string>();
vi.stubGlobal('localStorage', {
	getItem: (key: string) => stored.get(key) ?? null,
	setItem: (key: string, value: string) => void stored.set(key, value),
	removeItem: (key: string) => void stored.delete(key)
});

const mine = { id: 'PLmine', title: 'Mine', thumbnails: [] };
vi.stubGlobal(
	'fetch',
	vi.fn(async () => new Response(JSON.stringify({ playlists: [mine, { id: 'PLother', title: 'Other', thumbnails: [] }, { ...mine }] }), { status: 200 }))
);

describe('your playlists', () => {
	it('come once each, also when the server sends one twice', async () => {
		const { getMyPlaylists } = await import('./api');
		expect((await getMyPlaylists()).map((p) => p.id)).toEqual(['PLmine', 'PLother']);
	});
});
