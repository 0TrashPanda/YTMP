// The speakers and TVs that play the room, worked out in one place: the full player's "Playing
// on …" line, the player bar's Play on button (lit, with their names on a computer), and
// whether the room asks "… for everyone?" (room.svelte.ts onlyMyDevices). Each used to count
// them itself and forgot some (docs/implementation/debugging.md#lessons).
// "Not playing here" is not about this: it's about this device alone (docs/features/ui/player.md).
import type { RoomState } from './protocol.gen';

/**
 * The speakers and TVs that play the room, for everyone near them: the room's own that are on
 * (also showing the party screen), speakers anyone's phone or computer plays the room on
 * (*Near this phone* / *Near this computer*: a participant's `speakers`), and TVs showing the
 * party screen from a phone or computer (a screen participant that listens). Not phones and
 * computers with Play here on: they play for one person.
 */
export function speakersPlaying(state: RoomState | null | undefined): string[] {
	const names = (state?.outputs ?? []).filter((o) => o.active).map((o) => o.name);
	const participants = state?.participants ?? [];
	const near = participants.flatMap((p) => p.speakers);
	const screens = participants.filter((p) => p.screen && p.online && p.listening).map((p) => p.name);
	for (const name of [...near, ...screens]) if (!names.includes(name)) names.push(name);
	return names;
}

/** "this device and Kitchen", "Kitchen and 2 more"; null when it plays nowhere. */
export function playingOnText(speakers: string[], here: boolean): string | null {
	const names = here ? ['this device', ...speakers] : speakers;
	if (names.length === 0) return null;
	return names.length > 2 ? `${names[0]} and ${names.length - 1} more` : names.join(' and ');
}
