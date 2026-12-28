// The desktop app's music and song cache on this computer (docs/implementation/apps/desktop-app.md#music-and-songs-on-this-computer-).
// The app's own host keeps them (desktop/host/: the same host code as the phone's, without
// rooms); the window reaches it at the app's `ytmphost` address and plays from there, so they
// never go through the server, unless the server asks for a song another player in the room
// needs ([watchForRequests]).
import type { AlbumPage, ArtistPage, LocalLibraries, LocalLibraryPage, LocalLibrarySummary, Song, SongCacheStatus } from './protocol.gen';
import { desktopApp } from './ownModule.svelte';
import { authServer, session } from './account';
import { ApiRequestError } from './api';

export interface ComputerStatus {
	libraryId: string;
	/** The song cache's songs as a library ("Cached on this computer"); missing from an older app's host. */
	cacheLibraryId?: string;
	cacheMb: number;
	cacheSongs: number;
	cacheBytes: number;
	music: boolean;
	folders: { path: string; name: string }[];
	musicSongs: number;
	scanning: boolean;
}

interface MusicStatus {
	music: boolean;
	folders: { path: string; name: string }[];
	songs: number;
	scanning: boolean;
	libraryId: string;
	cacheLibraryId?: string;
}

/** Songs longer than this (mixes, whole concerts) aren't kept, like on the phone. */
const MAX_CACHED_MS = 60 * 60 * 1000;
const MB = 1024 * 1024;

/** This computer's music and cache; null until asked (and always outside a desktop app that has them). */
export const computer = $state({
	status: null as ComputerStatus | null,
	/** Where the audio player loads this computer's songs on Linux ([computerAudio]); null: not known (or an older app). */
	audio: null as { base: string; key: string } | null
});

/** The desktop app has its own host (0.46 on: older apps don't). */
export function onComputer(): boolean {
	return !!desktopApp()?.host;
}

async function ask<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
	const host = desktopApp()?.host;
	if (!host) throw new Error('Only in the desktop app');
	const response = await fetch(host + path, {
		method,
		headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
		body: body === undefined ? undefined : JSON.stringify(body)
	});
	const text = await response.text();
	const parsed = (() => {
		try {
			return JSON.parse(text);
		} catch {
			return null;
		}
	})();
	if (!response.ok) throw new Error(parsed?.error?.message ?? `this computer's host answered ${response.status}`);
	return parsed as T;
}

function combine(music: MusicStatus, cache: SongCacheStatus): ComputerStatus {
	return {
		libraryId: music.libraryId,
		cacheLibraryId: music.cacheLibraryId,
		cacheMb: Math.round(cache.maxBytes / MB),
		cacheSongs: cache.songs,
		cacheBytes: cache.bytes,
		music: music.music,
		folders: music.folders,
		musicSongs: music.songs,
		scanning: music.scanning
	};
}

export async function loadComputer(): Promise<ComputerStatus | null> {
	if (!onComputer()) return null;
	try {
		const [music, cache, audio] = await Promise.all([
			ask<MusicStatus>('/api/desktop/music'),
			ask<SongCacheStatus>('/api/cache'),
			desktopApp()?.platform === 'linux' ? ask<{ base: string; key: string }>('/api/desktop/audio-address').catch(() => null) : null
		]);
		computer.audio = audio;
		computer.status = combine(music, cache);
		watchForRequests();
		void passYoutube();
		void passAccount();
	} catch {
		// The host is starting: the settings ask again.
	}
	return computer.status;
}

/**
 * Your YouTube Music sign-in (on your server account) to this computer's host, for the song
 * cache's recent likes, history and playlists offline (Settings → Song cache). None there: the
 * host forgets its copy. The server not answering: it keeps what it has.
 */
async function passYoutube(): Promise<void> {
	if (!session.current?.sessionToken) return;
	let cookie: string | null;
	try {
		cookie = await authServer.youtubeCookie();
	} catch (e) {
		if (!(e instanceof ApiRequestError) || e.status !== 404) return;
		cookie = null;
	}
	await ask('/api/desktop/youtube', 'PUT', { cookie }).catch(() => {});
}

/**
 * Your login on your server to this computer's host (a host token for the server's own address),
 * for its copy of your song graph and the genres your devices share (like the phone). Only from
 * your server's own pages (a phone's page has no login there); a token lasts 30 days and a new
 * one comes each start.
 */
async function passAccount(): Promise<void> {
	if (!session.current?.sessionToken) return;
	try {
		const { token, expiresAt } = await authServer.hostToken(location.origin);
		await ask('/api/desktop/account', 'PUT', { server: location.origin, token, expiresAt });
	} catch {
		// The server or an older host: asked again next time.
	}
}

export async function changeComputer(changes: { cacheMb?: number; music?: boolean; folders?: string[] }): Promise<void> {
	if (changes.cacheMb !== undefined) await ask<SongCacheStatus>('/api/cache', 'PUT', { maxBytes: changes.cacheMb * MB });
	if (changes.music !== undefined || changes.folders !== undefined) await ask<MusicStatus>('/api/desktop/music', 'PUT', { music: changes.music, folders: changes.folders });
	await loadComputer();
}

export async function clearComputerCache(): Promise<void> {
	await ask('/api/cache/clear', 'POST');
	await loadComputer();
}

export async function rescanComputer(): Promise<void> {
	await ask('/api/desktop/music/rescan', 'POST');
	await loadComputer();
}

/** The system's folder picker; the folder joins the music on this computer. */
export async function addComputerFolder(): Promise<void> {
	const path = await desktopApp()?.pickFolder?.();
	if (!path) return;
	const folders = computer.status?.folders.map((f) => f.path) ?? [];
	await changeComputer({ folders: [...folders, path], music: true });
}

export async function removeComputerFolder(path: string): Promise<void> {
	await changeComputer({ folders: (computer.status?.folders ?? []).map((f) => f.path).filter((p) => p !== path) });
}

const musicOn = () => !!computer.status?.music && (computer.status.folders.length ?? 0) > 0;

/**
 * The Local tab's libraries on this computer: its music (when that's on) and the song cache's
 * songs ("Cached on this computer"), each once it has songs.
 */
export async function computerLibraries(): Promise<LocalLibrarySummary[]> {
	if (!onComputer()) return [];
	if (!computer.status) await loadComputer();
	const status = computer.status;
	if (!status) return [];
	const wanted = [musicOn() ? status.libraryId : null, status.cacheLibraryId].filter((id): id is string => !!id);
	if (!wanted.length) return [];
	try {
		const { libraries } = await ask<LocalLibraries>('/api/local');
		return wanted.flatMap((id) => libraries.filter((l) => l.id === id && l.songCount > 0));
	} catch {
		return [];
	}
}

export const isComputerLibrary = (id: string) => !!computer.status && (id === computer.status.libraryId || id === computer.status.cacheLibraryId);
export const computerLibraryPage = (id: string) => ask<LocalLibraryPage>(`/api/local/${encodeURIComponent(id)}`);

/** A song, album or artist of this computer's music or its cached songs (not another computer's). */
export function isMine(id: string | null | undefined): boolean {
	const device = desktopApp()?.device?.id;
	return !!device && !!id && (id.startsWith(`local:dev-${device}:`) || id.startsWith(`local:dev-${device}-cache:`));
}

export const computerAlbum = (id: string) => ask<AlbumPage>(`/api/albums/${encodeURIComponent(id)}`);
export const computerArtist = (id: string) => ask<ArtistPage>(`/api/artists/${encodeURIComponent(id)}`);

/** A YouTube Music song the song cache takes (it's on, music, at most an hour). */
function cacheTakes(song: Song): boolean {
	return (computer.status?.cacheMb ?? 0) > 0 && song.id.startsWith('ytm:') && !song.podcast && song.durationMs <= MAX_CACHED_MS;
}

/** This computer has [song], or its song cache takes it as it plays. */
const playsHere = (song: Song): boolean => isMine(song.id) || cacheTakes(song);

/**
 * Where this computer plays [song] from itself, or null: a song of its own music, or (with the
 * song cache on) a YouTube Music song, which the cache keeps as it plays. For an audio element
 * only: on Linux those can't load the app's `ytmphost://` address (WebKitGTK hands audio to
 * GStreamer, which doesn't know it), so there the app's host itself; an older app doesn't say
 * where that is, and then its songs play the usual way.
 */
export function computerAudio(song: Song): string | null {
	const app = desktopApp();
	if (!app?.host || !playsHere(song)) return null;
	const id = encodeURIComponent(song.id);
	if (app.platform !== 'linux') return `${app.host}/api/audio/${id}`;
	return computer.audio && `${computer.audio.base}${id}?key=${computer.audio.key}`;
}

/**
 * [song] comes next: has the song cache fetch it now, by asking for its start. Through the
 * app's own address: a `fetch` to the host itself is blocked on an https page (WebKitGTK).
 */
export async function fetchAhead(song: Song): Promise<void> {
	const host = desktopApp()?.host;
	if (!host || !song.id.startsWith('ytm:')) return;
	await tellComputer(song, 'known');
	await fetch(`${host}/api/audio/${encodeURIComponent(song.id)}`, { headers: { Range: 'bytes=0-1' } }).catch(() => {});
}

/**
 * Before the window asks for [song]'s audio: the cache hears about it (`started`: it plays now
 * and counts as a play; `known`: it's next), so the request fills the cache. For `started`: true
 * when the song is on this computer already (its own music, or the cache has it), false when
 * this computer's module looks it up now (the cache keeps it as it plays), null when unknown (an
 * older app's host doesn't say).
 */
export async function tellComputer(song: Song, how: 'started' | 'known'): Promise<boolean | null> {
	if (isMine(song.id)) return true;
	if (!cacheTakes(song)) return null;
	const answer = await ask<{ here?: boolean } | null>(`/api/desktop/${how}`, 'POST', song).catch(() => null);
	return typeof answer?.here === 'boolean' ? answer.here : null;
}

let watching = false;

/**
 * While the music on this computer is on: the server says when another player in a room needs
 * one of its songs (it asks no sooner), and this computer's host sends that one file.
 */
function watchForRequests(): void {
	const app = desktopApp();
	if (watching || !app?.device || !musicOn()) return;
	watching = true;
	void (async () => {
		const { id, secret } = app.device!;
		let wait = 1000;
		while (musicOn()) {
			try {
				const response = await fetch(`/api/devices/${id}/wanted`, { headers: { 'X-Device-Secret': secret } });
				if (!response.ok) throw new Error(`the server answered ${response.status}`);
				wait = 1000;
				const { songs } = (await response.json()) as { songs: string[] };
				for (const songId of songs) {
					const url = new URL(`/api/devices/${id}/songs/${encodeURIComponent(songId)}`, location.href).href;
					ask('/api/desktop/upload', 'POST', { songId, url, secret }).catch((e: Error) => console.warn(`sending ${songId}: ${e.message}`));
				}
			} catch {
				// An older server, or no connection: ask again a little later.
				await new Promise((r) => setTimeout(r, wait));
				wait = Math.min(wait * 2, 60_000);
			}
		}
		watching = false;
	})();
}
