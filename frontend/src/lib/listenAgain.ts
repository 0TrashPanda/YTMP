// Home's *Listen again* from your YTMP listening history (docs/features/ui/README.md): when
// YouTube Music's Home leaves the row out, the module makes one from your YouTube Music history.
// That history lists a song you replay only once (it moves to the top), so it can't tell what you
// play most; your YTMP history has every play. Its row goes in the module's place.
import type { HomePage, HomeSection, Song } from './protocol.gen';

/** YouTube Music's own name for the row (the module uses it too). */
export const LISTEN_AGAIN = 'Listen again';
/** The row YouTube Music shows first for podcast listeners: Listen again goes after it, like the module puts it. */
const NEW_EPISODES = 'New episodes';

/**
 * [page] with [songs] (your most played lately, from your YTMP history) as its Listen again:
 * in place of the one the module made, or where it would have been. YouTube Music's own Listen
 * again stays; without songs, so does the module's.
 */
export function withListenAgain(page: HomePage, songs: Song[]): HomePage {
	if (!songs.length) return page;
	const at = page.sections.findIndex((s) => s.title === LISTEN_AGAIN);
	if (at >= 0 && !page.sections[at].madeHere) return page;
	const row: HomeSection = { title: LISTEN_AGAIN, items: songs.map((song) => ({ kind: 'song', song, video: false })), strapline: null, madeHere: true };
	const sections = [...page.sections];
	if (at >= 0) sections[at] = row;
	else sections.splice(sections[0]?.title === NEW_EPISODES ? 1 : 0, 0, row);
	return { ...page, sections };
}

/** Whether [page] needs your YTMP history for its Listen again (YouTube Music didn't send one). */
export const wantsListenAgain = (page: HomePage): boolean => !page.sections.some((s) => s.title === LISTEN_AGAIN && !s.madeHere);
