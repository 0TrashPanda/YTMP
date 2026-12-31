// Home's *Listen again* from your YTMP listening history (docs/features/ui/README.md). YouTube
// Music's own row can be very short (seen: 3 cards, for an account with hundreds of plays in its
// history): yours fills it up. When its Home leaves the row out, the module makes one from your
// YouTube Music history. That history lists a song you replay only once (it moves to the top), so
// it can't tell what you play most; your YTMP history has every play. Its row goes in the module's place.
import type { HomePage, HomeSection, Song } from './protocol.gen';

/** YouTube Music's own name for the row (the module uses it too). */
export const LISTEN_AGAIN = 'Listen again';
/** The row YouTube Music shows first for podcast listeners: Listen again goes after it, like the module puts it. */
const NEW_EPISODES = 'New episodes';

/** YouTube Music's own row is filled up to this many. */
const FULL = 20;

/**
 * [page] with [songs] (your most played lately, from your YTMP history) in its Listen again:
 * after YouTube Music's own cards when there are fewer than [FULL], in place of the row the module
 * made, or where it would have been. Without songs, the page stays as it is.
 */
export function withListenAgain(page: HomePage, songs: Song[]): HomePage {
	if (!songs.length || !wantsListenAgain(page)) return page;
	const items: HomeSection['items'] = songs.map((song) => ({ kind: 'song', song, video: false }));
	const sections = [...page.sections];
	const at = sections.findIndex((s) => s.title === LISTEN_AGAIN);
	const own = at >= 0 && !sections[at].madeHere ? sections[at] : null;
	if (own) {
		const there = new Set(own.items.flatMap((i) => (i.kind === 'song' ? [i.song.id] : [])));
		const more = items.filter((i) => i.kind === 'song' && !there.has(i.song.id));
		sections[at] = { ...own, items: [...own.items, ...more].slice(0, FULL) };
		return { ...page, sections };
	}
	const row: HomeSection = { title: LISTEN_AGAIN, items, strapline: null, madeHere: true };
	if (at >= 0) sections[at] = row;
	else sections.splice(sections[0]?.title === NEW_EPISODES ? 1 : 0, 0, row);
	return { ...page, sections };
}

/** Whether [page] needs your YTMP history for its Listen again: YouTube Music sent none, or a short one. */
export const wantsListenAgain = (page: HomePage): boolean => !page.sections.some((s) => s.title === LISTEN_AGAIN && !s.madeHere && s.items.length >= FULL);
