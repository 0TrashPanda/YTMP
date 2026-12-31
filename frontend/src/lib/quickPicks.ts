// Home's *Quick picks* when YouTube Music leaves the row out (docs/features/ui/README.md). The
// module then makes one from the radio of the song you played last, so one odd song fills the whole
// row. With your YTMP history it's made here instead: the radios of your top songs in Listen again,
// taking turns. Kept for the day, so Home doesn't ask for them each time.
import type { HomePage, HomeSection, Song } from './protocol.gen';
import { read, write } from './storage';

/** YouTube Music's own name for the row (the module uses it too). */
export const QUICK_PICKS = 'Quick picks';
/** From this many radios, of songs by different artists: about 5 songs each. */
const SEEDS = 4;
/** With fewer radios, one song could take over the row again: the module's stays. */
const MIN_SEEDS = 2;
const PICKS = 20;
const PER_ARTIST = 2;
const KEPT = 'ytmp.quickPicks';

export interface KeptPicks {
	/** The day they were made (this device's time). */
	day: string;
	seeds: string[];
	songs: Song[];
}

const artist = (song: Song): string => song.artists[0]?.name.toLowerCase() ?? '';

/** The songs whose radios make the row: the first of [favourites] (Listen again's), each by another artist. */
export function pickSeeds(favourites: Song[]): Song[] {
	const artists = new Set<string>();
	return favourites
		.filter((s) => {
			// Only YouTube Music's own songs have a radio there.
			if (!s.id.startsWith('ytm:') || artists.has(artist(s))) return false;
			artists.add(artist(s));
			return true;
		})
		.slice(0, SEEDS);
}

/** [radios] taking turns, without [leaveOut] (song IDs), nothing twice and at most [PER_ARTIST] songs an artist. */
export function mixRadios(radios: Song[][], leaveOut: Set<string>): Song[] {
	const out: Song[] = [];
	const used = new Set(leaveOut);
	const ofArtist = new Map<string, number>();
	const next = radios.map(() => 0);
	for (let added = true; added && out.length < PICKS; ) {
		added = false;
		for (let r = 0; r < radios.length && out.length < PICKS; r++) {
			while (next[r] < radios[r].length) {
				const song = radios[r][next[r]++];
				const count = ofArtist.get(artist(song)) ?? 0;
				if (used.has(song.id) || count >= PER_ARTIST) continue;
				used.add(song.id);
				ofArtist.set(artist(song), count + 1);
				out.push(song);
				added = true;
				break;
			}
		}
	}
	return out;
}

/** Whether YouTube Music sent no Quick picks itself. */
export const wantsQuickPicks = (page: HomePage): boolean => !page.sections.some((s) => s.title === QUICK_PICKS && !s.madeHere);

/** [page] with [songs] as its Quick picks: in place of the module's, or after Listen again. YouTube Music's own stays. */
export function withQuickPicks(page: HomePage, songs: Song[] | undefined): HomePage {
	if (!songs?.length || !wantsQuickPicks(page)) return page;
	const row: HomeSection = { title: QUICK_PICKS, items: songs.map((song) => ({ kind: 'song', song, video: false })), strapline: null, madeHere: true };
	const sections = page.sections.filter((s) => s.title !== QUICK_PICKS);
	const was = page.sections.findIndex((s) => s.title === QUICK_PICKS);
	sections.splice(was >= 0 ? was : sections.findIndex((s) => s.title === 'Listen again') + 1, 0, row);
	return { ...page, sections };
}

/** The picks made here last (also from before today: they show until the new ones are there). */
export function keptPicks(): KeptPicks | null {
	try {
		const kept = JSON.parse(read(KEPT) ?? 'null') as KeptPicks | null;
		return Array.isArray(kept?.songs) && Array.isArray(kept.seeds) ? kept : null;
	} catch {
		return null;
	}
}

export const forgetPicks = (): void => write(KEPT, 'null');

/**
 * Today's picks from [favourites] (Listen again's songs, best first): the kept ones, or new ones
 * from [radio] when they're from another day, another account (no top song in common) or [fresh] is
 * asked for. Undefined when there's too little to make them from.
 */
export async function quickPicks(favourites: Song[], radio: (songId: string) => Promise<Song[]>, fresh = false, now = new Date()): Promise<Song[] | undefined> {
	const seeds = pickSeeds(favourites).map((s) => s.id);
	if (seeds.length < MIN_SEEDS) return undefined;
	const day = now.toDateString();
	const kept = keptPicks();
	const mine = kept?.seeds.some((id) => seeds.includes(id)) ? kept : null;
	if (mine && mine.day === day && !fresh) return mine.songs;
	const radios = (await Promise.allSettled(seeds.map(radio))).flatMap((r) => (r.status === 'fulfilled' && r.value.length ? [r.value] : []));
	// Too few answered: yesterday's are better than one song's radio.
	if (radios.length < MIN_SEEDS) return mine?.songs;
	const songs = mixRadios(radios, new Set(favourites.map((s) => s.id)));
	write(KEPT, JSON.stringify({ day, seeds, songs } satisfies KeptPicks));
	return songs;
}
