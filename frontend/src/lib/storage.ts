// Small things remembered in this browser. Storage can be unavailable (private mode),
// so every access is wrapped and falls back to "nothing saved".

export function read(key: string): string | null {
	try {
		return localStorage.getItem(key);
	} catch {
		return null;
	}
}

export function write(key: string, value: string): void {
	try {
		localStorage.setItem(key, value);
	} catch {
		// Not saved; the app still works.
	}
}

function remove(key: string): void {
	try {
		localStorage.removeItem(key);
	} catch {
		// Nothing saved anyway.
	}
}

const code = (roomCode: string) => roomCode.toUpperCase();

/** How far the phone's Back button goes in a room: its home page, or out to the room list. */
export type BackLimit = 'home' | 'rooms';

/** When headphones are unplugged or Bluetooth disconnects (the app). */
export type HeadphonesAction = 'pause' | 'stop' | 'keep';
/** How the dislike button in the player bar looks. */
export type DislikeButton = 'normal' | 'dim' | 'hidden';
/** Swiping up on the full player's tabs opens the tab under the finger, or always Up next. */
export type SwipeOpens = 'tab' | 'upnext';
/** Which comes first in the full player's tabs: Up next (like YTM) or Related. */
export type TabOrder = 'upnext' | 'related';
/** The full player's Related tab: fitted to you (your YouTube Music account and the song graph), or plain YouTube Music similar songs. */
export type RelatedFrom = 'yours' | 'plain';
/** The full player on a screen taller than wide (a monitor turned upright): the art above Up next, or next to it. */
export type TallPlayer = 'stacked' | 'side';
/** How the room is cleared (song, queue and autoplay): a button above Up next, swiping the mini player down, or both. */
export type ClearRoomBy = 'button' | 'swipe' | 'both';
/** Where swiping sideways skips to the next song (left) or back (right), like YTM: the mini player, the art in the full player, both, or neither. */
export type SwipeSkips = 'both' | 'mini' | 'art' | 'off';
export type ImageQuality = 'high' | 'low';
export type VideoArt = 'crop' | 'fit';
/** Big pictures first show a small one: 120 px (small), 60 px (tiny, fastest), or not (off). */
export type SmallFirst = 'small' | 'tiny' | 'off';
/** The songs a long list shows at a time: 100, 300 or 1000, or a number typed in between these. */
export const PAGE_SIZES = { min: 10, max: 5000 };
/** A YouTube Music module on this computer, to get stream links from your own internet connection. Switched off: kept, not used. */
export type OwnModule = { url: string; key: string; on: boolean };
/** Where a browser plays a song from: the room's link, your own module, or through the host. */
export type SongSource = 'direct' | 'own' | 'host';
/**
 * Not chosen: your own module first wherever there is one (skipped when there isn't), so the
 * room's host needn't look songs up for you (see OwnLookups); in the desktop app that's what
 * its module is for (every YouTube request from this computer).
 */
export const SONG_SOURCES: readonly SongSource[] = ['own', 'direct', 'host'];

function pick<T extends string>(key: string, options: readonly T[], fallback: T): T {
	const value = read(key);
	return options.includes(value as T) ? (value as T) : fallback;
}

export const saved = {
	get displayName() {
		return read('ytmp.name') ?? '';
	},
	set displayName(name: string) {
		write('ytmp.name', name);
	},
	guestToken: (roomCode: string) => read(`ytmp.guest.${code(roomCode)}`),
	setGuestToken: (roomCode: string, token: string) => write(`ytmp.guest.${code(roomCode)}`, token),
	ownerToken: (roomCode: string) => read(`ytmp.owner.${code(roomCode)}`),
	setOwnerToken: (roomCode: string, token: string) => write(`ytmp.owner.${code(roomCode)}`, token),
	forgetOwnerToken: (roomCode: string) => {
		try {
			localStorage.removeItem(`ytmp.owner.${code(roomCode)}`);
		} catch {
			// Nothing saved anyway.
		}
	},
	/** The room's code changed: what's saved for it here goes along (the old code still leads to it). */
	renameRoom: (from: string, to: string) => {
		for (const kind of ['guest', 'owner', 'soloOff']) {
			const value = read(`ytmp.${kind}.${code(from)}`);
			if (value === null) continue;
			if (read(`ytmp.${kind}.${code(to)}`) === null) write(`ytmp.${kind}.${code(to)}`, value);
			remove(`ytmp.${kind}.${code(from)}`);
		}
	},
	/** Codes of the rooms made in this browser (it has their owner tokens). */
	get ownedRooms(): string[] {
		try {
			return Object.keys(localStorage)
				.filter((key) => key.startsWith('ytmp.owner.'))
				.map((key) => key.slice('ytmp.owner.'.length));
		} catch {
			return [];
		}
	},
	/** Keep me out of other people's listening history (sent when joining a room). */
	get hideFromHistory() {
		return read('ytmp.hideFromHistory') === '1';
	},
	set hideFromHistory(on: boolean) {
		write('ytmp.hideFromHistory', on ? '1' : '0');
	},
	get listening() {
		return read('ytmp.listening') === '1';
	},
	set listening(on: boolean) {
		write('ytmp.listening', on ? '1' : '0');
	},
	/** Sync adjustment for this device, in ms (positive = play earlier). */
	get syncOffsetMs() {
		const value = Number(read('ytmp.syncOffset'));
		return Number.isFinite(value) ? value : 0;
	},
	set syncOffsetMs(value: number) {
		write('ytmp.syncOffset', String(value));
	},
	/** You turned "this device" off in this solo room (solo rooms play here by default). */
	soloOff: (roomCode: string) => read(`ytmp.soloOff.${code(roomCode)}`) === '1',
	setSoloOff: (roomCode: string, off: boolean) => write(`ytmp.soloOff.${code(roomCode)}`, off ? '1' : '0'),
	/** Recent searches, newest first. */
	get recentSearches(): string[] {
		try {
			const list = JSON.parse(read('ytmp.recentSearches') ?? '[]');
			return Array.isArray(list) ? list.filter((q) => typeof q === 'string') : [];
		} catch {
			return [];
		}
	},
	set recentSearches(list: string[]) {
		write('ytmp.recentSearches', JSON.stringify(list.slice(0, 20)));
	},
	get volume() {
		const value = Number(read('ytmp.volume'));
		return Number.isFinite(value) && read('ytmp.volume') !== null ? value : 0.8;
	},
	set volume(value: number) {
		write('ytmp.volume', String(value));
	},
	/** Back at a room's home page: stay (the app goes to the background) or go to the room list. */
	/** The room this page is in (null: none, e.g. back on the room list), to open again when the app starts. */
	get lastRoom(): { code: string; solo: boolean } | null {
		try {
			const room = JSON.parse(read('ytmp.lastRoom') ?? 'null') as { code?: unknown; solo?: unknown } | null;
			return room && typeof room.code === 'string' ? { code: room.code, solo: room.solo === true } : null;
		} catch {
			return null;
		}
	},
	set lastRoom(room: { code: string; solo: boolean } | null) {
		if (room) write('ytmp.lastRoom', JSON.stringify(room));
		else remove('ytmp.lastRoom');
	},
	backLimit: (solo: boolean): BackLimit => pick(solo ? 'ytmp.backLimit.solo' : 'ytmp.backLimit.party', ['home', 'rooms'], solo ? 'home' : 'rooms'),
	setBackLimit: (solo: boolean, limit: BackLimit) => write(solo ? 'ytmp.backLimit.solo' : 'ytmp.backLimit.party', limit),
	/** Pause the music (when you're the only one listening), stop playing here, or keep playing on the speaker. */
	get headphonesAction(): HeadphonesAction {
		return pick('ytmp.headphones', ['pause', 'stop', 'keep'], 'pause');
	},
	set headphonesAction(action: HeadphonesAction) {
		write('ytmp.headphones', action);
	},
	/** Your own YouTube Music module (see ownModule.ts), or null. */
	get ownModule(): OwnModule | null {
		try {
			const value = JSON.parse(read('ytmp.ownModule') ?? 'null');
			if (typeof value?.url !== 'string' || typeof value?.key !== 'string' || !value.url) return null;
			// Saved before it could be switched off: on.
			return { url: value.url, key: value.key, on: value.on !== false };
		} catch {
			return null;
		}
	},
	set ownModule(value: OwnModule | null) {
		write('ytmp.ownModule', JSON.stringify(value));
	},
	/** In the desktop app: whether its own YouTube Music module is used (on unless switched off). */
	/** Holding phones together: the tag names YTMP, so their phone opens it in YTMP (else where the link goes). */
	get tapShareInApp(): boolean {
		return read('ytmp.tapShareInApp') !== 'off';
	},
	set tapShareInApp(on: boolean) {
		write('ytmp.tapShareInApp', on ? 'on' : 'off');
	},
	get desktopModuleOn(): boolean {
		return read('ytmp.desktopModule') !== 'off';
	},
	set desktopModuleOn(on: boolean) {
		write('ytmp.desktopModule', on ? 'on' : 'off');
	},
	/** The order this browser tries the ways to play a song in; each one once. Not chosen: [SONG_SOURCES]. */
	get songSources(): SongSource[] {
		try {
			const value = JSON.parse(read('ytmp.songSources') ?? 'null');
			if (Array.isArray(value) && value.length === SONG_SOURCES.length && SONG_SOURCES.every((s) => value.includes(s))) return value;
		} catch {
			// The default below.
		}
		return [...SONG_SOURCES];
	},
	set songSources(order: SongSource[]) {
		write('ytmp.songSources', JSON.stringify(order));
	}
};
