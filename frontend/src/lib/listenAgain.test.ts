import { describe, expect, it } from 'vitest';
import { withListenAgain, wantsListenAgain } from './listenAgain';
import type { HomePage, HomeSection, Song } from './protocol.gen';

const song = (id: string): Song => ({ id, title: id, artists: [], album: null, durationMs: 0, thumbnails: [], explicit: false, podcast: null, genre: null });
const section = (title: string, madeHere = false): HomeSection => ({ title, items: [{ kind: 'song', song: song(`${title}-song`), video: false }], strapline: null, madeHere });
const titles = (page: HomePage) => page.sections.map((s) => s.title);
const ids = (s: HomeSection) => s.items.map((i) => (i.kind === 'song' ? i.song.id : ''));

describe('Listen again from your YTMP history', () => {
	it("takes the place of the one made from YouTube Music's history", () => {
		const page = withListenAgain({ sections: [section('Listen again', true), section('Quick picks', true), section('Mixed for you')] }, [song('a'), song('b')]);
		expect(titles(page)).toEqual(['Listen again', 'Quick picks', 'Mixed for you']);
		expect(ids(page.sections[0])).toEqual(['a', 'b']);
	});

	it("leaves YouTube Music's own alone", () => {
		const page = { sections: [section('Quick picks'), section('Listen again')] };
		expect(wantsListenAgain(page)).toBe(false);
		expect(withListenAgain(page, [song('a')])).toBe(page);
	});

	it('comes first when there is none, after new episodes', () => {
		expect(titles(withListenAgain({ sections: [section('Mixed for you')] }, [song('a')]))).toEqual(['Listen again', 'Mixed for you']);
		expect(titles(withListenAgain({ sections: [section('New episodes', true), section('Mixed for you')] }, [song('a')]))).toEqual(['New episodes', 'Listen again', 'Mixed for you']);
	});

	it("keeps the module's when your history has nothing played twice", () => {
		const page = { sections: [section('Listen again', true)] };
		expect(wantsListenAgain(page)).toBe(true);
		expect(withListenAgain(page, [])).toBe(page);
	});
});
