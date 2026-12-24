// The bench's made-up music: always the same, with the things that go wrong in real libraries
// (long titles, missing covers, other scripts, one-letter names). Nothing here is a real song.
export const NOW = Date.UTC(2026, 5, 12, 18, 30, 0);

/** Same seed, same numbers (mulberry32). */
export function random(seed) {
	let a = seed >>> 0;
	return () => {
		a = (a + 0x6d2b79f5) | 0;
		let t = Math.imul(a ^ (a >>> 15), 1 | a);
		t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
		return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
	};
}

const thumbs = (seed) => [60, 120, 226, 544].map((s) => ({ url: `/art/${seed}/${s}.svg`, width: s, height: s }));

// title, artists, album, seconds, cover seed (0: no cover)
const ROWS = [
	['Paper Lanterns', 'Nova Harbour', 'Tidewater', 214, 1],
	['Glass Elevator', 'Mira Vale', 'Upper Floors', 187, 2],
	['The Longest Song Title Anyone Ever Thought Was a Good Idea (feat. The Entire Northern Orchestra) [2019 Remaster]', 'Alexandria & The Unreasonably Long Band Name Collective', 'Everything We Recorded Between the Spring of 2009 and Last Tuesday', 421, 3],
	['夜の海岸線', '青い灯台', '潮騒', 263, 4],
	['Second Hand Sun', 'Nova Harbour', 'Tidewater', 198, 1],
	['Orbit', 'K', 'O', 156, 5],
	['ليل طويل', 'سلمى الحداد', 'قمر', 305, 6],
	['Static Bloom', 'Field Office', 'Quarterly', 241, 0],
	['Под мостом', 'Северный Ветер', 'Город', 229, 7],
	['Cinnamon Roads', 'Mira Vale, Field Office', 'Upper Floors', 203, 2],
	['Low Tide', 'Nova Harbour', 'Tidewater', 252, 1],
	['Hundred Windows', 'Juno Park', 'Night Bus', 176, 8],
	['달빛 산책', '하늘정원', '산책', 218, 9],
	['Northbound', 'Juno Park', 'Night Bus', 234, 8],
	['Velvet Static', 'The Understudies', 'Opening Night', 195, 10],
	['Marble Arch', 'The Understudies', 'Opening Night', 267, 10],
	['Soft Landing', 'Elio Brandt', 'Gravity, Mostly', 222, 11],
	['Copper Wire', 'Elio Brandt', 'Gravity, Mostly', 189, 11],
	['Half a World Away From the Nearest Streetlight', 'Cassidy Moor', 'Rural Free Delivery', 248, 12],
	['Firefly Season', 'Cassidy Moor', 'Rural Free Delivery', 211, 12],
	['Slow Motion Riot', 'Plaza Hotel', 'Checkout Time', 182, 13],
	['Afterglow Avenue', 'Plaza Hotel', 'Checkout Time', 239, 13],
	['Blue Hour', 'Ines Okafor', 'Blue Hour', 275, 14],
	['Saffron', 'Ines Okafor', 'Blue Hour', 208, 14],
	['Telephone Garden', 'Kite & Anchor', 'Letters Home', 231, 15],
	['Harbour Lights', 'Kite & Anchor', 'Letters Home', 244, 15],
	['Arcade Summer', 'Pixel Choir', 'Insert Coin', 169, 16],
	['High Score', 'Pixel Choir', 'Insert Coin', 201, 16],
	['Winter Coat', 'Ada Lindqvist', 'Small Rooms', 226, 17],
	['Kitchen Light', 'Ada Lindqvist', 'Small Rooms', 193, 17]
];

const ref = (kind, name) => ({ id: `${kind}-${[...name].reduce((h, c) => (h * 31 + c.codePointAt(0)) >>> 0, 7).toString(36)}`, name });

export const songs = ROWS.map(([title, artists, album, seconds, cover], i) => ({
	id: `ytm:bench${String(i).padStart(3, '0')}`,
	title,
	artists: artists.split(', ').map((a) => ref('artist', a)),
	album: ref('album', album),
	durationMs: seconds * 1000,
	thumbnails: cover ? thumbs(cover) : [],
	explicit: false,
	podcast: null,
	genre: i % 3 === 0 ? 'Pop' : i % 3 === 1 ? 'Alternative' : null
}));

/** The song the search tasks look for: it isn't in the queue or autoplay. */
export const TARGET = songs[22];
export const QUERY = 'blue hour';

/** [n] songs: the list over and over, each with its own ID. */
export const many = (n) => Array.from({ length: n }, (_, i) => (i < songs.length ? songs[i] : { ...songs[(i * 7) % songs.length], id: `ytm:bench${String(i).padStart(3, '0')}` }));

const song = (s) => ({ kind: 'song', song: s, video: false });
const album = (first) => ({ kind: 'album', album: { id: first.album.id, title: first.album.name, kind: 'Album', year: '2025', thumbnails: first.thumbnails }, artists: first.artists });
const playlist = (id, title, author, count, cover) => ({ kind: 'playlist', id, title, author, itemCount: count, thumbnails: cover ? thumbs(cover) : [] });
const artist = (first) => ({ kind: 'artist', id: first.artists[0].id, name: first.artists[0].name, thumbnails: first.thumbnails });

const albums = [0, 1, 5, 11, 14, 16, 18, 20, 24, 26, 28, 2].map((i) => album(songs[i]));
export const myPlaylists = [
	{ id: 'PLroad', title: 'Road trip', cover: 12, count: 24 },
	{ id: 'PLfocus', title: 'Deep focus', cover: 17, count: 60 },
	{ id: 'PLparty', title: 'Party at ours, the long version with everyone’s requests', cover: 16, count: 112 },
	{ id: 'PLsunday', title: 'Sunday', cover: 14, count: 18 },
	{ id: 'PLempty', title: 'Untitled', cover: 0, count: 3 },
	{ id: 'PLrain', title: '雨の日', cover: 4, count: 31 }
];

export const home = {
	sections: [
		{ title: 'Speed dial', strapline: null, items: [song(songs[4]), album(songs[1]), playlist('PLmixa', 'Supermix', 'YouTube Music', 50, 18), song(songs[12]), artist(songs[16]), song(songs[2]), album(songs[24]), playlist('PLmixb', 'Discover mix', 'YouTube Music', 50, 19), song(songs[7])] },
		{ title: 'Quick picks', strapline: 'Start radio from a song', items: songs.slice(8, 30).filter((s) => s.album !== TARGET.album && s.artists[0].id !== TARGET.artists[0].id).map(song) },
		{ title: 'Listen again', strapline: null, items: [album(songs[11]), song(songs[3]), playlist('PLroad', 'Road trip', 'Sam', 24, 12), song(songs[28]), artist(songs[22]), song(songs[20])] },
		{ title: 'New releases', strapline: null, items: albums.slice(0, 10) },
		{ title: 'Nova Harbour', strapline: 'Similar to', items: [artist(songs[1]), artist(songs[11]), artist(songs[18]), playlist('PLsim', 'Coastal indie', 'YouTube Music', 80, 20), album(songs[28])] },
		{ title: 'Mixed for you', strapline: null, items: [['PLmixa', 'Supermix', 18], ['PLmixb', 'Discover mix', 19], ['PLmixc', 'My mix 1', 21], ['PLmixd', 'My mix 2', 22], ['PLmixe', 'New release mix', 23]].map(([id, t, c]) => playlist(id, t, 'YouTube Music', 50, c)) }
	]
};

export function search(query, type) {
	const found = [songs[22], songs[23], songs[4], songs[6], songs[2], songs[18]];
	const sections = [
		{ title: 'Top result', type: null, items: [artist(songs[22])] },
		{ title: 'Songs', type: 'songs', items: found.map(song) },
		{ title: 'Albums', type: 'albums', items: [album(songs[22]), ...albums.slice(0, 5)] },
		{ title: 'Artists', type: 'artists', items: [artist(songs[22]), artist(songs[0]), artist(songs[16])] },
		{ title: 'Community playlists', type: 'community_playlists', items: [playlist('PLcomm', 'Blue hour drives', 'jules', 74, 14), playlist('PLcomm2', 'Golden hour, blue hour', 'ana', 41, 24)] }
	];
	return { sections: type === 'all' ? sections : sections.filter((s) => s.type === type) };
}

export const suggestions = ['blue hour', 'blue hour ines okafor', 'blue hour live', 'blue hour album', 'blue horizon', 'blue house'];

export const library = {
	sections: [
		{ title: 'Playlists', strapline: null, items: [playlist('LM', 'Liked music', 'Auto playlist', 214, 25), ...myPlaylists.map((p) => playlist(p.id, p.title, 'Sam', p.count, p.cover))] },
		{ title: 'Podcasts', strapline: null, items: [{ kind: 'podcast', id: 'POD1', title: 'Liner Notes', author: 'Ada Lindqvist', thumbnails: thumbs(26) }] }
	]
};

export function playlistPage(id) {
	const mine = myPlaylists.find((p) => p.id === id);
	const count = mine?.count ?? (id === 'LM' ? 30 : 25);
	const list = many(count);
	return { id, title: mine?.title ?? (id === 'LM' ? 'Liked music' : 'Supermix'), author: mine ? 'Sam' : 'YouTube Music', description: mine ? null : 'Made for you, refreshed every day.', thumbnails: mine && !mine.cover ? [] : thumbs(mine?.cover ?? 18), songs: list, owned: !!mine, itemIds: list.map((_, i) => `set${i}`), more: null, songCount: count };
}

export function albumPage(id) {
	const list = songs.filter((s) => s.album.id === id);
	const first = list[0] ?? songs[0];
	return { id, title: first.album.name, kind: 'Album', year: '2025', artists: first.artists, thumbnails: first.thumbnails, songs: list.length ? list : songs.slice(0, 3) };
}

export function artistPage(id) {
	const list = songs.filter((s) => s.artists.some((a) => a.id === id));
	const first = list[0] ?? songs[0];
	const own = albums.filter((a) => a.artists.some((x) => x.id === id)).map((a) => a.album);
	return { id, name: first.artists.find((a) => a.id === id)?.name ?? first.artists[0].name, thumbnails: first.thumbnails, description: 'A made-up artist for the bench.', songs: list.length ? list : songs.slice(0, 5), albums: own, singles: [], songsPlaylistId: null };
}

// Written for the bench.
const LINES = ['Streetlights hum a note I used to know', 'You left the window open for the rain', 'And every road goes quiet when we slow', 'I count the miles and lose the count again', 'Hold on, hold on, the tide is coming in', 'Paper lanterns floating out to sea', 'If this is where the evening should begin', 'Then leave a little of the light for me'];
export const lyrics = { plain: LINES.join('\n'), synced: Array.from({ length: 24 }, (_, i) => ({ startMs: 12000 + i * 8000, text: LINES[i % LINES.length] })), source: 'Bench' };

// --- rooms ----------------------------------------------------------------------------------

const ALL = ['add_songs', 'play_now', 'remove_own', 'remove_others', 'reorder', 'start_radio', 'autoplay_from_here', 'play_pause', 'skip', 'seek', 'repeat', 'vote_skip', 'listen_locally', 'change_outputs', 'output_volume', 'change_settings', 'edit_roles', 'assign_roles', 'kick', 'ban', 'clone_room', 'send_migration'];
const ROLES = [
	{ id: 'admin', name: 'Admin', color: '#ff0033', permissions: ALL },
	{ id: 'listener', name: 'Listener', color: '#3ea6ff', permissions: ['listen_locally'] }
];

const person = (id, name, extra = {}) => ({ id, name, isOwner: false, online: true, listening: false, accountId: null, roleId: 'listener', allow: [], deny: [], tag: '', screen: false, speakers: [], speakersVolume: null, speakersVolumeChanges: 0, device: 'Phone', volume: null, volumeChanges: 0, remotePlay: false, canStartSound: false, listenRequest: false, listenRequests: 0, ...extra });

const item = (s, i, by, origin = 'manual') => ({ itemId: `item${i}`, song: s, addedBy: by.id, addedByName: by.name, addedAt: NOW - 600_000 + i * 1000, result: null, origin });

/** The room behind each code: SOLO, PARTY, GUEST (may only listen), EMPTY, LONGQ (200 songs), PAUSE. */
export function room(code) {
	const party = code === 'PARTY' || code === 'GUEST';
	const me = person('me', 'Sam', { isOwner: code !== 'GUEST', roleId: code === 'GUEST' ? 'listener' : 'admin', accountId: 'sam@bench', listening: true });
	const others = party ? [person('p2', 'Anna'), person('p3', 'Maximiliaan van der Westhuizen'), person('p4', 'Bo', { listening: true })] : [];
	const people = [me, ...others];
	const by = (i) => people[i % people.length];
	const empty = code === 'EMPTY';
	const upcoming = empty ? [] : code === 'LONGQ' ? many(200) : [1, 2, 3, 5, 6, 7, 8, 11].map((i) => songs[i]);
	return {
		room: { code, name: party ? 'Friday at Sam’s' : 'Sam’s room', visibility: party ? 'public' : 'private', hasPassword: false, summary: null },
		participants: people,
		queue: upcoming.map((s, i) => item(s, i, by(i))),
		history: empty ? [] : [{ ...item(songs[9], 900, me), result: 'played' }, { ...item(songs[10], 901, by(1)), result: 'skipped' }],
		nowPlaying: empty ? null : { item: item(songs[0], 999, me), streamUrl: '/api/audio/bench' },
		playback: { playing: !empty && code !== 'PAUSE', starting: false, loading: false, positionMs: empty ? 0 : 71_000, hostTimeMs: NOW, speed: 1 },
		outputs: [
			{ id: 'out1', name: 'Kitchen', kind: 'sonos', active: false, volume: 0.4, screen: false },
			{ id: 'out2', name: 'Living room TV', kind: 'chromecast', active: false, volume: 0.6, screen: false }
		],
		roles: ROLES,
		settings: { defaultGuestRole: 'listener', defaultAccountRole: 'admin', autoplay: true, openElsewhere: null, alwaysOn: false, fairOrder: false, voteSkip: false, voteSkipPercent: 50, maxSongsPerPerson: 0, maxSongMinutes: 0, noRepeatMinutes: 0, noDuplicates: false, startWaitSeconds: 0, karaoke: false },
		bans: [],
		autoplay: empty ? [] : songs.slice(12, 25).filter((s) => s !== TARGET).map((s, i) => item(s, 500 + i, me, 'autoplay')),
		autoplaySeed: empty ? null : songs[0],
		radioOptions: { from: 'mix', discover: 50, withAccount: null, myTaste: true, perArtist: 0, recentHours: 0, leaveOutSkipped: false, mixEvery: 0, offline: 'graph', blockedSongs: [], blockedArtists: [], keepGenres: false },
		migration: null,
		adminless: false,
		repeat: 'off',
		skipVotes: null
	};
}

// --- covers -----------------------------------------------------------------------------------

/** A made-up cover: a few shapes in a few colours, different for every seed. */
export function cover(seed, size) {
	const r = random(seed * 7919);
	const hue = Math.floor(r() * 360);
	const light = r() > 0.7;
	const c = (dh, s, l) => `hsl(${Math.round(hue + dh) % 360} ${s}% ${Math.round(l)}%)`;
	const bg = light ? c(0, 45, 82) : c(0, 55, 22 + r() * 20);
	const a = c(30 + r() * 60, 75, light ? 45 : 60);
	const b = c(160 + r() * 60, 60, light ? 35 : 72);
	const n = (min, max) => Math.round(min + r() * (max - min));
	const style = seed % 6;
	let shapes = '';
	if (style === 0) for (let i = 0; i < 7; i++) shapes += `<rect x="0" y="${i * 15}" width="100" height="${n(3, 11)}" fill="${i % 2 ? a : b}"/>`;
	else if (style === 1) shapes = `<circle cx="${n(35, 65)}" cy="${n(35, 60)}" r="${n(20, 32)}" fill="${a}"/><rect x="0" y="${n(62, 74)}" width="100" height="40" fill="${b}"/>`;
	else if (style === 2) for (let i = 5; i > 0; i--) shapes += `<circle cx="50" cy="50" r="${i * 11}" fill="${i % 2 ? a : b}"/>`;
	else if (style === 3) shapes = `<path d="M0 100 L${n(20, 40)} ${n(30, 50)} L55 100Z" fill="${a}"/><path d="M30 100 L${n(60, 75)} ${n(20, 40)} L100 100Z" fill="${b}"/><circle cx="${n(15, 80)}" cy="20" r="9" fill="${light ? a : '#fff'}"/>`;
	else if (style === 4) for (let i = 0; i < 16; i++) shapes += `<rect x="${(i % 4) * 25 + 3}" y="${Math.floor(i / 4) * 25 + 3}" width="19" height="19" rx="${r() > 0.5 ? 10 : 0}" fill="${r() > 0.5 ? a : b}"/>`;
	else shapes = `<rect x="${n(15, 30)}" y="0" width="${n(18, 30)}" height="100" fill="${a}" transform="rotate(${n(-25, 25)} 50 50)"/><circle cx="${n(55, 80)}" cy="${n(50, 80)}" r="${n(12, 22)}" fill="${b}"/>`;
	return `<svg xmlns="http://www.w3.org/2000/svg" width="${size}" height="${size}" viewBox="0 0 100 100"><rect width="100" height="100" fill="${bg}"/>${shapes}</svg>`;
}
