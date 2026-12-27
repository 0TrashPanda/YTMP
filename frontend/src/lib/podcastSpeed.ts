// Speed per podcast show (Settings → Playback → Podcasts → Speed per show): when you pick a
// speed for an episode, it's kept for its show; when an episode of that show starts, the room
// plays it at that speed again. The room has one speed for every episode (Command.SetSpeed), so
// this only sends that command; nothing new on the host.
import type { RoomConnection } from './room.svelte';
import { settings } from './settings.svelte';
import type { Song } from './protocol.gen';

/** At most this many shows are kept (the oldest goes). */
const MAX_SHOWS = 200;

/** The speed kept for [song]'s show, if any (only with the setting on). */
export function showSpeed(song: Song | null | undefined): number | undefined {
	const id = song?.podcast?.id;
	if (!id || !settings.podcastSpeedPerShow.value) return undefined;
	const speed = settings.podcastSpeeds.value[id];
	return typeof speed === 'number' && speed >= 0.5 && speed <= 2 ? speed : undefined;
}

/** You picked [speed] while [song] played: keep it for its show. */
export function rememberShowSpeed(song: Song | null | undefined, speed: number): void {
	const id = song?.podcast?.id;
	if (!id || !settings.podcastSpeedPerShow.value) return;
	const rest = Object.entries(settings.podcastSpeeds.value).filter(([k]) => k !== id);
	settings.podcastSpeeds.set(Object.fromEntries([...rest.slice(-(MAX_SHOWS - 1)), [id, speed]]));
}

/**
 * For the room page, whenever the song changes ([itemId]): an episode whose show has a kept
 * speed plays at it. Returns the item it acted on, so it acts once per episode.
 */
export function applyShowSpeed(room: RoomConnection, last: string | null): string | null {
	const now = room.state?.nowPlaying?.item;
	if (!now || now.itemId === last) return now?.itemId ?? last;
	const speed = showSpeed(now.song);
	if (speed !== undefined && speed !== room.state?.playback.speed && room.can('play_pause')) void room.run({ kind: 'SetSpeed', speed });
	return now.itemId;
}
