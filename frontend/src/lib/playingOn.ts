// Where the room plays, as this device shows it: the full player's "Playing on …" line and the
// player bar's Play on button (lit, with the speakers' names on a computer). Not "Not playing
// here": that's about this device alone (docs/features/ui/player.md).
import type { Participant, RoomState } from './protocol.gen';

/**
 * The speakers and TVs the room plays on: the room's own that are on, those this device plays
 * the room on itself (*Near this phone* / *Near this computer*: [me]'s `speakers`), and TVs
 * showing the party screen, which plays the music too (a screen participant that listens).
 */
export function speakersPlaying(state: RoomState | null | undefined, me: Participant | null | undefined): string[] {
	const names = (state?.outputs ?? []).filter((o) => o.active).map((o) => o.name);
	const screens = (state?.participants ?? []).filter((p) => p.screen && p.online && p.listening).map((p) => p.name);
	for (const name of [...(me?.speakers ?? []), ...screens]) if (!names.includes(name)) names.push(name);
	return names;
}

/** "this device and Kitchen", "Kitchen and 2 more"; null when it plays nowhere. */
export function playingOnText(speakers: string[], here: boolean): string | null {
	const names = here ? ['this device', ...speakers] : speakers;
	if (names.length === 0) return null;
	return names.length > 2 ? `${names[0]} and ${names.length - 1} more` : names.join(' and ');
}
