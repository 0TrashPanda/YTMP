// The Local tab's pages as last got from the host, kept in this browser (IndexedDB: a library can
// be thousands of songs, too much for localStorage). Opening the tab shows the kept page at once
// and then asks the host whether it changed (an ETag): mostly it hasn't, and nothing more is sent.
// Storage can be unavailable (private mode): then the page is kept only while the app is open.
import { getLocalLibraryIfChanged } from './api';
import type { LocalLibraryPage } from './protocol.gen';

interface Kept {
	etag: string | null;
	page: LocalLibraryPage;
}

const DB = 'ytmp-local';
const STORE = 'pages';
/** Pages already read here (from storage or the host), by host and library. */
const memory = new Map<string, Kept>();
/** One question to the host per library at a time. */
const asking = new Map<string, Promise<Kept | null>>();

const keyOf = (id: string) => `${location.origin}|${id}`;

function open(): Promise<IDBDatabase> {
	return new Promise((resolve, reject) => {
		const request = indexedDB.open(DB, 1);
		request.onupgradeneeded = () => request.result.createObjectStore(STORE);
		request.onsuccess = () => resolve(request.result);
		request.onerror = () => reject(request.error);
	});
}

async function withStore<T>(mode: IDBTransactionMode, work: (store: IDBObjectStore) => IDBRequest<T>): Promise<T | undefined> {
	try {
		const db = await open();
		try {
			return await new Promise<T>((resolve, reject) => {
				const request = work(db.transaction(STORE, mode).objectStore(STORE));
				request.onsuccess = () => resolve(request.result);
				request.onerror = () => reject(request.error);
			});
		} finally {
			db.close();
		}
	} catch {
		return undefined;
	}
}

async function readKept(key: string): Promise<Kept | null> {
	const kept = (await withStore('readonly', (store) => store.get(key))) as Kept | undefined;
	return kept?.page ? kept : null;
}

/** Asks the host for library [id]'s page; null when it's still [kept]. */
function ask(id: string, kept: Kept | null): Promise<Kept | null> {
	const key = keyOf(id);
	const going = asking.get(key);
	if (going) return going;
	const now = getLocalLibraryIfChanged(id, kept?.etag ?? null)
		.then((fresh) => {
			if (!fresh) return null;
			memory.set(key, fresh);
			// Only what the host tags: the music on a computer is read there each time anyway.
			if (fresh.etag) void withStore('readwrite', (store) => store.put(fresh, key));
			return fresh;
		})
		.finally(() => asking.delete(key));
	asking.set(key, now);
	return now;
}

/**
 * Shows library [id]'s page: the one kept here at once, then the host's when it differs. [fail]
 * only when there is nothing to show. Returns a function that stops showing (another library picked).
 */
export function showLocalPage(id: string, show: (page: LocalLibraryPage) => void, fail: (message: string) => void): () => void {
	let stopped = false;
	let shown = false;
	const give = (page: LocalLibraryPage) => {
		if (stopped) return;
		shown = true;
		show(page);
	};
	const key = keyOf(id);
	const inMemory = memory.get(key) ?? null;
	if (inMemory) give(inMemory.page);
	const kept = inMemory
		? Promise.resolve(inMemory)
		: readKept(key).then((k) => {
				// The host may have answered already (another view asked): that one is newer.
				const now = memory.get(key) ?? k;
				if (now) {
					memory.set(key, now);
					give(now.page);
				}
				return now;
			});
	kept
		.then((k) => ask(id, k))
		.then((fresh) => fresh && give(fresh.page))
		.catch((e) => !stopped && !shown && fail(e instanceof Error ? e.message : "Couldn't load this music"));
	return () => (stopped = true);
}

