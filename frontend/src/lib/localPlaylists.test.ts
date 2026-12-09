import { describe, expect, it } from 'vitest';
import { withMissing } from './local.svelte';
import type { Song } from './protocol.gen';

const song = (id: string) => ({ id, title: id, artists: [], durationMs: 0, thumbnails: [] }) as unknown as Song;

describe('withMissing', () => {
	it('puts the songs not on this device back in their places, marked away', () => {
		const { songs, away } = withMissing([song('a'), song('c'), song('e')], [song('b'), song('d'), song('f')], [1, 3, 5]);
		expect(songs.map((s) => s.id)).toEqual(['a', 'b', 'c', 'd', 'e', 'f']);
		expect(away).toEqual([false, true, false, true, false, true]);
	});

	it('handles a playlist with none here, or all here', () => {
		expect(withMissing([], [song('x'), song('y')], [0, 1]).away).toEqual([true, true]);
		expect(withMissing([song('a'), song('b')], [], []).away).toEqual([false, false]);
		expect(withMissing([song('b')], [song('a')], [0]).songs.map((s) => s.id)).toEqual(['a', 'b']);
	});
});
