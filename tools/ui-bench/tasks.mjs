// What people come to do. Every task has a goal, checked in the room or on the screen, and the
// ways that could reach it: by what a control is called, not where it is, so a new design that
// keeps the names keeps the way. A way whose controls aren't there doesn't count. The fewest
// steps that reach the goal is the task's number. Ways that don't exist today are in here too
// (a play button on a song's row, say), so a design that adds one is counted for it.
import { Miss } from './page.mjs';
import { QUERY, TARGET, lyrics, songs } from './data.mjs';

const now = (h) => h.room.state?.nowPlaying?.item.song.id;
const queue = (h) => h.room.state?.queue.map((i) => i.song.title) ?? [];

/** Whether [text] can be read on the screen now. */
export const sees = (h, text) =>
	h.page.evaluate((text) => {
		const walk = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
		for (let n; (n = walk.nextNode()); ) {
			if (!n.data.includes(text)) continue;
			const range = document.createRange();
			range.selectNodeContents(n);
			const b = range.getBoundingClientRect();
			const x = b.x + Math.min(b.width, 60) / 2;
			const y = b.y + b.height / 2;
			if (b.width < 4 || x < 0 || y < 0 || x > innerWidth || y > innerHeight) continue;
			const at = document.elementFromPoint(x, y);
			if (at && (at.contains(n.parentElement) || n.parentElement.contains(at))) return true;
		}
		return false;
	}, text);

const NEXT = songs[1].title;
const row = new RegExp(`^${TARGET.title} ${TARGET.artists[0].name}`);
const ANY = /button|link|tab|menuitem/;
const ITEM = /menuitem|button/;

export async function openSearch(h) {
	// The field when it's in view (today it's called after the microphone in it), else what opens it.
	const field = await h.find(/^search(?! (playlists|your))|^recognize a song$/i, { role: /combobox|searchbox/ });
	await (field ? h.tap(field) : h.tap(/^search/i, { role: ANY }));
}
export async function results(h) {
	await openSearch(h);
	await h.type(QUERY);
	if (!(await h.find(row))) await h.key('Enter');
}
async function theRow(h, name = row) {
	const found = await h.find(name);
	if (!found) throw new Miss(name);
	return found;
}
export async function openPlayer(h) {
	if (await h.find(/^close the player$/i)) return;
	const button = await h.find(/^open the player/i);
	if (button) return h.tap(button);
	const bar = h.page.locator('[data-opens-player]:visible').first();
	if (!(await bar.count())) throw new Miss('mini player');
	await h.tap((await h.find(new RegExp(`^${songs[0].title}`), { within: bar })) ?? bar);
}
/** Up next, whichever way is there: in view already, one press away, or through the player. */
export async function openNext(h) {
	for (const open of [null, openPlayer]) {
		if (open) await open(h);
		if ((await sees(h, NEXT)) && (await sees(h, songs[3].title))) return;
		const el = await h.find(/^(open )?(up next|the queue|queue)\b(?! options)/i, { role: ANY });
		if (el) return h.tap(el);
	}
	throw new Miss('Up next');
}
const toLibrary = async (h) => ((await sees(h, 'Road trip')) ? null : h.tap(/^library$/i, { role: ANY }));
const openPlaylist = async (h) => (await toLibrary(h), await h.tap(/^Road trip/, { last: h.phone }));

/** [name] in the menu behind the ⋮ of the song called [title]. */
const dots = (title, name, before) => async (h) => {
	await before?.(h);
	await h.tap(new RegExp(`^more for ${title}`, 'i'));
	await h.tap(name, { role: ITEM });
};
/** [name] in the menu that holding a row opens. */
const held = (name, before, what = row) => async (h) => {
	await before?.(h);
	await h.hold(await theRow(h, what));
	await h.tap(name, { role: ITEM });
};
/** A button called [name] that does it, straight away or in the player. */
const direct = (name, before) => async (h) => {
	await before?.(h);
	await h.tap(name, { role: ANY });
};

async function removeSong(h, title) {
	const button = await h.find(new RegExp(`^remove (from (the )?queue )?.*${title}`, 'i'));
	if (button) return h.tap(button);
	const item = await theRow(h, new RegExp(`^${title}`));
	if (h.phone) return h.swipe(item, -h.size[0] * 0.6, 0);
	const more = await h.find(new RegExp(`^more for ${title}`, 'i'));
	await (more ? h.tap(more) : h.hold(item));
	await h.tap(/^remove/i, { role: ITEM });
}
async function moveSong(h, title, above) {
	const handle = (await h.find(new RegExp(`^move ${title}`, 'i'))) ?? (await theRow(h, new RegExp(`^${title}`)));
	const [x, y] = await h.point(handle);
	// On a computer in the same column: the song can also be on the page beside the queue.
	const target = await h.find(new RegExp(`^${above}`), h.phone ? {} : { x });
	if (!target) throw new Miss(above);
	const to = await target.boundingBox();
	h.swipes++;
	await h.drag([x, y], [x, to.y + 4], { steps: 16, wait: 120, ms: 300 });
	await h.answered();
}

const PLAY = /^play( now)?$/i;
const SAVE = /^save( to playlist)?$/i;

export const TASKS = [
	{
		id: 'search-play',
		name: 'Search a song and play it',
		goal: (h) => now(h) === TARGET.id,
		ways: {
			tap: direct(row, results),
			button: direct(new RegExp(`^play (now )?.*${TARGET.title}`, 'i'), results),
			dots: dots(TARGET.title, PLAY, results),
			swipe: async (h) => (await results(h), await h.swipe(await theRow(h), -h.size[0] * 0.6, 0)),
			hold: held(PLAY, results)
		}
	},
	{
		id: 'search-next',
		name: 'Play a song next from search',
		goal: (h) => h.room.state?.queue[0]?.song.id === TARGET.id,
		ways: {
			button: direct(new RegExp(`^play next.*${TARGET.title}`, 'i'), results),
			dots: dots(TARGET.title, /^play next/i, results),
			swipe: async (h) => (await results(h), await h.swipe(await theRow(h), h.size[0] * 0.6, 0)),
			hold: held(/^play next/i, results)
		}
	},
	{
		id: 'search-add',
		name: 'Add a song to the queue',
		goal: (h) => queue(h).includes(TARGET.title),
		ways: {
			tap: direct(row, results),
			button: direct(new RegExp(`^(add|queue).*${TARGET.title}`, 'i'), results),
			dots: dots(TARGET.title, /^add to queue/i, results),
			hold: held(/^add to queue/i, results)
		}
	},
	{
		id: 'see-next',
		name: 'See what’s next',
		goal: (h) => sees(h, NEXT),
		ways: { look: async () => {}, player: openPlayer, next: openNext }
	},
	{
		id: 'queue-edit',
		name: 'Move a song in the queue and remove another',
		goal: (h) => queue(h).length === 7 && !queue(h).includes(songs[6].title) && queue(h).indexOf('Orbit') < queue(h).indexOf(songs[3].title),
		ways: {
			drag: async (h) => {
				await openNext(h);
				await moveSong(h, 'Orbit', songs[2].title.slice(0, 20));
				await removeSong(h, songs[6].title);
			}
		}
	},
	{
		id: 'radio',
		name: 'Start a radio from the song that plays',
		goal: (h) => h.room.commands.includes('StartRadio'),
		ways: {
			button: direct(/^start radio/i),
			player: direct(/^start radio/i, openPlayer),
			dots: dots(songs[0].title, /^start radio/i),
			playerDots: dots(songs[0].title, /^start radio/i, openPlayer)
		}
	},
	{
		id: 'like',
		name: 'Like the song that plays',
		goal: (h) => h.room.liked.length > 0,
		ways: { button: direct(/^like$/i), player: direct(/^like$/i, openPlayer) }
	},
	{
		id: 'lyrics',
		name: 'Read the lyrics',
		goal: (h) => sees(h, lyrics.synced[0].text),
		ways: { button: direct(/^(open |show )?lyrics/i), player: direct(/^(open |show )?lyrics/i, openPlayer), next: direct(/^lyrics/i, openNext) }
	},
	{
		id: 'album',
		name: 'Go to the album of the song that plays',
		goal: (h) => h.page.getByRole('heading', { name: 'Tidewater', level: 1 }).first().isVisible(),
		ways: {
			button: direct(/^(go to (the )?album.*|Tidewater)$/i),
			player: direct(/^(go to (the )?album.*|Tidewater)$/i, openPlayer),
			playerDots: dots(songs[0].title, /^go to (the )?album/i, openPlayer)
		}
	},
	{
		id: 'save',
		name: 'Save the song to a playlist',
		goal: (h) => h.room.saved.length > 0,
		ways: {
			button: async (h) => (await h.tap(SAVE), await h.tap(/^Road trip/, { last: true })),
			dots: async (h) => (await dots(songs[0].title, /^save to playlist/i)(h), await h.tap(/^Road trip/, { last: true })),
			player: async (h) => (await openPlayer(h), await h.tap(SAVE), await h.tap(/^Road trip/, { last: true }))
		}
	},
	{
		id: 'output',
		name: 'Change where it plays',
		goal: (h) => h.room.state?.outputs.find((o) => o.name === 'Kitchen').active,
		ways: {
			button: async (h) => (await h.tap(/^play(ing)? on\b/i, { role: 'button' }), await h.tap(/^kitchen/i)),
			player: async (h) => (await openPlayer(h), await h.tap(/^play(ing)? on\b/i, { role: 'button' }), await h.tap(/^kitchen/i))
		}
	},
	{
		id: 'invite',
		name: 'Invite someone',
		goal: async (h) => h.room.state?.room.visibility === 'public' && (await h.page.getByRole('dialog').count()) > 0 && (await sees(h, 'SOLO')),
		ways: {
			code: async (h) => (await h.tap(/SOLO|^(share|invite)/i, { role: 'button' }), await h.tap(/public|invite/i, { role: 'button' })),
			invite: direct(/^invite/i)
		}
	},
	{
		id: 'resume',
		name: 'Carry on with what I had',
		path: '/',
		goal: (h) => h.room.state?.playback.playing === true,
		ways: {
			button: direct(/^(play|resume|carry on)\b/i),
			room: async (h) => {
				await h.tap(/^Nova Harbour|Paper Lanterns|Sam’s room$/i, { role: 'link' });
				await h.page.getByRole('button', { name: /^play$/i }).first().waitFor();
				await h.settle();
				await h.tap(/^play$/i);
			}
		}
	},
	{
		id: 'shuffle',
		name: 'Play a playlist from the library, shuffled',
		goal: (h) => h.room.state?.queue.length >= 20 && queue(h).slice(0, 5).join() !== songs.slice(1, 6).map((s) => s.title).join(),
		ways: {
			page: async (h) => (await openPlaylist(h), await h.tap(/^shuffle( play)?$/i)),
			card: async (h) => (await toLibrary(h), await h.tap(/^shuffle.*Road trip/i)),
			options: async (h) => (await openPlaylist(h), await h.tap(/^playlist options|^more for road trip/i), await h.tap(/^shuffle( play)?$/i, { role: ITEM })),
			dots: async (h) => (await toLibrary(h), await h.tap(/^more for Road trip/i), await h.tap(/^shuffle( play)?$/i, { role: ITEM })),
			thenShuffle: async (h) => (await openPlaylist(h), await h.tap(/^play$/i, { within: h.page.getByRole('main') }), await ((await h.find(/^shuffle the queue/i)) ?? openPlayer(h)), await h.tap(/^shuffle the queue/i)),
			hold: async (h) => (await toLibrary(h), await h.hold(await theRow(h, /^Road trip/)), await h.tap(/^shuffle( play)?$/i, { role: ITEM }))
		}
	}
];

/** Never tuned on: only run every few kept changes, and at the end. */
export const HOLDOUT_TASKS = [
	{
		id: 'repeat',
		name: 'Repeat the queue',
		goal: (h) => h.room.state?.repeat !== 'off',
		ways: { button: direct(/^repeat/i), player: direct(/^repeat/i, openPlayer) }
	},
	{
		id: 'artist',
		name: 'From the song that plays to its artist’s page',
		goal: (h) => h.page.getByRole('heading', { name: 'Nova Harbour', level: 1 }).first().isVisible(),
		ways: { button: direct(/^Nova Harbour$/), player: direct(/^Nova Harbour$/, openPlayer), dots: dots(songs[0].title, /^go to Nova/i, openPlayer) }
	},
	{
		id: 'clear',
		name: 'Empty the queue',
		goal: (h) => h.room.state?.queue.length === 0,
		ways: {
			button: async (h) => (await openNext(h), await h.tap(/^clear/i)),
			options: async (h) => (await openNext(h), await h.tap(/^(up next|queue) options/i), await h.tap(/^clear/i, { role: ITEM })),
			confirm: async (h) => (await openNext(h), await h.tap(/^(up next|queue) options/i), await h.tap(/^clear/i, { role: ITEM }), await h.tap(/^clear/i, { last: true }))
		}
	}
];
