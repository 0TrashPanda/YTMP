import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

const MIX = 'RDTMAK5uy_nilrsVWxrKskY0ZUpVZ3zpB0u4LwWTVJ4';

/** The host's answers: [opens] says which addresses have the playlist; the rest are 404. */
describe('openPlaylist', () => {
	let asked: string[];
	let opens: (path: string) => boolean;
	let api: typeof import('./api');

	beforeEach(async () => {
		vi.resetModules();
		asked = [];
		vi.stubGlobal('fetch', async (url: string) => {
			asked.push(url);
			return opens(url)
				? new Response(JSON.stringify({ id: 'x', songs: [] }), { status: 200, headers: { 'Content-Type': 'application/json' } })
				: new Response(JSON.stringify({ error: { code: 'not_found', message: "Couldn't find this playlist" } }), { status: 404, headers: { 'Content-Type': 'application/json' } });
		});
		api = await import('./api');
	});
	afterEach(() => vi.unstubAllGlobals());

	it('asks for a mix made for you through your sign-in at once', async () => {
		opens = (p) => p.startsWith('/api/me/');
		expect((await api.openPlaylist(MIX, () => true)).personal).toBe(true);
		expect(asked).toEqual([`/api/me/playlists/${MIX}`]);
	});

	it('still opens such a mix publicly when your sign-in cannot', async () => {
		opens = (p) => !p.startsWith('/api/me/');
		expect((await api.openPlaylist(MIX, () => true)).personal).toBe(false);
	});

	it('does not ask for your sign-in without one', async () => {
		opens = () => false;
		await expect(api.openPlaylist(MIX, () => false)).rejects.toThrow("Couldn't find");
		expect(asked).toEqual([`/api/playlists/${MIX}`]);
	});

	it('opens other playlists publicly first, then through your sign-in', async () => {
		opens = (p) => p.startsWith('/api/me/');
		expect((await api.openPlaylist('PLprivate', () => true)).personal).toBe(true);
		expect(asked).toEqual(['/api/playlists/PLprivate', '/api/me/playlists/PLprivate']);
	});
});
