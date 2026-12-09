// The Local tab's settings, and whether it has anything to show.
import { getLocalLibraries } from './api';
import { computerLibraries } from './computer.svelte';
import { nativeBridge } from './native';
import type { LocalGroup, LocalLibrarySummary, Song } from './protocol.gen';
import { settings } from './settings.svelte';
import { read, write } from './storage';

function readFolders(): { id: string; name: string }[] {
	try {
		return JSON.parse(nativeBridge?.musicFolders?.() ?? '[]');
	} catch {
		return [];
	}
}

/** The libraries as last listed by this host, so the Local tab shows at once (asked again each time). */
const librariesKey = () => (typeof location === 'undefined' ? null : `ytmp.localLibraries|${location.origin}`);

function keptLibraries(): LocalLibrarySummary[] | null {
	const key = librariesKey();
	try {
		const kept = key ? (JSON.parse(read(key) ?? 'null') as LocalLibrarySummary[] | null) : null;
		return Array.isArray(kept) ? kept : null;
	} catch {
		return null;
	}
}

export const local = $state({
	/** The app shows the music on this phone (in rooms on this phone). */
	phone: nativeBridge?.phoneMusic?.() ?? false,
	/** Folders picked as music on this phone (for music the phone's own scan doesn't know). */
	folders: readFolders(),
	/** Android's own music scan is used for the music on this phone. */
	scan: nativeBridge?.mediaScan?.() ?? true,
	/** The libraries this host has that are switched on here; null until asked. */
	libraries: keptLibraries()
});

export type LocalChip = 'playlists' | 'albums' | 'artists' | 'songs' | 'genres' | 'folders';
export const LOCAL_CHIPS: LocalChip[] = ['playlists', 'albums', 'artists', 'songs', 'genres', 'folders'];

type Place = { chip: LocalChip; query: string; library: string | null; scrollTop: number; songsShown: number };
const START: Place = { chip: 'albums', query: '', library: null, scrollTop: 0, songsShown: 0 };

function savedPlace(): Place {
	try {
		const p = JSON.parse(read('ytmp.localPlace') ?? 'null') as Partial<Place> | null;
		if (!p || !LOCAL_CHIPS.includes(p.chip as LocalChip)) return { ...START };
		return {
			chip: p.chip as LocalChip,
			query: typeof p.query === 'string' ? p.query : '',
			library: typeof p.library === 'string' ? p.library : null,
			scrollTop: typeof p.scrollTop === 'number' ? p.scrollTop : 0,
			songsShown: typeof p.songsShown === 'number' ? p.songsShown : 0
		};
	} catch {
		return { ...START };
	}
}

/**
 * Where you were in the Local tab: the library, the chip, the search, how far you scrolled and
 * how many songs were loaded. Back always returns there; with [remember] (Settings → Local
 * music) the tab opens there too, also after the app was closed.
 */
export const localPlace = $state({ remember: read('ytmp.localRemember') !== '0', ...(read('ytmp.localRemember') !== '0' ? savedPlace() : START) });

$effect.root(() => {
	$effect(() => {
		const { remember, ...place } = localPlace;
		if (remember) write('ytmp.localPlace', JSON.stringify(place));
	});
});

export function setLocalRemember(on: boolean): void {
	localPlace.remember = on;
	write('ytmp.localRemember', on ? '1' : '0');
}

/** The Local tab from the start: albums, no search, at the top. */
export function forgetLocalPlace(): void {
	Object.assign(localPlace, START);
}

/** Show the music on the network (a Raspberry Pi's): one of your settings (settings.svelte.ts). */
export function setLocalNetwork(on: boolean): void {
	settings.localNetwork.set(on);
	void loadLocal();
}

/** Switches the music on this phone on or off (Android asks once); null, or why it can't. */
export function setPhoneMusic(on: boolean): Promise<string | null> {
	const bridge = nativeBridge;
	if (!bridge?.setPhoneMusic) return Promise.resolve('Only in the app');
	return new Promise((resolve) => {
		window.__ytmpNative = {
			...window.__ytmpNative,
			onPhoneMusic: (now, error) => {
				local.phone = now;
				void loadLocal(true);
				resolve(error);
			}
		};
		bridge.setPhoneMusic!(on);
	});
}

/** Asks the host which local music it has (the bottom bar shows Local when there's some). */
export async function loadLocal(fresh = false): Promise<void> {
	try {
		const [asked, mine] = await Promise.all([getLocalLibraries(fresh).then((l) => l.libraries, () => null), computerLibraries()]);
		const all = asked ?? [];
		// The phone's own music and its cached songs always; music on the network when that's on;
		// the music and cached songs on this computer (the desktop app) first.
		// On this computer's own page (offline) the host lists them too: once.
		local.libraries = [...mine, ...all.filter((l) => !mine.some((m) => m.id === l.id) && (l.kind === 'mpd' ? settings.localNetwork.value : true))];
		const key = librariesKey();
		// Only what the host said: not reaching it now keeps the list from last time for next time.
		if (key && asked) write(key, JSON.stringify(local.libraries));
	} catch {
		local.libraries = [];
	}
}

const inside = (folder: string, path: string) => path === '' || folder === path || folder.startsWith(path + '/');

/** The folders right inside [path] ("" is the top) with songs in them or deeper, and how many. */
export function subfolders(folders: LocalGroup[], path: string): { path: string; name: string; songs: number }[] {
	const found = new Map<string, number>();
	for (const folder of folders) {
		if (folder.name === path || !inside(folder.name, path)) continue;
		const name = folder.name.slice(path ? path.length + 1 : 0).split('/')[0];
		found.set(name, (found.get(name) ?? 0) + folder.songs.length);
	}
	return [...found].map(([name, songs]) => ({ path: path ? `${path}/${name}` : name, name, songs }));
}

/** Every song in folder [path] and the folders inside it, as places in the library's songs. */
export function songsUnder(folders: LocalGroup[], path: string): number[] {
	return folders.filter((f) => inside(f.name, path)).flatMap((f) => f.songs);
}

/** Opens the folder picker; the list updates when it is back. */
export function addMusicFolder(): void {
	if (!nativeBridge?.addMusicFolder) return;
	window.__ytmpNative = {
		...window.__ytmpNative,
		onMusicFolders: (folders) => {
			musicSourcesChanged(folders);
		}
	};
	nativeBridge.addMusicFolder();
}

export function removeMusicFolder(id: string): void {
	if (!nativeBridge?.removeMusicFolder) return;
	window.__ytmpNative = {
		...window.__ytmpNative,
		onMusicFolders: (folders) => {
			musicSourcesChanged(folders);
		}
	};
	nativeBridge.removeMusicFolder(id);
}

function musicSourcesChanged(folders: { id: string; name: string }[]): void {
	local.folders = folders;
	local.phone = nativeBridge?.phoneMusic?.() ?? local.phone;
	local.scan = nativeBridge?.mediaScan?.() ?? local.scan;
	void loadLocal(true);
}

/** Switches Android's own music scan on or off (it may ask for permission). */
export function setMediaScan(on: boolean): void {
	if (!nativeBridge?.setMediaScan) return;
	window.__ytmpNative = { ...window.__ytmpNative, onMusicFolders: musicSourcesChanged };
	nativeBridge.setMediaScan(on);
}

/**
 * A Local playlist's songs in playlist order: the ones here ([songs]) with the ones not on this
 * device ([missing], each at its place [missingAt] in the whole playlist) between them, and which are away.
 */
export function withMissing(songs: Song[], missing: Song[], missingAt: number[]): { songs: Song[]; away: boolean[] } {
	const out: Song[] = [];
	const away: boolean[] = [];
	let here = 0;
	let gone = 0;
	while (here < songs.length || gone < missing.length) {
		if (gone < missing.length && (missingAt[gone] === out.length || here >= songs.length)) {
			out.push(missing[gone++]);
			away.push(true);
		} else {
			out.push(songs[here++]);
			away.push(false);
		}
	}
	return { songs: out, away };
}
