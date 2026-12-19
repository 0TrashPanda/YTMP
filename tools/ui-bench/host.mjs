// A fake YTMP host: the built web app, the bench's data over the same addresses as the real
// host, and a room over its WebSocket. What commands do comes from the web app's own copy of the
// room's rules (frontend/src/lib/optimistic.ts). Every connection gets a fresh room.
import { createHash } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { extname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import * as data from './data.mjs';

const repo = fileURLToPath(new URL('../..', import.meta.url));
const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.json': 'application/json', '.png': 'image/png', '.ico': 'image/x-icon', '.webmanifest': 'application/manifest+json', '.woff2': 'font/woff2' };
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** The room's rules, from the web app's source. */
async function loadRules() {
	const require = createRequire(join(repo, 'frontend/package.json'));
	const { build } = await import(pathToFileURL(require.resolve('vite')).href);
	const result = await build({
		configFile: false,
		root: join(repo, 'frontend'),
		logLevel: 'error',
		build: { write: false, minify: false, target: 'esnext', lib: { entry: join(repo, 'frontend/src/lib/optimistic.ts'), formats: ['es'], fileName: 'rules' } }
	});
	const code = [result].flat()[0].output[0].code;
	return import(`data:text/javascript;base64,${Buffer.from(code).toString('base64')}`);
}

/** What only players and settings screens say: nothing changes, and that's fine. */
const IGNORED = ['SetListening', 'PlayerReady', 'PlayerEnded', 'PlayerStalled'];

/** Runs [command] in [state]; null when done, else why not. */
function run(rules, state, command, ids) {
	const me = state.participants.find((p) => p.id === 'me');
	const may = new Set(state.roles.find((r) => r.id === me.roleId).permissions);
	const by = { id: 'me', name: me.name, can: (p) => me.isOwner || may.has(p), at: data.NOW, itemId: (i) => `new${ids.next++}.${i}` };
	const add = (songs, origin) => songs.map((song, i) => ({ itemId: by.itemId(i), song, addedBy: 'me', addedByName: me.name, addedAt: data.NOW, result: null, origin }));
	const shuffled = (list) => {
		const r = data.random(5);
		return list.map((v) => [r(), v]).sort((a, b) => a[0] - b[0]).map((x) => x[1]);
	};
	if (command.kind === 'SetRemotePlay') Object.assign(me, { remotePlay: command.allowed, canStartSound: command.canStart });
	else if (command.kind === 'SetDeviceVolume') Object.assign(state.participants.find((p) => p.id === (command.participantId ?? 'me')), { volume: command.volume });
	else if (command.kind === 'SetSpeakers') me.speakers = command.names;
	else if (command.kind === 'ShuffleQueue') state.queue = shuffled(state.queue);
	else if (command.kind === 'ShuffleAutoplay') state.autoplay = shuffled(state.autoplay);
	else if (command.kind === 'SetOutput') {
		if (!by.can('change_outputs')) return { code: 'permission_denied', message: "You can't change the speakers" };
		Object.assign(state.outputs.find((x) => x.id === command.outputId), { active: command.active, screen: !!command.screen });
	} else if (command.kind === 'SetVisibility') state.room.visibility = command.visibility;
	else if (command.kind === 'UpdateSettings') {
		for (const [k, v] of Object.entries(command)) if (k !== 'kind' && k !== 'name' && v !== null) state.settings[k] = v;
	} else if (command.kind === 'SetRadioOptions') state.radioOptions = command.options;
	else if (command.kind === 'AddSongs' && command.position === 'autoplay') state.autoplay.push(...add(command.songs, 'manual'));
	else if (command.kind === 'AutoplaySongs') state.autoplay = add(command.songs, 'manual');
	else if (command.kind === 'AutoplayFromHere') Object.assign(state, { autoplaySeed: command.song, autoplay: add(data.songs.slice(5, 17), 'autoplay') });
	else if (rules.predict(state, command, by)) {
		if (command.kind === 'StartRadio') state.autoplay = add(data.songs.slice(10, 22), 'autoplay');
	} else if (!IGNORED.includes(command.kind)) return { code: 'permission_denied', message: 'You may not do that in this room' };
	// The stream is there at once.
	if (state.nowPlaying && !state.nowPlaying.streamUrl) state.nowPlaying.streamUrl = '/api/audio/bench';
	if (state.playback.loading) Object.assign(state.playback, { loading: false, playing: true, hostTimeMs: data.NOW });
	return null;
}

/** One text message as a WebSocket frame. */
function frame(text) {
	const body = Buffer.from(text);
	let head;
	if (body.length < 126) head = Buffer.from([0x81, body.length]);
	else if (body.length < 65536) {
		head = Buffer.from([0x81, 126, 0, 0]);
		head.writeUInt16BE(body.length, 2);
	} else {
		head = Buffer.alloc(10);
		head[0] = 0x81;
		head[1] = 127;
		head.writeBigUInt64BE(BigInt(body.length), 2);
	}
	return Buffer.concat([head, body]);
}

/** The bits of the WebSocket protocol a page uses: text messages, and closing. */
function websocket(req, socket, onMessage) {
	const key = createHash('sha1').update(`${req.headers['sec-websocket-key']}258EAFA5-E914-47DA-95CA-C5AB0DC85B11`).digest('base64');
	socket.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${key}\r\n\r\n`);
	socket.setNoDelay(true);
	socket.on('error', () => {});
	const send = (value) => socket.writable && socket.write(frame(JSON.stringify(value)));
	let buffer = Buffer.alloc(0);
	let text = [];
	socket.on('data', (chunk) => {
		buffer = Buffer.concat([buffer, chunk]);
		for (;;) {
			if (buffer.length < 2) return;
			const opcode = buffer[0] & 15;
			const last = buffer[0] & 128;
			let length = buffer[1] & 127;
			let at = 2;
			if (length === 126) {
				if (buffer.length < 4) return;
				length = buffer.readUInt16BE(2);
				at = 4;
			} else if (length === 127) {
				if (buffer.length < 10) return;
				length = Number(buffer.readBigUInt64BE(2));
				at = 10;
			}
			if (buffer.length < at + 4 + length) return;
			const mask = buffer.subarray(at, at + 4);
			const body = Buffer.from(buffer.subarray(at + 4, at + 4 + length));
			for (let i = 0; i < body.length; i++) body[i] ^= mask[i & 3];
			buffer = buffer.subarray(at + 4 + length);
			if (opcode === 8) return void socket.end(Buffer.from([0x88, 0]));
			if (opcode > 2) continue;
			text.push(body);
			if (!last) continue;
			const message = JSON.parse(Buffer.concat(text).toString());
			text = [];
			onMessage(message, send);
		}
	});
}

/** What the page's bench cookies say: its ID, and how YouTube Music behaves ("slow", "error"). */
const cookie = (req, name) => new RegExp(`(?:^|; )${name}=([^;]*)`).exec(req.headers.cookie ?? '')?.[1];

export const identity = () => ({ token: 'bench', expiresAt: data.NOW + 30 * 24 * 3600_000, account: { id: 'sam@bench', username: 'sam', displayName: 'Sam', isAdmin: false } });

/** [buildDir]: the built web app. Resolves with its address, and each page's room by its bench ID. */
export async function startHost(buildDir = join(repo, 'frontend/build')) {
	const root = resolve(buildDir);
	if (!existsSync(join(root, 'index.html'))) throw new Error(`No built web app in ${root}: cd frontend && pnpm build`);
	const rules = await loadRules();
	/** Each page's room as it is now, and what it was asked to do. */
	const pages = new Map();
	const page = (id) => {
		if (!pages.has(id)) pages.set(id, { saved: [], liked: [], commands: [], state: null, seq: 0, busy: 0 });
		return pages.get(id);
	};
	let origin = '';

	const server = createServer(async (req, res) => {
		const url = new URL(req.url, 'http://x');
		const path = decodeURIComponent(url.pathname);
		const mode = cookie(req, 'bench-mode');
		const me = page(cookie(req, 'bench-page'));
		me.busy++;
		res.on('close', () => me.busy--);
		const json = (value, status = 200) => {
			res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
			res.end(JSON.stringify(value));
		};
		const ok = () => void res.writeHead(204).end();
		let m;
		if ((m = /^\/art\/(\d+)\/(\d+)\.svg$/.exec(path))) {
			res.writeHead(200, { 'Content-Type': 'image/svg+xml', 'Cache-Control': 'max-age=3600', 'Access-Control-Allow-Origin': '*' });
			return res.end(data.cover(Number(m[1]), Number(m[2])));
		}
		if (path === '/favicon.ico') return ok();
		if (!path.startsWith('/api/')) {
			const file = join(root, path);
			const found = !extname(path) ? join(root, 'index.html') : file.startsWith(root) && existsSync(file) ? file : null;
			if (!found) return void res.writeHead(404).end();
			res.writeHead(200, { 'Content-Type': TYPES[extname(found)] ?? 'application/octet-stream' });
			return res.end(readFileSync(found));
		}
		for await (const _ of req);
		const browsing = /^\/api\/(me\/)?(home|search|library|similar|playlists|albums|artists)/.test(path) && !path.endsWith('suggestions');
		if (browsing && mode === 'error') return json({ error: { code: 'unavailable', message: 'YouTube Music did not answer' } }, 502);
		if (browsing && mode === 'slow') await sleep(60_000);
		if (path === '/api/host') return json({ kind: 'server', shareUrl: 'https://music.example', canCreateRooms: true, supportsPrivateRooms: true, authServers: [{ issuer: 'bench', url: origin }], accountsOnly: false, shareAddresses: [], canRecognize: true });
		if (path === '/api/rooms') return json({ rooms: [{ ...data.room('PAUSE').room, summary: { covers: [0, 1, 3, 5].map((i) => data.songs[i].thumbnails.at(-1).url), artists: ['Nova Harbour', 'Mira Vale'], song: data.songs[0].title, playing: false, genres: ['Pop'], mixed: false } }] });
		if (path === '/api/rooms/elsewhere') return json({ rooms: [] });
		if ((m = /^\/api\/rooms\/(\w+)$/.exec(path))) return json(data.room(m[1]).room);
		if (path === '/api/me/youtube') return json({ available: true, account: { name: 'Sam', handle: '@sam', photoUrl: null }, history: 'solo', personalize: false });
		if (path === '/api/home' || path === '/api/me/home') return json(data.home);
		if (path.endsWith('/search/suggestions')) return json({ items: data.suggestions });
		if (path === '/api/search' || path === '/api/me/search') return json(data.search(url.searchParams.get('q'), url.searchParams.get('type') ?? 'all'));
		if (path.endsWith('/similar')) return json({ items: data.songs.slice(10, 26) });
		if (path === '/api/me/library') return json(data.library);
		if (path === '/api/me/playlists') return json(req.method === 'POST' ? { id: 'PLnew' } : { playlists: data.library.sections[0].items.slice(1).map(({ id, title, thumbnails }) => ({ id, title, thumbnails })) });
		if ((m = /^\/api\/me\/playlists\/([^/]+)\/songs$/.exec(path)) && req.method !== 'GET') {
			me.saved.push(m[1]);
			return ok();
		}
		if ((m = /^\/api\/(?:me\/)?playlists\/([^/]+)$/.exec(path))) return json(data.playlistPage(m[1]));
		if (path.startsWith('/api/me/likes/')) {
			if (req.method === 'GET') return json({ liked: false, disliked: false });
			me.liked.push(path.slice(14));
			return ok();
		}
		if ((m = /^\/api\/albums\/(.+)$/.exec(path))) return json(data.albumPage(m[1]));
		if ((m = /^\/api\/artists\/(.+)$/.exec(path))) return json(data.artistPage(m[1]));
		if (path === '/api/lyrics' || path.endsWith('/lyrics')) return json(data.lyrics);
		if ((m = /^\/api\/songs\/([^/]+)$/.exec(path))) return json(data.songs.find((s) => s.id === m[1]) ?? data.songs[0]);
		if (path === '/api/genres') return json({ genres: [{ id: 'pop', title: 'Pop' }] });
		if (path === '/api/local') return json({ libraries: [] });
		if (path === '/api/account') return json(identity().account);
		if (path === '/api/account/preferences') return req.method === 'GET' ? json({}) : ok();
		if (path === '/api/account/friends') return json({ me: { username: 'sam', displayName: 'Sam' }, friends: [], incoming: [], outgoing: [], groups: [], hiddenFriends: [], hiddenGroups: [] });
		if (path === '/api/account/shares') return json({ shares: [] });
		if (path === '/api/account/history') return json({ plays: [], more: false });
		if (path === '/api/account/episodes') return json({ episodes: [] });
		if (path === '/api/account/host-token') return json(identity());
		if (path.startsWith('/api/audio/')) return ok();
		if (path === '/api/log') return ok();
		me.unknown = [...(me.unknown ?? []), `${req.method} ${path}`];
		json({ error: { code: 'not_found', message: `The bench has no ${path}` } }, 404);
	});

	server.on('upgrade', (req, socket) => {
		const me = page(cookie(req, 'bench-page'));
		const ids = { next: 0 };
		websocket(req, socket, (message, send) => {
			if (message.type === 'hello') {
				Object.assign(me, { state: data.room(message.roomCode), seq: 1 });
				send({ type: 'welcome', participantId: 'me', guestToken: 'bench', seq: 1, state: me.state, accountId: 'sam@bench', migrationKey: null });
			} else if (message.type === 'ping') send({ type: 'pong', clientTime: message.clientTime, hostTime: data.NOW });
			else if (message.type === 'request_snapshot') send({ type: 'snapshot', seq: me.seq, state: me.state });
			else if (message.type === 'command') {
				me.commands.push(message.command.kind);
				const error = run(rules, me.state, message.command, ids);
				if (!error) send({ type: 'snapshot', seq: ++me.seq, state: me.state });
				send({ type: 'result', id: message.id, error });
			}
		});
	});
	await new Promise((r) => server.listen(0, '127.0.0.1', r));
	origin = `http://127.0.0.1:${server.address().port}`;
	return {
		url: origin,
		page,
		stop: () => {
			server.close();
			server.closeAllConnections();
		}
	};
}
