// The desktop app offline (docs/implementation/apps/desktop-app.md#offline-): when your server can't
// be reached, the window shows this computer's own page (the web app bundled with the app, from
// the app's host on 127.0.0.1) and plays in a solo room there. Your settings come along: on your
// server's pages the app's host keeps a copy of what this browser keeps of them, and the
// computer's page starts from that copy.
import { desktopApp } from './ownModule.svelte';
import { read, write } from './storage';

/** What this browser keeps that belongs to one page's address (logins, rooms, that server's pages) and doesn't come along. */
const NOT_COPIED = [
	'ytmp.session',
	'ytmp.identity',
	'ytmp.approvedHosts',
	'ytmp.owner.',
	'ytmp.last.',
	'ytmp.lastRoom',
	'ytmp.youtubeFrom',
	'ytmp.youtubeHere',
	'ytmp.youtubeHosts',
	'ytmp.connectDeclined',
	'ytmp.quietConnect',
	'ytmp.shareAddress',
	'ytmp.ownModule',
	'ytmp.desktopModule',
	'ytmp.reloadedForUpdate',
	'ytmp.resumeAfterUpdate',
	'ytmp.resumeAfterAppUpdate',
	'ytmp.screenRoom',
	'ytmp.remotePlay',
	'ytmp.lastOutput',
	'ytmp.sleepLast',
	'ytmp.sharedWithApp',
	'ytmp.guest.',
	'ytmp.soloOff.'
];
const SEEDED = 'ytmp.offlineSeeded';
const MAX_BYTES = 1_000_000;

/** The window shows this computer's own page (the app's host), not your server's. */
export function onComputerPage(): boolean {
	return !!desktopApp()?.host && ['127.0.0.1', 'localhost'].includes(location.hostname);
}

/** Whether [key] comes along to the computer's page. */
export function copied(key: string): boolean {
	return key.startsWith('ytmp.') && !NOT_COPIED.some((k) => key === k || (k.endsWith('.') && key.startsWith(k)));
}

/** What this browser keeps that comes along, as one object. */
export function snapshot(): Record<string, string> {
	const out: Record<string, string> = {};
	try {
		for (let i = 0; i < localStorage.length; i++) {
			const key = localStorage.key(i);
			if (!key || !copied(key)) continue;
			const value = localStorage.getItem(key);
			if (value !== null) out[key] = value;
		}
	} catch {
		// No storage: nothing to copy.
	}
	return out;
}

async function host<T>(path: string, init?: RequestInit): Promise<T | null> {
	const base = desktopApp()?.host;
	if (!base) return null;
	const response = await fetch(base + path, init);
	if (!response.ok) throw new Error(`this computer's host answered ${response.status}`);
	return response.status === 204 ? null : ((await response.json()) as T);
}

let last = '';

/** On your server's pages in the desktop app: the app's host keeps a copy of your settings (now, and when they change). */
export function keepSettingsCopy(): void {
	if (!desktopApp()?.host || onComputerPage()) return;
	const send = () => {
		const text = JSON.stringify(snapshot());
		if (text === last || text.length > MAX_BYTES) return;
		last = text;
		void host('/api/desktop/storage', { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: text }).catch(() => (last = ''));
	};
	send();
	window.addEventListener('ytmp:settings', send);
	window.addEventListener('pagehide', send);
	setInterval(send, 30_000);
}

/**
 * On the computer's own page: your settings from the copy, once per start of the window. When
 * that changes anything the page loads again (the settings were read when it opened). True
 * while it does.
 */
export async function takeSettingsCopy(): Promise<boolean> {
	if (!onComputerPage()) return false;
	try {
		if (sessionStorage.getItem(SEEDED)) return false;
		sessionStorage.setItem(SEEDED, '1');
	} catch {
		return false;
	}
	let saved: Record<string, string> | null;
	try {
		saved = await host<Record<string, string>>('/api/desktop/storage');
	} catch {
		return false;
	}
	let changed = false;
	for (const [key, value] of Object.entries(saved ?? {})) {
		if (!copied(key) || typeof value !== 'string' || read(key) === value) continue;
		write(key, value);
		changed = true;
	}
	if (changed) location.reload();
	return changed;
}
