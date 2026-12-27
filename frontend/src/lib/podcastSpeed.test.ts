import { beforeEach, describe, expect, it, vi } from 'vitest';

// The account, as reached through listening.svelte.ts: a PUT merges keys, null removes one.
let account: Record<string, unknown> = {};
vi.mock('./listening.svelte', () => ({
	listening: {
		available: true,
		load: async () => {},
		call: async (_path: string, method = 'GET', body?: Record<string, unknown>) => {
			if (method === 'GET') return structuredClone(account);
			account = Object.fromEntries(Object.entries({ ...account, ...body }).filter(([, v]) => v !== null));
			return account;
		}
	}
}));

const stored = new Map<string, string>();
vi.stubGlobal('localStorage', {
	getItem: (key: string) => stored.get(key) ?? null,
	setItem: (key: string, value: string) => void stored.set(key, value),
	removeItem: (key: string) => void stored.delete(key)
});

beforeEach(() => {
	vi.resetModules();
	vi.useFakeTimers();
	stored.clear();
	account = {};
});

const start = async () => {
	const settings = await import('./settings.svelte');
	await settings.load();
	await vi.advanceTimersByTimeAsync(1000);
	return import('./podcastSpeed');
};

const episode = (show: string, itemId: string) => ({ itemId, song: { id: itemId, podcast: { id: show, name: show } } });

function fakeRoom(item: ReturnType<typeof episode>, speed = 1) {
	const sent: unknown[] = [];
	return {
		sent,
		state: { nowPlaying: { item }, playback: { speed } },
		can: () => true,
		run: async (command: unknown) => void sent.push(command)
	};
}

describe('speed per show', () => {
	it('keeps nothing while the setting is off', async () => {
		const { rememberShowSpeed, showSpeed } = await start();
		const song = episode('show1', 'a').song as never;
		rememberShowSpeed(song, 1.5);
		expect(showSpeed(song)).toBeUndefined();
	});

	it('an episode of a show plays at the speed picked for it, once per episode', async () => {
		const { settings } = await import('./settings.svelte');
		const { rememberShowSpeed, applyShowSpeed } = await start();
		settings.podcastSpeedPerShow.set(true);
		rememberShowSpeed(episode('show1', 'a').song as never, 1.5);
		const room = fakeRoom(episode('show1', 'b'));
		const last = applyShowSpeed(room as never, null);
		expect(room.sent).toEqual([{ kind: 'SetSpeed', speed: 1.5 }]);
		applyShowSpeed(room as never, last);
		expect(room.sent).toHaveLength(1);
		const other = fakeRoom(episode('show2', 'c'));
		applyShowSpeed(other as never, last);
		expect(other.sent).toEqual([]);
	});
});

describe('how long messages stay', () => {
	it('scales every message by the setting (6 seconds is as before)', async () => {
		const { settings, messageMs } = await import('./settings.svelte');
		await start();
		expect(messageMs(3000)).toBe(3000);
		settings.messageSeconds.set(12);
		expect(messageMs(3000)).toBe(6000);
		expect(messageMs(8000)).toBe(16000);
	});
});
