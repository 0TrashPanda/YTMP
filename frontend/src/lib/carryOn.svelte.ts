// Carrying on offline (docs/implementation/apps/desktop-app.md#carrying-on-offline-): in the desktop
// app, a room on your server whose connection is gone for a while moves to this computer at
// the end of the song, and goes back when your server answers again. A short drop changes
// nothing: the page reconnects on its own long before.
import { desktopApp } from './ownModule.svelte';
import { onComputerPage } from './offline';
import type { RoomConnection } from './room.svelte';
import type { QueueItem, RoomClone, Song } from './protocol.gen';
import { computer, computerLibraryPage, loadComputer } from './computer.svelte';
import { saved } from './storage';
import { positionNow } from './sync';

/** How long the connection has to be gone before anything happens. */
export const GONE_MS = 15_000;

export interface Situation {
	/** How long the connection has been gone (0: it's there). */
	goneMs: number;
	/** Nobody else is in the room, and no speaker or TV plays it: only this window. */
	onlyMe: boolean;
	/** This window plays the room (Play here). */
	playingHere: boolean;
	/** The room was playing when the connection went. */
	playing: boolean;
	/** The song that played has ended by now (the room would have moved on). */
	songEnded: boolean;
}

/**
 * What to do: `wait` (nothing yet, or a short drop), `move` (to this computer, now: at the end of
 * the song), `offer` (others or speakers play the room, or it's paused: ask, don't move it).
 */
export function decide(s: Situation): 'wait' | 'move' | 'offer' {
	if (s.goneMs < GONE_MS) return 'wait';
	if (!s.onlyMe || !s.playingHere || !s.playing) return 'offer';
	return s.songEnded ? 'move' : 'wait';
}

/** The room as this page last saw it, as a clone: at the end of the song, the next one comes up. */
export function cloneAt(room: RoomConnection, next: boolean): RoomClone | null {
	const s = room.state;
	if (!s) return null;
	const top = s.roles[0]?.id;
	let queue: QueueItem[] = s.queue;
	let autoplay: QueueItem[] = s.autoplay;
	let history: QueueItem[] = s.history;
	let current = s.nowPlaying?.item ?? null;
	let positionMs = Math.max(0, Math.round(positionNow(s.playback, room.hostNow())));
	if (next) {
		if (current) history = [...history, current];
		current = queue[0] ?? autoplay[0] ?? null;
		if (queue.length) queue = queue.slice(1);
		else if (autoplay.length) autoplay = autoplay.slice(1);
		positionMs = 0;
	}
	return {
		queue,
		history,
		current,
		positionMs,
		autoplay,
		autoplaySeed: s.autoplaySeed,
		roles: s.roles,
		settings: { ...s.settings, openElsewhere: null, alwaysOn: false },
		migrants: s.participants
			.filter((p) => p.tag && !p.screen)
			.map((p) => ({ tag: p.tag, id: p.id, name: p.name, roleId: p.isOwner && top ? top : p.roleId, accountId: p.accountId, allow: p.allow, deny: p.deny }))
	};
}

/** Whether this page can move a room to this computer: the desktop app on your server's pages. */
export function canCarryOn(): boolean {
	const app = desktopApp();
	return !!app?.host && !!app.openOffline && !onComputerPage();
}

/** What the desktop host says about a room here that came from your server. */
export interface AwayState {
	away: boolean;
	server?: string | null;
	serverBack: boolean;
}

async function host<T>(path: string, init?: RequestInit): Promise<T> {
	const base = desktopApp()?.host;
	if (!base) throw new Error('Only in the desktop app');
	const response = await fetch(base + path, init);
	if (!response.ok) throw new Error(`this computer's host answered ${response.status}`);
	return (await response.json()) as T;
}

/**
 * Moves the room to this computer: the host takes it (same code) from this page's copy, and
 * the window opens it there, with my role and owner rights. [next]: at the end of the song.
 */
export async function carryOn(room: RoomConnection, since: number, next: boolean): Promise<void> {
	const s = room.state;
	const clone = cloneAt(room, next);
	if (!s || !clone) throw new Error('The room isn’t loaded');
	const code = s.room.code;
	const taken = await host<{ code: string; ownerToken: string }>('/api/desktop/away', {
		method: 'POST',
		headers: { 'Content-Type': 'application/json' },
		body: JSON.stringify({
			code,
			name: s.room.name,
			server: location.origin,
			clone,
			since: Math.round(since),
			participantId: room.me?.id ?? null,
			serverOwnerToken: saved.ownerToken(code),
			playing: next || !!s.playback.playing
		})
	});
	const fragment = new URLSearchParams({ owner: taken.ownerToken, name: room.me?.name ?? saved.displayName });
	if (room.migrationKey) fragment.set('migrate', room.migrationKey);
	await desktopApp()!.openOffline!(`/room/${taken.code}#${fragment}`);
}

/** On the computer's page: whether this room came from your server, and whether that answers again. */
export function awayState(code: string): Promise<AwayState> {
	return host<AwayState>(`/api/desktop/away/${encodeURIComponent(code)}`);
}

/** Gives the room back to your server: `back` (the window goes there), `changed` (someone used it there), `unreachable`. */
export async function giveBack(code: string): Promise<'back' | 'changed' | 'unreachable'> {
	const answer = await host<{ result: 'back' | 'changed' | 'unreachable'; url?: string | null }>(`/api/desktop/away/${encodeURIComponent(code)}/return`, { method: 'POST' });
	if (answer.result === 'back') await desktopApp()?.openHome?.(`/room/${code}`);
	return answer.result;
}

/** On the computer's page: the songs saved here (the song cache), and whether there's internet. */
export const here = $state({ saved: null as Set<string> | null, online: typeof navigator === 'undefined' ? true : navigator.onLine });

/** Loads which songs are saved here, and follows the internet coming and going (the computer's page). */
export async function watchSavedHere(): Promise<void> {
	if (!onComputerPage()) return;
	window.addEventListener('online', () => (here.online = true));
	window.addEventListener('offline', () => (here.online = false));
	const status = computer.status ?? (await loadComputer());
	const id = status?.cacheLibraryId;
	if (!id) return;
	try {
		here.saved = new Set((await computerLibraryPage(id)).songs.map((s) => s.id));
	} catch {
		// Not known: nothing is marked.
	}
}

/** Offline on the computer's page, a song that can't play: not saved here (the computer's own music always can). */
export function notHere(song: Song): boolean {
	return !here.online && !!here.saved && !song.id.startsWith('local:') && !here.saved.has(song.id);
}
