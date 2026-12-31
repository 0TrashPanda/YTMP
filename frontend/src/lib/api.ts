import { computerAlbum, computerArtist, computerLibraryPage, isComputerLibrary, isMine, onComputer } from './computer.svelte';
import type {
	DownloadItems,
	LocalLinkRequest,
	KeepPlaylistRequest,
	OfflinePlaylists,
	SongCacheSettings,
	SongCacheStatus,
	TakeoutPreview,
	TakeoutRule,
	UnmatchedSongs,
	AlbumPage,
	ApiError,
	ArtistPage,
	ScreenLinked,
	ScreenCastRequest,
	ScreenLinkRequest,
	ScreenUnlinkRequest,
	ScreenPairing,
	CreatePlaylistRequest,
	CreatePlaylistResponse,
	CreateRoomResponse,
	LikeStatus,
	LocalLibraries,
	LocalLibraryPage,
	Lyrics,
	MyPlaylists,
	PlaylistSummary,
	SaveSongsRequest,
	GenreList, HomePage,
	HostInfo,
	RecognizeRequest,
	RecognizeResponse,
	PlaylistPage,
	PodcastPage,
	PodcastSavedRequest,
	RoomInfo,
	RoomListResponse,
	RoomVisibility,
	SearchPage,
	SearchResponse,
	SearchType,
	SuggestionsResponse,
	YoutubeAccountStatus,
	YoutubeHistory,
	YoutubeHistorySetting,
	YoutubeAccount,
	YoutubeSignInRequest,
	SyncedRoomsResponse,
	MovedRoomResponse,
	Song,
	YoutubePersonalizeSetting,
	RoomClone,
	PlaylistItemRef,
	RemovePlaylistItemsRequest,
	MovePlaylistItemRequest,
	RenamePlaylistRequest,
	RadioCrawlStatus,
	RadioFrom,
	ConvertItemPage,
	ConvertItemRow,
	ConvertItemState,
	ConvertJob,
	ConvertJobList,
	ConvertPick,
	ConvertPreview,
	ConvertStartRequest
} from './protocol.gen';

import { identity } from './account';
import { askOwnModule, desktopApp, moduleUsable, ModuleError } from './ownModule.svelte';
import { libraryChanged, playlistDeleted, withoutDeleted } from './libraryChanges.svelte';
import { settings } from './settings.svelte';
import { read, saved, write } from './storage';

export class ApiRequestError extends Error {
	/** The HTTP status, e.g. 404. */
	constructor(
		message: string,
		readonly status = 0
	) {
		super(message);
	}
}

/**
 * Every request carries your account (the host token for this page), if you logged in: on a
 * server it finds your rooms and your YouTube Music. The token only works on this host.
 */
async function request<T>(path: string, init?: RequestInit): Promise<T> {
	const headers = new Headers(init?.headers);
	// Your YouTube Music from your own server, in a room on another host (see useYoutubeFrom).
	const remote = path.startsWith('/api/me/') ? youtubeFrom : null;
	const token = remote ? remote.token : identity.token;
	if (token && !headers.has('Authorization')) headers.set('Authorization', `Bearer ${token}`);
	if (remote && init?.body && !headers.has('Content-Type')) headers.set('Content-Type', 'application/json');
	return answer<T>(await fetch(remote ? remote.server + path : path, { ...init, headers }));
}

/** What a YTMP host or server answered: its JSON (null for "no content"), or an [ApiRequestError] with its message. */
export async function answer<T>(response: Response): Promise<T> {
	if (!response.ok) {
		const body = (await response.json().catch(() => null)) as ApiError | null;
		throw new ApiRequestError(body?.error.message ?? `Request failed (${response.status})`, response.status);
	}
	return (response.status === 204 ? null : await response.json()) as T;
}

// --- party screens on a TV (docs/features/ui/party-screen.md) ---

/** The TV: a code to show, and the secret to wait with. */
export function startScreenPairing(): Promise<ScreenPairing> {
	return request('/api/screens', { method: 'POST' });
}

/** The TV: waits ~25 s for someone to link it; null means ask again. Throws when the code expired. */
export function waitForScreenLink(secret: string): Promise<ScreenLinked | null> {
	return request(`/api/screens/${encodeURIComponent(secret)}`);
}

/** In a room: show it on the TV that shows [code]. */
export async function linkScreen(code: string, roomCode: string, guestToken: string): Promise<void> {
	await request('/api/screens/link', {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ code, roomCode, guestToken } satisfies ScreenLinkRequest)
	});
}

/** A party screen for a TV on your own network, which the app starts (it plays the music too). */
export async function castScreen(roomCode: string, guestToken: string, name: string): Promise<ScreenLinked> {
	return request<ScreenLinked>('/api/screens/cast', {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ roomCode, guestToken, name } satisfies ScreenCastRequest)
	});
}

/** That screen stopped: it leaves the room. */
export async function unlinkScreen(roomCode: string, guestToken: string): Promise<void> {
	await request('/api/screens/unlink', {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ roomCode, guestToken } satisfies ScreenUnlinkRequest)
	});
}

/** [accountToken] makes your account the owner, on every device you log in on. */
export function createRoom(
	name: string,
	visibility: RoomVisibility = 'public',
	accountToken: string | null = null,
	clone: RoomClone | null = null,
	/** A code of your own choosing; null: a random one. */
	code: string | null = null
): Promise<CreateRoomResponse> {
	const headers: Record<string, string> = { 'Content-Type': 'application/json' };
	if (accountToken) headers['Authorization'] = `Bearer ${accountToken}`;
	return request('/api/rooms', { method: 'POST', headers, body: JSON.stringify({ name, visibility, clone, code }) });
}

/** On the phone's own page: clone a room onto your server (the phone forwards it, with your login). */
export function cloneToServer(name: string, visibility: RoomVisibility, clone: RoomClone, accountToken: string): Promise<CreateRoomResponse> {
	return request('/api/rooms/clone-to-server', {
		method: 'POST',
		headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${accountToken}` },
		body: JSON.stringify({ name, visibility, clone })
	});
}

/** On the phone: use a YTMP server for accounts, or none (null). */
export async function linkAuthServer(url: string | null): Promise<void> {
	await request<null>('/api/host/auth-server', {
		method: 'PUT',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ url })
	});
}

/** What kind of host served this page (a server, or a phone). */
/** What Shazam says a signature of a few seconds from the microphone is (listen.ts). */
export function recognize(signature: { uri: string; sampleMs: number }): Promise<RecognizeResponse> {
	const body: RecognizeRequest = { signature: signature.uri, sampleMs: signature.sampleMs };
	return request('/api/recognize', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
}

/** That song on YouTube Music, or null when it isn't there. */
export async function recognizedSong(answer: RecognizeResponse): Promise<Song | null> {
	const query = new URLSearchParams({ title: answer.title ?? '', artist: answer.artist ?? '', album: answer.album ?? '' });
	return (await request<SearchResponse>(`/api/recognize/song?${query}`)).items[0] ?? null;
}

export function getHost(): Promise<HostInfo> {
	return request('/api/host');
}

/** The rooms on this phone (only works on the phone itself). */
export async function listRooms(): Promise<RoomInfo[]> {
	return (await request<RoomListResponse>('/api/rooms')).rooms;
}

/** Proves you made a room, without an account (see OWNER_TOKEN_HEADER on the host). */
function ownerHeaders(code: string): Record<string, string> {
	const token = saved.ownerToken(code);
	return token ? { 'X-Ytmp-Owner': token } : {};
}

export async function closeRoom(code: string): Promise<void> {
	await request<null>(`/api/rooms/${encodeURIComponent(code)}`, { method: 'DELETE', headers: ownerHeaders(code) });
}

/** Your rooms that live on your other hosts (phone or server), with your account. */
export function getRoomsElsewhere(): Promise<SyncedRoomsResponse> {
	return request('/api/rooms/elsewhere');
}

/** Moves one of your rooms here from your other host; resolves with its code here. */
export async function moveRoomHere(syncId: string): Promise<string> {
	return (await request<MovedRoomResponse>(`/api/rooms/elsewhere/${encodeURIComponent(syncId)}/move`, { method: 'POST' })).code;
}

export function getRoom(code: string): Promise<RoomInfo> {
	return request(`/api/rooms/${encodeURIComponent(code)}`, { headers: ownerHeaders(code) });
}

// Browsing (search, similar, artist, album and playlist pages) is remembered for a while, so going
// back and forth is instant. The host caches too; this saves the round trip.
const CACHE_MS = 30 * 60_000;
const cache = new Map<string, { at: number; value: Promise<unknown> }>();

function cached<T>(key: string, load: () => Promise<T>): Promise<T> {
	const hit = cache.get(key);
	if (hit && Date.now() - hit.at < CACHE_MS) return hit.value as Promise<T>;
	const value = load();
	cache.set(key, { at: Date.now(), value });
	// Don't remember failures (or aborted requests).
	value.catch(() => cache.get(key)?.value === value && cache.delete(key));
	if (cache.size > 300) cache.delete(cache.keys().next().value!);
	return value;
}

/** A cached request that one caller aborting doesn't break for the others. */
function abortable<T>(value: Promise<T>, signal?: AbortSignal): Promise<T> {
	if (!signal) return value;
	return new Promise((resolve, reject) => {
		signal.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')), { once: true });
		value.then(resolve, reject);
	});
}

/**
 * Searches (and suggestions, similar songs) go through your account on your server: in a room
 * on another host, with your YouTube Music from there and "Use your account for search and
 * radio" on (see [useYoutubeFrom]). Else through this host, as usual.
 */
const viaYourServer = () => !!youtubeFrom?.personalize;

// --- your own module first (docs/implementation/outputs/playback-sync.md#search-and-pages-from-your-own-module) ---

/**
 * Your YouTube Music sign-in on this host (not from your server, see [useYoutubeFrom]): Home is
 * then yours, and with [personalize] searches go through it too. Those stay with the host.
 */
let signedInHere = { home: false, search: false };
// As it was last time: Home is asked for before the host says whether you're signed in, and
// would otherwise come from your own module (signed out) on every start.
let answered = false;
try {
	const last = read('ytmp.youtubeHere');
	if (last) signedInHere = { ...signedInHere, ...JSON.parse(last) };
	answered = !!last;
} catch {
	// None kept.
}
// The first time (nothing kept), Home waits a moment for the host's answer instead of showing
// the signed-out one first.
let onAnswer = (): void => {};
const signInKnown = answered ? Promise.resolve() : new Promise<void>((resolve) => (onAnswer = resolve));
const ANSWER_WAIT_MS = 4000;

/** Returns whether Home now comes from somewhere else (then the one shown and kept is forgotten: load it again). */
export function useYoutubeHere(signedIn: boolean, personalize: boolean): boolean {
	const now = { home: signedIn, search: signedIn && personalize };
	const homeChanged = now.home !== signedInHere.home;
	answered = true;
	onAnswer();
	if (now.search !== signedInHere.search) {
		for (const key of [...cache.keys()]) if (key.startsWith('search:') || key.startsWith('suggest:')) cache.delete(key);
	}
	signedInHere = now;
	write('ytmp.youtubeHere', JSON.stringify(now));
	if (homeChanged) {
		cache.delete('home');
		write(lastKey('home'), 'null');
	}
	return homeChanged;
}

/** What asks YouTube Music: a search (or suggestions), Home, or a page or song by its ID (artist, album, playlist, podcast, lyrics). */
type Lookup = 'search' | 'home' | 'page';

/**
 * Whether [what] goes to your own module first (set up, on and not known to be down): the
 * one place that decides it. Not what's personal (your sign-in is on a server), and not the
 * host's own music (local libraries and the song cache: `local:` IDs).
 */
export function fromOwnModule(what: Lookup, id?: string): boolean {
	if (!moduleUsable()) return false;
	if (id?.startsWith('local:')) return false;
	if (what === 'search') return !viaYourServer() && !signedInHere.search;
	if (what === 'home') return !youtubeFrom && !signedInHere.home;
	return true;
}

/**
 * [path] from your own module when [fromOwnModule], else (or when it fails: down, YouTube's bot
 * check, too slow, an error) [fromHost]. Something it doesn't know is a 404, like the host's.
 */
async function lookUp<T>(what: Lookup, id: string | undefined, path: string, fromHost: () => Promise<T>): Promise<T> {
	if (!fromOwnModule(what, id)) return fromHost();
	try {
		return await askOwnModule<T>(path);
	} catch (e) {
		if (e instanceof ModuleError && e.code === 'not_found') throw new ApiRequestError(e.message, 404);
		return fromHost();
	}
}

export function search(query: string, type: SearchType, signal?: AbortSignal): Promise<SearchPage> {
	const q = query.trim().toLowerCase();
	const base = viaYourServer() ? '/api/me/search' : '/api/search';
	return abortable(
		cached(`${viaYourServer() ? 'me:' : ''}search:${type}:${q}`, () =>
			lookUp('search', undefined, `search?q=${encodeURIComponent(q)}&type=${type}&limit=20`, () => request<SearchPage>(`${base}?q=${encodeURIComponent(q)}&type=${type}`))
		),
		signal
	);
}

/** One song by its ID (a link to it was pasted in the search box). */
export function getSong(id: string, signal?: AbortSignal): Promise<Song> {
	const path = `songs/${encodeURIComponent(id)}`;
	return abortable(cached(`song:${id}`, () => lookUp('page', id, path, () => request<Song>(`/api/${path}`))), signal);
}

/** What to search for, while typing. Empty when the host has no suggestions. */
export function suggestions(query: string, signal?: AbortSignal): Promise<string[]> {
	const q = query.toLowerCase();
	const base = viaYourServer() ? '/api/me/search/suggestions' : '/api/search/suggestions';
	return abortable(
		cached(`${viaYourServer() ? 'me:' : ''}suggest:${q}`, async () => {
			const query = `?q=${encodeURIComponent(q)}`;
			return (await lookUp('search', undefined, `search/suggestions${query}`, () => request<SuggestionsResponse>(base + query))).items;
		}),
		signal
	);
}

/**
 * Songs similar to a song (YTM's radio and the song graph, or only one of them: [from]), for Find similar.
 * [plain]: only YouTube Music's radio, without your account (Related without your history).
 */
export function similar(songId: string, signal?: AbortSignal, from: RadioFrom = 'mix', plain = false): Promise<Song[]> {
	if (plain) {
		return abortable(
			cached(`similar:plain:${songId}`, async () => (await request<SearchResponse>(`/api/similar?id=${encodeURIComponent(songId)}&plain=1`)).items),
			signal
		);
	}
	const base = viaYourServer() ? '/api/me/similar' : '/api/similar';
	const extra = from === 'mix' ? '' : `&from=${from}`;
	return abortable(
		cached(`${viaYourServer() ? 'me:' : ''}similar:${from}:${songId}`, async () => (await request<SearchResponse>(`${base}?id=${encodeURIComponent(songId)}${extra}`)).items),
		signal
	);
}

/** Keeps [song] in this phone's song cache, to play offline (Download's hold). */
export async function keepOffline(song: Song): Promise<void> {
	await request<unknown>('/api/cache/keep', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(song) });
}

/** The phone's (or the desktop app's computer's) copy of the song graph (host/GraphCopyStore.kt). */
export interface GraphCopyStatus {
	enabled: boolean;
	madeAt: number;
	songs: number;
	links: number;
	bytes: number;
}

export function getGraphCopy(): Promise<GraphCopyStatus> {
	return cacheRequest<GraphCopyStatus>('/api/graph-copy');
}

export function setGraphCopy(enabled: boolean): Promise<GraphCopyStatus> {
	return cacheRequest<GraphCopyStatus>('/api/graph-copy', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ enabled }) });
}

export function refreshGraphCopy(): Promise<GraphCopyStatus> {
	return cacheRequest<GraphCopyStatus>('/api/graph-copy/refresh', { method: 'POST' });
}

/** Learning radios of the music on this phone (its settings; a server's is on its admin page). */
export function getRadioCrawl(): Promise<RadioCrawlStatus> {
	return request<RadioCrawlStatus>('/api/radio-crawl');
}

export function setRadioCrawl(status: RadioCrawlStatus): Promise<RadioCrawlStatus> {
	return request<RadioCrawlStatus>('/api/radio-crawl', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(status) });
}

/** Whether [yourRadio] brings one (it comes from your server), or the room's radio is used. */
export const bringsOwnRadio = () => viaYourServer();

/**
 * A radio you bring to this room (your own account's, from your server), for Start radio and
 * Autoplay this; null when the room's own radio is used (it's the room's, or your account is
 * on this host anyway).
 */
export async function yourRadio(songId: string): Promise<Song[] | null> {
	if (!bringsOwnRadio()) return null;
	try {
		return await similar(songId);
	} catch {
		return null;
	}
}

/** A page by its ID ([path]: `artists/…`), from your own module or the host. */
function page<T>(id: string, path: string): Promise<T> {
	return lookUp('page', id, path, () => request<T>(`/api/${path}`));
}

export function getArtist(id: string): Promise<ArtistPage> {
	if (isMine(id)) return computerArtist(id);
	return cached(`artist:${id}`, () => page(id, `artists/${encodeURIComponent(id)}`));
}

/** An artist's top 20 songs: from their songs playlist (the page itself has the first 5). */
export async function topSongs(artist: ArtistPage): Promise<Song[]> {
	if (!artist.songsPlaylistId || artist.songs.length >= TOP_SONGS) return artist.songs;
	try {
		return (await getPlaylist(artist.songsPlaylistId)).songs.slice(0, TOP_SONGS);
	} catch {
		return artist.songs;
	}
}
const TOP_SONGS = 20;

export function getAlbum(id: string): Promise<AlbumPage> {
	if (isMine(id)) return computerAlbum(id);
	return cached(`album:${id}`, () => page(id, `albums/${encodeURIComponent(id)}`));
}

/** [personal]: one of your own (from your library, e.g. Liked music "LM"), through your YouTube Music sign-in. */
export function getPlaylist(id: string, personal = false): Promise<PlaylistPage> {
	return personal
		? cached(`me:playlist:${id}`, () => request(`/api/me/playlists/${encodeURIComponent(id)}`))
		: cached(`playlist:${id}`, () => page(id, `playlists/${encodeURIComponent(id)}`));
}

/** YouTube Music's mixes made for one account (Replay Mix, My Mix): signed out, YouTube answers an empty page. */
const madeForYou = (id: string) => /^(VL)?RDTMAK5uy_/.test(id);

/**
 * A playlist from wherever it opens: publicly, or through your YouTube Music sign-in ([signedIn]:
 * there is one), as your private ones need. A mix made for you goes through your sign-in first.
 * [personal]: it came through your sign-in, and its next parts must too.
 */
export async function openPlaylist(id: string, signedIn: () => boolean): Promise<{ page: PlaylistPage; personal: boolean }> {
	const open = async (personal: boolean) => ({ page: await getPlaylist(id, personal), personal });
	const mineFirst = madeForYou(id) && signedIn();
	try {
		return await open(mineFirst);
	} catch (e) {
		if (!mineFirst && !signedIn()) throw e;
		return open(!mineFirst).catch(() => Promise.reject(e));
	}
}

/** The next songs of a playlist, after the part(s) loaded ([PlaylistPage.more]); [personal]: one of yours. */
export function getPlaylistPart(id: string, more: string, personal = false): Promise<PlaylistPage> {
	const part = `${encodeURIComponent(id)}?more=${encodeURIComponent(more)}`;
	if (personal) return cached(`me:playlist:${id}:${more}`, () => request(`/api/me/playlists/${part}`));
	return cached(`playlist:${id}:${more}`, () => page(id, `playlists/${part}`));
}

/** The song's lyrics (LRCLIB, or its source's own), or null when nobody has them. */
export function getLyrics(song: Song): Promise<Lyrics | null> {
	const query = new URLSearchParams({
		id: song.id,
		title: song.title,
		artist: song.artists[0]?.name ?? '',
		album: song.album?.name ?? '',
		durationMs: String(song.durationMs)
	});
	const fromHost = (extra = '') =>
		request<Lyrics>(`/api/lyrics?${query}${extra}`).catch((e: unknown) => {
			if (e instanceof ApiRequestError && e.status === 404) return null;
			throw e;
		});
	return cached(`lyrics:${song.id}`, async () => {
		// The host looks on LRCLIB (not YouTube) and then asks YouTube Music; with your own module
		// that second part is asked here. Timed lyrics win, as on the host (LyricsLookup.kt).
		if (song.podcast || !song.id.startsWith('ytm:') || !fromOwnModule('page', song.id)) return fromHost();
		const lrclib = await fromHost('&from=lrclib').catch(() => null);
		if (lrclib?.synced) return lrclib;
		let own: Lyrics | null;
		try {
			own = await askOwnModule<Lyrics>(`songs/${encodeURIComponent(song.id)}/lyrics`);
		} catch (e) {
			if (!(e instanceof ModuleError && e.code === 'not_found')) return fromHost();
			own = null;
		}
		return own?.synced ? own : (lrclib ?? own);
	});
}

export function getPodcast(id: string): Promise<PodcastPage> {
	return cached(`podcast:${id}`, () => page(id, `podcasts/${encodeURIComponent(id)}`));
}

/** A podcast as you (your YouTube Music): whether you're subscribed ([PodcastPage.saved]). */
export function getMyPodcast(id: string): Promise<PodcastPage> {
	return request(`/api/me/podcasts/${encodeURIComponent(id)}`);
}

/** Subscribes to a podcast (adds it to your YouTube Music library), or unsubscribes. Library and Home change with it. */
export async function setPodcastSaved(id: string, saved: boolean): Promise<void> {
	await request<null>(`/api/me/podcasts/${encodeURIComponent(id)}/saved`, { method: 'PUT', body: JSON.stringify({ saved } satisfies PodcastSavedRequest) });
	forgetPersonal();
}

/** Suggestions for the home page: quick picks, new releases, mixes (yours, with your YouTube Music). */
/** YouTube Music's genres (Explore → Moods & genres). */
export const getGenres = (): Promise<GenreList> => cached('genres', () => request<GenreList>('/api/genres'));

/** A genre's page: its playlists. */
export const getGenre = (id: string): Promise<HomePage> => cached(`genre:${id}`, () => request<HomePage>(`/api/genres/${encodeURIComponent(id)}`));

export async function getHome(): Promise<HomePage> {
	// Not known yet whether it's yours (first start): wait for the host's answer, not long.
	if (!answered && !youtubeFrom && moduleUsable()) await Promise.race([signInKnown, new Promise((done) => setTimeout(done, ANSWER_WAIT_MS))]);
	const path = youtubeFrom ? '/api/me/home' : `/api/home${refreshHome ? '?fresh=1' : ''}`;
	const forced = refreshHome;
	// Your own module keeps no Home of its own: always a new one, kept here as set in Settings → Home.
	return cached('home', () => sinceLast('home', forced, () => lookUp('home', undefined, 'home', () => request<HomePage>(path)).finally(() => (refreshHome = false))));
}

// The last Home and library are kept in this browser: they show right away, and new ones are
// only loaded once they're older than set in Settings → Home (or when you pull down).
type Last = 'home' | 'me:library';
type Kept = { at: number; page: HomePage };
const lastKey = (key: Last) => `ytmp.last.${youtubeFrom?.server ?? ''}:${key}`;

function kept(key: Last): Kept | null {
	try {
		const value = JSON.parse(read(lastKey(key)) ?? 'null') as Kept | HomePage | null;
		// Kept before they had a time: as old as can be.
		return value && 'sections' in value ? { at: 0, page: value } : value;
	} catch {
		return null;
	}
}

/** The [key] page as it was last loaded here (null: never, or since signing out). */
export function lastSeen<T extends HomePage>(key: Last): T | null {
	const page = (kept(key)?.page as T | undefined) ?? null;
	return page && key === 'me:library' ? withoutDeleted(page) : page;
}

/** The kept [key] page while it's new enough (and not [forced]); else [load]s a new one and keeps that. */
async function sinceLast<T extends HomePage>(key: Last, forced: boolean, load: () => Promise<T>): Promise<T> {
	const last = kept(key);
	const wait = settings.homeRefresh.value * 60_000;
	if (last && !forced && (wait === 0 || Date.now() - last.at < wait)) return last.page as T;
	const page = await load();
	write(lastKey(key), JSON.stringify({ at: Date.now(), page } satisfies Kept));
	return page;
}

let refreshLibrary = false;

/** Your library changed (or you pulled it down): load it again next time (the kept one shows meanwhile). */
export function forgetLibrary(): void {
	cache.delete('me:library');
	cache.delete('me:playlist:LM');
	refreshLibrary = true;
	libraryChanged();
}

/**
 * Your YouTube Music comes from your own server ([server], with a [token] just for that), not
 * from this host: a room on someone else's phone or server. Null: from this host, as usual.
 */
let youtubeFrom: { server: string; token: string; personalize?: boolean } | null = null;
export function useYoutubeFrom(remote: { server: string; token: string; personalize?: boolean } | null): void {
	if (remote?.server === youtubeFrom?.server && remote?.token === youtubeFrom?.token && remote?.personalize === youtubeFrom?.personalize) return;
	youtubeFrom = remote;
	forgetPersonal();
	cache.delete('home');
}

/** The server your YouTube Music comes from, when that's not this host (see [useYoutubeFrom]). */
export const youtubeSource = (): string | null => youtubeFrom?.server ?? null;

/**
 * Where your YouTube Music likes are (`/api/me/likes`), for the app's home screen widget: this
 * host, or your server after [useYoutubeFrom], and the token that works there.
 */
export function likesAccess(): { base: string; token: string | null } {
	return youtubeFrom ? { base: youtubeFrom.server, token: youtubeFrom.token } : { base: location.origin, token: identity.token ?? null };
}

/** Your YouTube Music sign-in on this host (or, after [useYoutubeFrom], on your server). */
export function getYoutubeAccount(): Promise<YoutubeAccountStatus> {
	return request('/api/me/youtube');
}

export async function setYoutubeHistory(history: YoutubeHistory): Promise<void> {
	await request<null>('/api/me/youtube/history', { method: 'PUT', body: JSON.stringify({ history } satisfies YoutubeHistorySetting) });
}

export async function setYoutubePersonalize(on: boolean): Promise<void> {
	await request<null>('/api/me/youtube/personalize', { method: 'PUT', body: JSON.stringify({ on } satisfies YoutubePersonalizeSetting) });
}

/** On a server: keep this YouTube Music sign-in (cookies, or text that contains them) in your account. */
export function signInToYoutube(cookie: string): Promise<YoutubeAccount> {
	return request('/api/me/youtube', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ cookie } satisfies YoutubeSignInRequest) });
}

export async function signOutOfYoutube(): Promise<void> {
	await request<null>('/api/me/youtube', { method: 'DELETE' });
	forgetPersonal();
}

/** Your playlists (Liked music first) and podcasts in YouTube Music. */
/** The local music this host reaches (a Raspberry Pi's music folder, the music on the hosting phone). */
export function getLocalLibraries(fresh = false): Promise<LocalLibraries> {
	if (fresh) cache.delete('local');
	return cached('local', () => request('/api/local'));
}

/**
 * Library [id]'s page from the host with its tag, or null when it is still the one tagged [etag]
 * (the host answers "not modified" without sending it again). See localPages.ts.
 */
export async function getLocalLibraryIfChanged(id: string, etag: string | null): Promise<{ page: LocalLibraryPage; etag: string | null } | null> {
	if (isComputerLibrary(id)) return { page: await computerLibraryPage(id), etag: null };
	const headers = new Headers();
	if (identity.token) headers.set('Authorization', `Bearer ${identity.token}`);
	if (etag) headers.set('If-None-Match', etag);
	const response = await fetch(`/api/local/${encodeURIComponent(id)}`, { headers, cache: 'no-store' });
	if (response.status === 304) return null;
	const page = await answer<LocalLibraryPage>(response);
	return { page, etag: response.headers.get('ETag') };
}

export function getLibrary(): Promise<HomePage> {
	const forced = refreshLibrary;
	// YouTube Music can still list a playlist you just deleted: it stays away here.
	return cached('me:library', () => sinceLast('me:library', forced, () => request<HomePage>('/api/me/library').finally(() => (refreshLibrary = false)))).then((page) => withoutDeleted(page));
}

/** Your thumbs on a song in YouTube Music: up (liked), down (disliked), or neither. */
export function getRating(songId: string): Promise<LikeStatus> {
	return request<LikeStatus>(`/api/me/likes/${encodeURIComponent(songId)}`);
}

export async function setRating(songId: string, rating: LikeStatus): Promise<void> {
	await request<null>(`/api/me/likes/${encodeURIComponent(songId)}`, {
		method: 'PUT',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify(rating satisfies LikeStatus)
	});
	cache.delete('me:playlist:LM');
}

// Your own playlists (PlaylistPage.owned): remove songs, move one, rename, delete.

export async function removeFromPlaylist(playlistId: string, items: PlaylistItemRef[]): Promise<void> {
	await request<null>(`/api/me/playlists/${encodeURIComponent(playlistId)}/remove`, {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ items } satisfies RemovePlaylistItemsRequest)
	});
	cache.delete(`me:playlist:${playlistId}`);
}

/** [itemId] goes right before [beforeItemId] (null: to the end). */
export async function movePlaylistItem(playlistId: string, itemId: string, beforeItemId: string | null): Promise<void> {
	await request<null>(`/api/me/playlists/${encodeURIComponent(playlistId)}/move`, {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ itemId, beforeItemId } satisfies MovePlaylistItemRequest)
	});
	cache.delete(`me:playlist:${playlistId}`);
}

export async function renamePlaylist(playlistId: string, title: string): Promise<void> {
	await request<null>(`/api/me/playlists/${encodeURIComponent(playlistId)}`, {
		method: 'PUT',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ title } satisfies RenamePlaylistRequest)
	});
	cache.delete(`me:playlist:${playlistId}`);
	forgetLibrary();
}

export async function deletePlaylist(playlistId: string): Promise<void> {
	await request<null>(`/api/me/playlists/${encodeURIComponent(playlistId)}`, { method: 'DELETE' });
	cache.delete(`me:playlist:${playlistId}`);
	playlistDeleted(playlistId);
	forgetLibrary();
}

/** Your own playlists, to save songs to. */
/** Your own playlists, each once: YouTube Music can list one twice (and a list showing it twice crashes the page). */
export async function getMyPlaylists(): Promise<PlaylistSummary[]> {
	const all = (await request<MyPlaylists>('/api/me/playlists')).playlists;
	return all.filter((p, i) => all.findIndex((q) => q.id === p.id) === i);
}

export async function saveToPlaylist(playlistId: string, songIds: string[]): Promise<void> {
	await request<null>(`/api/me/playlists/${encodeURIComponent(playlistId)}/songs`, {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ songIds } satisfies SaveSongsRequest)
	});
	cache.delete(`me:playlist:${playlistId}`);
}

/** A new private playlist with these songs; returns its ID. */
export async function createPlaylist(title: string, songIds: string[]): Promise<string> {
	const response = await request<CreatePlaylistResponse>('/api/me/playlists', {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({ title, songIds } satisfies CreatePlaylistRequest)
	});
	forgetLibrary();
	return response.id;
}

// --- importing playlists (docs/features/music/importing-playlists.md), on the host with your YouTube Music ---

/**
 * What's in an export (a Spotify data export: the zip, or a JSON from it). Sent in parts of
 * 512 KB: a reverse proxy in front of a server often takes at most 1 MB at once.
 */
export async function readImport(file: File, reader = 'spotify-export'): Promise<ConvertPreview> {
	const upload = Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => (b % 36).toString(36)).join('');
	const parts = Math.max(1, Math.ceil(file.size / IMPORT_PART));
	for (let i = 0; i < parts; i++) {
		try {
			await request<null>(`/api/me/convert/read/part?upload=${upload}&part=${i}`, {
				method: 'POST',
				headers: { 'Content-Type': 'application/octet-stream' },
				body: file.slice(i * IMPORT_PART, (i + 1) * IMPORT_PART)
			});
		} catch (e) {
			// A host from before parts: the whole file at once, as it used to be.
			if (i === 0 && e instanceof ApiRequestError && (e.status === 404 || e.status === 405)) {
				return request(`/api/me/convert/read?reader=${encodeURIComponent(reader)}`, { method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: file });
			}
			throw e;
		}
	}
	return request(`/api/me/convert/read?reader=${encodeURIComponent(reader)}&upload=${upload}`, { method: 'POST' });
}
const IMPORT_PART = 512 * 1024;

/** What's in a public Spotify playlist or album, by its link. */
export function readImportLink(url: string): Promise<ConvertPreview> {
	return request('/api/me/convert/read?reader=spotify-link', { method: 'POST', headers: { 'Content-Type': 'text/plain' }, body: url });
}

export function startImport(start: ConvertStartRequest): Promise<ConvertJob> {
	return request('/api/me/convert/jobs', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(start) });
}

export async function getImports(): Promise<ConvertJob[]> {
	return (await request<ConvertJobList>('/api/me/convert/jobs')).jobs;
}

export function getImport(id: string): Promise<ConvertJob> {
	return request(`/api/me/convert/jobs/${encodeURIComponent(id)}`);
}

/** An import's songs, each once; [state]: only those. */
export function getImportItems(id: string, state: ConvertItemState | null, cursor: string | null = null): Promise<ConvertItemPage> {
	const query = new URLSearchParams();
	if (state) query.set('state', state);
	if (cursor) query.set('cursor', cursor);
	return request(`/api/me/convert/jobs/${encodeURIComponent(id)}/items?${query}`);
}

/** This song for one of an import's songs, or leave it out. */
export function pickImportSong(id: string, key: string, pick: ConvertPick): Promise<ConvertItemRow> {
	return request(`/api/me/convert/jobs/${encodeURIComponent(id)}/items/${encodeURIComponent(key)}`, {
		method: 'PUT',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify(pick)
	});
}

export function importAction(id: string, action: 'accept-unsure' | 'pause' | 'resume' | 'cancel'): Promise<ConvertJob> {
	return request(`/api/me/convert/jobs/${encodeURIComponent(id)}/${action}`, { method: 'POST' });
}

/** Takes an import off the list; its playlists stay. */
export async function removeImport(id: string): Promise<void> {
	await request<null>(`/api/me/convert/jobs/${encodeURIComponent(id)}`, { method: 'DELETE' });
}

let refreshHome = false;

/** Pulled down to refresh: load new suggestions, also past the host's cache. */
export function forgetHome(): void {
	cache.delete('home');
	refreshHome = true;
}

/** You asked for new suggestions (pulled down, the logo) and they haven't been asked for yet. */
export const homeRefreshAsked = (): boolean => refreshHome;

/** After signing in or out: the home page, your library and (with your account) search results change. */
export function forgetPersonal(): void {
	for (const key of [...cache.keys()]) {
		if (key === 'home' || key.startsWith('me:') || key.startsWith('search:') || key.startsWith('suggest:')) cache.delete(key);
	}
	for (const key of ['home', 'me:library'] as Last[]) write(lastKey(key), 'null');
}

const pages = { artist: getArtist, album: getAlbum, playlist: getPlaylist, podcast: getPodcast };

/** Starts loading a page you're likely to open (hovering it), so it opens instantly. */
export function prefetch(kind: keyof typeof pages, id: string): void {
	pages[kind](id).catch(() => {});
}

/**
 * Tells the host about a playback problem on this device (a link that stopped working, long
 * buffering), for its log. Best effort: never fails.
 */
export function reportProblem(message: string, room?: string): void {
	// With your account: accounts-only servers turn away anything without one.
	const headers: Record<string, string> = { 'Content-Type': 'application/json' };
	if (identity.token) headers['Authorization'] = `Bearer ${identity.token}`;
	fetch('/api/log', { method: 'POST', headers, body: JSON.stringify({ message, room }), keepalive: true }).catch(() => {});
}

/** A song made into a file to keep by the host (docs/implementation/sources/downloads.md): its bytes and Content-Disposition. */
export async function downloadFile(song: Song): Promise<{ blob: Blob; disposition: string | null }> {
	const headers: Record<string, string> = { 'Content-Type': 'application/json' };
	if (identity.token) headers['Authorization'] = `Bearer ${identity.token}`;
	const response = await fetch('/api/download', { method: 'POST', headers, body: JSON.stringify(song) });
	if (!response.ok) await answer(response);
	return { blob: await response.blob(), disposition: response.headers.get('Content-Disposition') };
}

// --- the song cache of the phone this page is on, or of the desktop app's computer (Settings → Song cache) ---

/** The cache's own host: the phone's page itself, or the desktop app's host on this computer. */
async function cacheRequest<T>(path: string, init?: RequestInit): Promise<T> {
	const host = onComputer() ? desktopApp()?.host : null;
	return host ? answer<T>(await fetch(host + path, init)) : request<T>(path, init);
}

export function getSongCache(): Promise<SongCacheStatus> {
	return cacheRequest('/api/cache');
}

export function setSongCache(settings: SongCacheSettings): Promise<SongCacheStatus> {
	return cacheRequest('/api/cache', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(settings) });
}

/** The phone's own page: shows the phone to your computer for 10 minutes (*Send songs to my computer*). */
export async function showToComputer(): Promise<void> {
	await request<unknown>('/api/cache/songs/show', { method: 'POST' });
}

export function clearSongCache(): Promise<SongCacheStatus> {
	return cacheRequest('/api/cache/clear', { method: 'POST' });
}

/** A Google Takeout export (the zip, or the watch history in it): its YouTube Music plays, for the song cache. */
export function importTakeout(file: File): Promise<SongCacheStatus> {
	return cacheRequest('/api/cache/takeout', { method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: file });
}

export function forgetTakeout(): Promise<SongCacheStatus> {
	return cacheRequest('/api/cache/takeout', { method: 'DELETE' });
}

/** The playlists kept offline, the most played ones and the ones that are all here (docs/implementation/sources/song-cache.md#playlists-offline). */
export function getOfflinePlaylists(): Promise<OfflinePlaylists> {
	return cacheRequest('/api/cache/playlists');
}

/** Keeps a playlist offline on the phone or computer (its songs come in and stay), or stops. */
export function keepPlaylist(keep: KeepPlaylistRequest): Promise<OfflinePlaylists> {
	return cacheRequest('/api/cache/playlists/keep', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(keep) });
}

/** Which Takeout songs [rules] would keep (a song that fits several, once). */
export function previewTakeout(rules: TakeoutRule[]): Promise<TakeoutPreview> {
	return cacheRequest('/api/cache/takeout/preview', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ rules }) });
}

export function getDownloadQueue(): Promise<DownloadItems> {
	return request('/api/cache/downloads');
}

export function downloadAction(action: 'cancel' | 'retry' | 'now', songId: string): Promise<DownloadItems> {
	return request(`/api/cache/downloads/${action}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ songId }) });
}

export function getUnmatchedSongs(): Promise<UnmatchedSongs> {
	return request('/api/cache/local/unmatched');
}

export function recheckLocalSongs(): Promise<SongCacheStatus> {
	return request('/api/cache/local/recheck', { method: 'POST' });
}

export function forgetLocalSongs(): Promise<SongCacheStatus> {
	return request('/api/cache/local/forget', { method: 'POST' });
}

export function linkLocalSong(link: LocalLinkRequest): Promise<SongCacheStatus> {
	return request('/api/cache/local/link', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(link) });
}

/** Audio streamed through the host, for when the direct stream URL doesn't work. */
export function proxiedAudioUrl(songId: string): string {
	return `/api/audio/${encodeURIComponent(songId)}`;
}
