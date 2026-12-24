import { describe, expect, it } from 'vitest';
import { cardsFor, defaultPeriod, DEFAULT_RECAP, homeCardSeason, inCommon, recapPrefs, withoutHidden, yearType } from './recap';
import type { Recap, RecapSong, Song } from './protocol.gen';

const song = (id: string, artist = 'A'): Song => ({ id, title: id, artists: [{ id: null, name: artist }], album: null, durationMs: 180_000, thumbnails: [], explicit: false, podcast: null, genre: null });
const rs = (id: string, artist = 'A'): RecapSong => ({ song: song(id, artist), plays: 5, minutes: 15 });

function recap(over: Partial<Recap> = {}): Recap {
	return {
		from: Date.UTC(2026, 0, 1), to: Date.UTC(2027, 0, 1), historySince: Date.UTC(2026, 2, 1),
		minutes: 600, podcastMinutes: 0, plays: 200, songs: 50, artists: 20, newSongs: 50, newArtists: 20, skipRate: 0.1, days: 40,
		topSongs: [rs('a'), rs('b', 'B'), rs('c')], topArtists: [{ name: 'A', plays: 150, minutes: 400, song: song('a'), id: null }, { name: 'B', plays: 50, minutes: 100, song: song('b', 'B'), id: null }],
		topAlbums: [], topGenres: [], podcasts: [], months: [], hours: Array(24).fill(10),
		obsession: null, streak: null, nightSong: null, morningSong: null, comeback: null, firstSong: song('a'), firstSongAt: Date.UTC(2026, 2, 1),
		numberOneSince: null, lastPeriod: null, soloMinutes: 600, partyMinutes: 0, soloTop: [], partyTop: [], biggestParty: null, buddies: [], found: [],
		...over
	};
}

describe('recap cards', () => {
	it('leaves out cards with nothing to say, party cards without parties, and ones switched off', () => {
		const cards = cardsFor(recap(), DEFAULT_RECAP);
		expect(cards).toEqual(['intro', 'numbers', 'topSong', 'topSongs', 'topArtist', 'first', 'type', 'outro']);
		// History started in the period: no "new to you".
		expect(cards).not.toContain('explorer');
		expect(cardsFor(recap({ historySince: Date.UTC(2024, 0, 1) }), DEFAULT_RECAP)).toContain('explorer');
		expect(cardsFor(recap(), { ...DEFAULT_RECAP, off: ['topSongs', 'intro'] })).toContain('intro');
		expect(cardsFor(recap(), { ...DEFAULT_RECAP, off: ['topSongs'] })).not.toContain('topSongs');
	});

	it('shows party cards after an hour of parties', () => {
		const party = { roomName: 'Party', start: 0, end: 3_600_000, minutes: 60, people: 2, songs: [song('x')] };
		const r = recap({ partyMinutes: 90, biggestParty: party, buddies: [{ name: 'Sam', accountId: null, minutes: 90, song: null, artist: null }] });
		expect(cardsFor(r, DEFAULT_RECAP)).toEqual(expect.arrayContaining(['party', 'biggestParty', 'buddies']));
		expect(cardsFor({ ...r, partyMinutes: 30 }, DEFAULT_RECAP)).not.toContain('biggestParty');
		expect(cardsFor(r, { ...DEFAULT_RECAP, kind: 'solo' })).not.toContain('biggestParty');
	});

	it('has no cards for an empty period', () => {
		expect(cardsFor(recap({ plays: 0, minutes: 0 }), DEFAULT_RECAP)).toEqual([]);
	});

	it('leaves out hidden songs and artists', () => {
		const r = withoutHidden(recap(), { ...DEFAULT_RECAP, hiddenSongs: ['a'], hiddenArtists: ['B'] });
		expect(r.topSongs.map((s) => s.song.id)).toEqual(['c']);
		expect(r.topArtists.map((a) => a.name)).toEqual(['A']);
		expect(r.firstSong).toBeNull();
	});

	it('names your year', () => {
		expect(yearType(recap()).name).toBe('Loyal fan');
		const night = Array(24).fill(0);
		night[1] = 100;
		expect(yearType(recap({ hours: night })).name).toBe('Night owl');
		expect(yearType(recap({ skipRate: 0.5 })).name).toBe('Skipper');
		expect(yearType(recap({ partyMinutes: 900 })).name).toBe('Party starter');
	});

	it('picks last year in January, else this year', () => {
		expect(defaultPeriod(new Date(2027, 0, 10)).label).toBe('2026');
		expect(defaultPeriod(new Date(2026, 11, 24)).label).toBe('2026');
	});

	it('shows the Home card in December and January only', () => {
		expect(homeCardSeason(new Date(2026, 11, 24))).toBe(true);
		expect(homeCardSeason(new Date(2027, 0, 20))).toBe(true);
		expect(homeCardSeason(new Date(2027, 1, 1))).toBe(false);
	});

	it('fills in missing preferences and counts songs in common', () => {
		expect(recapPrefs({ kind: 'solo' })).toEqual({ ...DEFAULT_RECAP, kind: 'solo' });
		expect(inCommon([rs('a'), rs('b')], [rs('b'), rs('c')])).toBe(1);
	});
});
