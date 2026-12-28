import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Song } from './protocol.gen';

vi.stubGlobal('localStorage', { getItem: () => null, setItem: () => {}, removeItem: () => {} });

const song = { id: 'ytm:abc', title: 'the cure', artists: [], durationMs: 298_000, thumbnails: [] } as unknown as Song;

/** The app's host: [knows] where the audio player gets songs (older apps' hosts don't). */
async function open(platform: 'linux' | 'windows', knows = true) {
	const asked: string[] = [];
	vi.stubGlobal('window', { YtmpDesktop: { version: '1', platform, host: 'ytmphost://localhost' } });
	vi.stubGlobal('fetch', async (url: string) => {
		asked.push(url);
		const answers: Record<string, unknown> = {
			'/api/desktop/music': { music: false, folders: [], songs: 0, scanning: false, libraryId: 'dev-1' },
			'/api/cache': { maxBytes: 1024 ** 3, songs: 1, bytes: 1 },
			'/api/desktop/audio-address': knows ? { base: 'http://127.0.0.1:5000/api/audio/', key: 'k1' } : undefined
		};
		const answer = answers[url.replace('ytmphost://localhost', '')];
		return new Response(JSON.stringify(answer ?? {}), { status: answer ? 200 : 404 });
	});
	const m = await import('./computer.svelte');
	await m.loadComputer();
	return { m, asked };
}

beforeEach(() => vi.resetModules());

describe('songs from this computer', () => {
	it('on Linux come from the host itself: its audio player can’t load ytmphost://', async () => {
		const { m } = await open('linux');
		expect(m.computerAudio(song)).toBe('http://127.0.0.1:5000/api/audio/ytm%3Aabc?key=k1');
	});

	it('on Linux with an older app play the usual way, at once', async () => {
		const { m } = await open('linux', false);
		expect(m.computer.status).not.toBeNull();
		expect(m.computerAudio(song)).toBeNull();
	});

	it('on Windows go through the app', async () => {
		const { m, asked } = await open('windows');
		expect(m.computerAudio(song)).toBe('ytmphost://localhost/api/audio/ytm%3Aabc');
		expect(asked.some((url) => url.includes('audio-address'))).toBe(false);
	});

	it('are fetched ahead through the app (an https page may not fetch from the host itself)', async () => {
		const { m, asked } = await open('linux');
		await m.fetchAhead(song);
		expect(asked.at(-1)).toBe('ytmphost://localhost/api/audio/ytm%3Aabc');
	});
});
