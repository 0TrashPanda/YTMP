import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { HomePage, HomeSection, Song } from './protocol.gen';

const store = new Map<string, string>();
vi.mock('./storage', () => ({ read: (k: string) => store.get(k) ?? null, write: (k: string, v: string) => void store.set(k, v) }));
const { mixRadios, pickSeeds, quickPicks, withQuickPicks } = await import('./quickPicks');

const song = (id: string, artist = id): Song => ({ id: `ytm:${id}`, title: id, artists: [{ id: null, name: artist }], album: null, durationMs: 0, thumbnails: [], explicit: false, podcast: null, genre: null });
const section = (title: string, madeHere = false): HomeSection => ({ title, items: [{ kind: 'song', song: song(`${title}-song`), video: false }], strapline: null, madeHere });
const titles = (songs: Song[] | undefined) => songs?.map((s) => s.title);
const favourites = [song('a', 'A'), song('a2', 'A'), song('b', 'B'), song('c', 'C'), song('d', 'D'), song('e', 'E')];
const today = new Date(2026, 11, 31, 12);

beforeEach(() => store.clear());

describe('Quick picks from your favourites', () => {
	it('starts from the top songs of four different artists, only ones YouTube Music has', () => {
		expect(titles(pickSeeds([{ ...song('file'), id: 'local:1' }, ...favourites]))).toEqual(['a', 'b', 'c', 'd']);
	});

	it('takes turns, without repeats, what you know already or a third song by an artist', () => {
		const radios = [
			[song('a'), song('x1', 'X'), song('x2', 'X'), song('x3', 'X'), song('last')],
			[song('x1', 'X'), song('y')]
		];
		expect(titles(mixRadios(radios, new Set(['ytm:a'])))).toEqual(['x1', 'y', 'x2', 'last']);
	});

	it("asks once a day, or when you ask, and shows yesterday's when YouTube Music doesn't answer", async () => {
		const radio = vi.fn(async (id: string) => [song(`${id}-1`), song(`${id}-2`)]);
		const first = await quickPicks(favourites, radio, false, today);
		expect(first).toHaveLength(8);
		expect(await quickPicks(favourites, radio, false, today)).toEqual(first);
		expect(radio).toHaveBeenCalledTimes(4);
		await quickPicks(favourites, radio, true, today);
		expect(radio).toHaveBeenCalledTimes(8);
		const down = vi.fn(() => Promise.reject(new Error('down')));
		expect(await quickPicks(favourites, down, false, new Date(2027, 0, 1))).toEqual(first);
		// Another account's: not theirs to see.
		expect(await quickPicks([song('p'), song('q')], down, false, today)).toBeUndefined();
	});

	it('needs more than one song to go by', async () => {
		const radio = vi.fn(async () => [song('x')]);
		expect(await quickPicks([song('a', 'A'), song('a2', 'A')], radio)).toBeUndefined();
		expect(radio).not.toHaveBeenCalled();
	});

	it("takes the place of the module's row, not of YouTube Music's own", () => {
		const names = (p: HomePage) => p.sections.map((s) => s.title);
		const made = { sections: [section('Listen again'), section('Quick picks', true), section('Mixed for you')] };
		const page = withQuickPicks(made, [song('x')]);
		expect(names(page)).toEqual(['Listen again', 'Quick picks', 'Mixed for you']);
		expect(page.sections[1].items).toHaveLength(1);
		expect(page.sections[1].items[0]).toMatchObject({ song: { title: 'x' } });
		expect(names(withQuickPicks({ sections: [section('Listen again'), section('Mixed for you')] }, [song('x')]))).toEqual(['Listen again', 'Quick picks', 'Mixed for you']);
		const own = { sections: [section('Quick picks')] };
		expect(withQuickPicks(own, [song('x')])).toBe(own);
		expect(withQuickPicks(made, undefined)).toBe(made);
	});
});
