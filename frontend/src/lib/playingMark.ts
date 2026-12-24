// The song playing in the room, marked in lists (search, albums, playlists, Up next) like YTM:
// bars over its art, moving while it plays and standing still while paused.
import type { RoomConnection } from './room.svelte';

export function playingMark(room: RoomConnection | null | undefined, songId: string | null | undefined): 'moving' | 'still' | null {
	const now = room?.state?.nowPlaying;
	if (!now || !songId || now.item.song.id !== songId) return null;
	return room?.state?.playback.playing ? 'moving' : 'still';
}

// Songs already in the queue, marked in lists (Home's quick picks, search, pages): "Next" for the
// first one, "In queue" for the others, so a tap that would add it again isn't a surprise
// (redesign, 2026-12-24). One lookup per queue, not one walk of it per row (long queues).
let markedQueue: unknown = null;
let marks = new Map<string, 'Next' | 'In queue'>();

export function queueMark(room: RoomConnection | null | undefined, songId: string | null | undefined): 'Next' | 'In queue' | null {
	const queue = room?.state?.queue;
	if (!queue || !songId) return null;
	if (queue !== markedQueue) {
		markedQueue = queue;
		marks = new Map();
		queue.forEach((item, i) => marks.has(item.song.id) || marks.set(item.song.id, i === 0 ? 'Next' : 'In queue'));
	}
	return marks.get(songId) ?? null;
}
