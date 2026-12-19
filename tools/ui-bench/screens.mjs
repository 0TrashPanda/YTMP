// The screens the bench looks at, and how to get there. [main]: its controls are counted.
import { openNext, openPlayer, openSearch, results } from './tasks.mjs';

const TO = { role: /button|tab|link/ };

export const SCREENS = {
	home: { main: true },
	player: { go: openPlayer, main: true },
	next: { go: openNext, main: true },
	lyrics: { go: async (h) => (await openPlayer(h), await h.tap(/^(open |show )?lyrics/i)) },
	related: { go: async (h) => (await openPlayer(h), await h.tap(/^(show )?related/i)) },
	suggestions: { go: async (h) => (await openSearch(h), await h.type('blue h')) },
	results: { go: results, main: true },
	menu: { go: async (h) => (await results(h), await h.hold(await h.find(/^Saffron/))), main: true },
	library: { go: (h) => h.tap(/^library$/i, TO) },
	playlist: { go: async (h) => (await h.tap(/^library$/i, TO), await h.tap(/^Road trip/, { last: h.phone })) },
	album: { go: async (h) => (await openPlayer(h), await h.tap(/^(go to (the )?album.*|Tidewater)$/i)) },
	outputs: { go: async (h) => (await openPlayer(h), await h.tap(/^play(ing)? on\b/i, { role: 'button' })) },
	save: {
		go: async (h) => {
			await openPlayer(h);
			const button = await h.find(/^save( to playlist)?$/i);
			if (button) return h.tap(button);
			await h.tap(/^more for paper/i);
			await h.tap(/^save to playlist/i);
		}
	},
	avatar: { go: (h) => h.tap(/account and settings/i) },
	party: { path: '/room/PARTY' },
	invite: { path: '/room/PARTY', go: (h) => h.tap(/PARTY|^(share|invite)/i, { role: 'button' }) },
	'guest-next': { path: '/room/GUEST', go: openNext },
	'empty-home': { path: '/room/EMPTY' },
	'long-next': { path: '/room/LONGQ', go: openNext },
	'loading-home': { mode: 'slow' },
	'error-home': { mode: 'error' },
	rooms: { path: '/' }
};
