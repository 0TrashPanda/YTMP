// Room volume (the picked design C, 2026-12-24): one slider for everything the room plays on,
// which keeps how loud each is next to the others (each moves by the same factor; the loudest is
// where the slider is). That's the room's own speakers and the speakers near someone's phone
// (Participant.speakersVolume, when their app says it). Same permission as each speaker's own
// (output_volume); your own phone's speakers you may always set.
import type { RoomConnection } from './room.svelte';

/** Something the room volume moves: one of the room's speakers, or the speakers near a phone. */
export interface VolumeLevel {
	key: string;
	name: string;
	volume: number;
	set: (volume: number) => void;
}

export function roomLevels(room: RoomConnection): VolumeLevel[] {
	const state = room.state;
	if (!state) return [];
	const outputs = state.outputs
		.filter((o) => o.active && o.volume !== null)
		.map((o) => ({ key: `o:${o.id}`, name: o.name, volume: o.volume!, set: (volume: number) => void room.run({ kind: 'SetOutputVolume', outputId: o.id, volume }) }));
	const phones = state.participants
		.filter((p) => p.online && p.speakers.length && p.speakersVolume != null)
		.map((p) => ({
			key: `p:${p.id}`,
			name: p.speakers.join(', '),
			volume: p.speakersVolume!,
			set: (volume: number) => void room.run({ kind: 'SetSpeakersVolume', volume, participantId: p.id })
		}));
	return [...outputs, ...phones];
}

/** Where the room volume slider is: the loudest. */
export const roomVolumeOf = (levels: VolumeLevel[]) => (levels.length ? Math.max(...levels.map((l) => l.volume)) : null);

/** May [room]'s user move every one of [levels]? */
export const mayMoveAll = (room: RoomConnection, levels: VolumeLevel[]) => room.can('output_volume') || levels.every((l) => l.key === `p:${room.participantId}`);

export function setRoomVolume(levels: VolumeLevel[], target: number) {
	const loudest = roomVolumeOf(levels) ?? 0;
	for (const l of levels) l.set(Math.min(1, Math.max(0, loudest > 0 ? (l.volume * target) / loudest : target)));
}
