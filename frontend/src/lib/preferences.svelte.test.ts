import { beforeEach, describe, expect, it, vi } from 'vitest';

// The account, as reached through listening.svelte.ts: a PUT merges keys, null removes one.
let account: Record<string, unknown> = {};
const puts: Record<string, unknown>[] = [];
vi.mock('./listening.svelte', () => ({
	listening: {
		available: true,
		load: async () => {},
		call: async (_path: string, method = 'GET', body?: Record<string, unknown>) => {
			if (method === 'GET') return structuredClone(account);
			puts.push(body!);
			account = Object.fromEntries(Object.entries({ ...account, ...body }).filter(([, v]) => v !== null));
			return account;
		}
	}
}));

// This browser's storage, and a page that can go to the background.
const stored = new Map<string, string>();
vi.stubGlobal('localStorage', {
	getItem: (key: string) => stored.get(key) ?? null,
	setItem: (key: string, value: string) => void stored.set(key, value),
	removeItem: (key: string) => void stored.delete(key)
});
let page: EventTarget & { visibilityState: string };

beforeEach(() => {
	vi.resetModules();
	page = Object.assign(new EventTarget(), { visibilityState: 'visible' });
	vi.stubGlobal('document', page);
	vi.stubGlobal('window', new EventTarget());
	stored.clear();
	account = {};
	puts.length = 0;
});

describe('preferences', () => {
	it("takes the account's, and puts up what only this browser has", async () => {
		account = { songMenu: { items: ['radio'] } };
		const { preferences } = await import('./preferences.svelte');
		preferences.set('soloHidden', ['karaoke']);
		expect(puts).toEqual([]);
		await preferences.load();
		expect(preferences.onAccount).toBe(true);
		expect(preferences.get('songMenu')).toEqual({ items: ['radio'] });
		expect(account).toEqual({ songMenu: { items: ['radio'] }, soloHidden: ['karaoke'] });
	});

	it('sends a few changes in a row once, only the keys that changed', async () => {
		vi.useFakeTimers();
		const { preferences } = await import('./preferences.svelte');
		await preferences.load();
		preferences.set('songMenu', { items: ['a'] });
		preferences.set('songMenu', { items: ['b'] });
		preferences.set('other', undefined);
		await vi.advanceTimersByTimeAsync(1000);
		expect(puts).toEqual([{ songMenu: { items: ['b'] }, other: null }]);
		vi.useRealTimers();
	});

	it('a change not on the account yet survives closing the app (it went back to the old value)', async () => {
		vi.useFakeTimers();
		account = { dislikeButton: 'dim' };
		let { preferences } = await import('./preferences.svelte');
		await preferences.load();
		expect(preferences.get('dislikeButton')).toBe('dim');
		// Back to the default ("hidden") removes the key; the app closes before it goes up.
		preferences.set('dislikeButton', undefined);
		vi.resetModules();
		({ preferences } = await import('./preferences.svelte'));
		await preferences.load();
		expect(preferences.get('dislikeButton')).toBeUndefined();
		expect(account).toEqual({});
		vi.useRealTimers();
	});

	it('goes up at once when the app goes to the background', async () => {
		vi.useFakeTimers();
		const { preferences } = await import('./preferences.svelte');
		await preferences.load();
		preferences.set('songMenu', { items: ['a'] });
		page.visibilityState = 'hidden';
		page.dispatchEvent(new Event('visibilitychange'));
		await vi.advanceTimersByTimeAsync(0);
		expect(puts).toEqual([{ songMenu: { items: ['a'] } }]);
		vi.useRealTimers();
	});

	it("another device's old copy doesn't put a setting back that was set back to its default", async () => {
		// The laptop saw "dim" on the account earlier and keeps it in its browser.
		account = { dislikeButton: 'dim' };
		let { preferences } = await import('./preferences.svelte');
		await preferences.load();
		// Meanwhile the phone picks Hidden (the default): the key goes from the account.
		account = {};
		// The laptop opens the app again.
		vi.resetModules();
		({ preferences } = await import('./preferences.svelte'));
		await preferences.load();
		expect(preferences.get('dislikeButton')).toBeUndefined();
		expect(account).toEqual({});
	});
});
