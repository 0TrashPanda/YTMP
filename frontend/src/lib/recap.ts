// Recap (docs/features/music/history-and-recommendations.md#recap): your history over a period,
// as full-screen cards to swipe through, like Wrapped. The server adds it up (GET
// /api/account/history/recap); this turns it into the cards, leaving out the ones with too
// little to say, the ones you switched off, and the songs and artists you hid.
import type { Recap, RecapCount, RecapSong, Song } from './protocol.gen';
import { listening } from './listening.svelte';

/** What a recap counts, as you set it (kept on your account, key `recap`). */
export interface RecapPrefs {
	kind: 'all' | 'solo' | 'party';
	/** Plays imported from Google Takeout count too. */
	imports: boolean;
	/** A skipped song counts as a play when heard at least this long (s). */
	minHeard: number;
	/** Cards switched off (by id). */
	off: string[];
	/** Song IDs and artist names left out of the recap (not out of your history). */
	hiddenSongs: string[];
	hiddenArtists: string[];
	/** The card on Home in December and January (Settings → Home). */
	homeCard: boolean;
}

export const DEFAULT_RECAP: RecapPrefs = { kind: 'all', imports: true, minHeard: 30, off: [], hiddenSongs: [], hiddenArtists: [], homeCard: true };

export function recapPrefs(saved: Partial<RecapPrefs> | undefined): RecapPrefs {
	return { ...DEFAULT_RECAP, ...(saved ?? {}) };
}

/** A period: [from, to) in ms, with its name. */
export interface Period {
	from: number;
	to: number;
	label: string;
	/** A whole calendar year (the default recap). */
	year?: number;
}

export function yearPeriod(year: number): Period {
	return { from: new Date(year, 0, 1).getTime(), to: new Date(year + 1, 0, 1).getTime(), label: String(year), year };
}

export function monthPeriod(year: number, month: number): Period {
	const from = new Date(year, month, 1);
	return { from: from.getTime(), to: new Date(year, month + 1, 1).getTime(), label: from.toLocaleDateString(undefined, { month: 'long', year: 'numeric' }) };
}

/** The default recap: this year, or last year in January (this one has barely started). */
export function defaultPeriod(now = new Date()): Period {
	return yearPeriod(now.getMonth() === 0 ? now.getFullYear() - 1 : now.getFullYear());
}

/** Home shows the recap card now: in December and January. */
export function homeCardSeason(now = new Date()): boolean {
	return now.getMonth() === 11 || now.getMonth() === 0;
}

/** Home's card needs at least this many plays in the period (less makes a thin recap). */
export const HOME_CARD_PLAYS = 50;

/** Every card there is, in order, with its name in Custom. */
export const CARDS = [
	{ id: 'intro', name: 'Start' },
	{ id: 'numbers', name: 'Minutes and months' },
	{ id: 'topSong', name: 'Top song' },
	{ id: 'topSongs', name: 'Top songs' },
	{ id: 'topArtist', name: 'Top artists' },
	{ id: 'genres', name: 'Genres' },
	{ id: 'obsession', name: 'Obsession of the year' },
	{ id: 'streak', name: 'Longest streak' },
	{ id: 'clock', name: 'Night owl or early bird' },
	{ id: 'comeback', name: 'Comeback' },
	{ id: 'first', name: 'First song' },
	{ id: 'explorer', name: 'Loyal or explorer' },
	{ id: 'compare', name: 'Compared with before' },
	{ id: 'podcasts', name: 'Podcasts' },
	{ id: 'party', name: 'Solo you and party you' },
	{ id: 'biggestParty', name: 'Your biggest party' },
	{ id: 'buddies', name: 'Listening together' },
	{ id: 'found', name: 'Found through friends' },
	{ id: 'type', name: 'Your year as one type' },
	{ id: 'outro', name: 'Summary' }
] as const;

export type CardId = (typeof CARDS)[number]['id'];

/** Party cards show only with at least this many minutes in parties. */
export const PARTY_MINUTES = 60;

/** The recap without the songs and artists you hid. */
export function withoutHidden(recap: Recap, prefs: RecapPrefs): Recap {
	const songs = new Set(prefs.hiddenSongs);
	const artists = new Set(prefs.hiddenArtists);
	if (!songs.size && !artists.size) return recap;
	const shown = (s: Song | null | undefined) => !s || (!songs.has(s.id) && !s.artists.some((a) => artists.has(a.name)));
	const keepSongs = (list: RecapSong[]) => list.filter((s) => shown(s.song));
	return {
		...recap,
		topSongs: keepSongs(recap.topSongs),
		topArtists: recap.topArtists.filter((a) => !artists.has(a.name)),
		topAlbums: recap.topAlbums.filter((a) => shown(a.song)),
		soloTop: keepSongs(recap.soloTop),
		partyTop: keepSongs(recap.partyTop),
		nightSong: recap.nightSong && shown(recap.nightSong.song) ? recap.nightSong : null,
		morningSong: recap.morningSong && shown(recap.morningSong.song) ? recap.morningSong : null,
		obsession: recap.obsession && shown(recap.obsession.song) ? recap.obsession : null,
		comeback: recap.comeback && shown(recap.comeback.song) ? recap.comeback : null,
		firstSong: shown(recap.firstSong) ? recap.firstSong : null,
		found: recap.found.filter((f) => shown(f.song)),
		buddies: recap.buddies.map((b) => (shown(b.song) ? b : { ...b, song: null }))
	};
}

/** Your history reaches back before the period: "new to you" and comparisons mean something. */
export function reachesBack(recap: Recap): boolean {
	return recap.historySince !== null && recap.historySince < recap.from;
}

/** Your year as one type, from what stands out most. */
export function yearType(recap: Recap): { name: string; why: string } {
	const total = recap.hours.reduce((a, b) => a + b, 0) || 1;
	const night = [22, 23, 0, 1, 2, 3, 4].reduce((a, h) => a + (recap.hours[h] ?? 0), 0) / total;
	const morning = [5, 6, 7, 8, 9].reduce((a, h) => a + (recap.hours[h] ?? 0), 0) / total;
	const top10 = recap.topArtists.slice(0, 10).reduce((a, x) => a + x.plays, 0) / (recap.plays || 1);
	const fresh = recap.songs ? recap.newSongs / recap.songs : 0;
	if (recap.partyMinutes > recap.soloMinutes && recap.partyMinutes >= PARTY_MINUTES) return { name: 'Party starter', why: 'You heard more music with others than on your own.' };
	if (night >= 0.3) return { name: 'Night owl', why: `${Math.round(night * 100)}% of your listening was late at night, between 10 in the evening and 5 in the morning.` };
	if (morning >= 0.35) return { name: 'Early bird', why: `${Math.round(morning * 100)}% of your listening was between 5 and 10 in the morning.` };
	if (recap.skipRate >= 0.4) return { name: 'Skipper', why: `You skipped ${Math.round(recap.skipRate * 100)}% of the songs that came on. Only the best stay.` };
	if (reachesBack(recap) && fresh >= 0.5) return { name: 'Explorer', why: `${Math.round(fresh * 100)}% of your songs were new to you.` };
	if (top10 >= 0.5) return { name: 'Loyal fan', why: `Half of what you played came from just ten artists.` };
	return { name: 'All-rounder', why: `${recap.artists.toLocaleString()} artists, and none of them took over.` };
}

/** The cards to show, in order: those with something to say and not switched off. */
export function cardsFor(recap: Recap, prefs: RecapPrefs): CardId[] {
	if (!recap.plays && !recap.podcastMinutes) return [];
	const off = new Set(prefs.off);
	const parties = recap.partyMinutes >= PARTY_MINUTES && prefs.kind !== 'solo';
	const has: Record<CardId, boolean> = {
		intro: true,
		numbers: true,
		topSong: recap.topSongs.length > 0,
		topSongs: recap.topSongs.length >= 3,
		topArtist: recap.topArtists.length > 0,
		genres: recap.topGenres.length > 0,
		obsession: !!recap.obsession,
		streak: !!recap.streak && recap.streak.days >= 3,
		clock: !!recap.nightSong || !!recap.morningSong,
		comeback: !!recap.comeback,
		first: !!recap.firstSong,
		explorer: reachesBack(recap) && recap.songs >= 10,
		compare: !!recap.lastPeriod && (recap.lastPeriod.risen.length > 0 || recap.lastPeriod.dropped.length > 0),
		podcasts: recap.podcasts.length > 0,
		party: parties && prefs.kind === 'all' && recap.soloMinutes >= PARTY_MINUTES,
		biggestParty: parties && !!recap.biggestParty,
		buddies: parties && recap.buddies.length > 0,
		found: parties && recap.found.length > 0,
		type: recap.plays >= 20,
		outro: true
	};
	return CARDS.map((c) => c.id).filter((id) => has[id] && (!off.has(id) || id === 'intro'));
}

/** Songs in common between two top lists. */
export function inCommon(a: RecapSong[], b: RecapSong[]): number {
	const ids = new Set(a.map((s) => s.song.id));
	return b.filter((s) => ids.has(s.song.id)).length;
}

/** "31 h" or "45 min". */
export function hoursOrMinutes(minutes: number): string {
	return minutes >= 120 ? `${Math.round(minutes / 60).toLocaleString()} h` : `${minutes.toLocaleString()} min`;
}

/** A day (`yyyy-MM-dd`) or ms as "14 March". */
export function dayName(day: string | number, year = false): string {
	const date = typeof day === 'number' ? new Date(day) : new Date(`${day}T12:00:00`);
	return date.toLocaleDateString(undefined, { day: 'numeric', month: 'long', ...(year ? { year: 'numeric' } : {}) });
}

/** A short text of the recap, for sharing. */
export function shareText(recap: Recap, period: Period): string {
	const lines = [`My ${period.label} in YTMP`, `${recap.minutes.toLocaleString()} minutes of music`];
	const song = recap.topSongs[0];
	if (song) lines.push(`Top song: ${song.song.title} by ${song.song.artists.map((a) => a.name).join(', ')}`);
	const artist: RecapCount | undefined = recap.topArtists[0];
	if (artist) lines.push(`Top artist: ${artist.name}`);
	if (recap.topGenres[0]) lines.push(`Top genre: ${recap.topGenres[0].name}`);
	return lines.join('\n');
}

let forHome: { key: string; recap: Promise<Recap | null> } | null = null;

/** The default recap for Home's card, asked once while the app is open (null: none to show). */
export function homeRecap(prefs: RecapPrefs): Promise<Recap | null> {
	const period = defaultPeriod();
	const key = `${period.from}|${prefs.kind}|${prefs.imports}|${prefs.minHeard}`;
	if (forHome?.key !== key) {
		forHome = {
			key,
			recap: (async () => {
				if (!listening.available) await listening.load();
				if (!listening.available) return null;
				const recap = await listening.recap(period.from, period.to, prefs.kind, prefs.imports, prefs.minHeard);
				return recap.plays >= HOME_CARD_PLAYS ? recap : null;
			})().catch(() => {
				forHome = null;
				return null;
			})
		};
	}
	return forHome.recap;
}
