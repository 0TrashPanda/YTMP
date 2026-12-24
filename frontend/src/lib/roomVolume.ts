// Room volume (the picked design C, 2026-12-24): one slider for all of the room's speakers that
// play, which keeps how loud they are next to each other (each moves by the same factor; the
// loudest is where the slider is). Same permission as each speaker's own (output_volume).
import type { OutputInfo as Output } from './protocol.gen';
import type { RoomConnection } from './room.svelte';

/** The room's speakers playing now that have a volume. */
export const playingOutputs = (outputs: Output[]) => outputs.filter((o) => o.active && o.volume !== null);

/** Where the room volume slider is: the loudest of [playing]. */
export const roomVolumeOf = (playing: Output[]) => (playing.length ? Math.max(...playing.map((o) => o.volume ?? 0)) : null);

export function setRoomVolume(room: RoomConnection, playing: Output[], target: number) {
	const loudest = roomVolumeOf(playing) ?? 0;
	for (const o of playing) {
		const volume = Math.min(1, Math.max(0, loudest > 0 ? ((o.volume ?? 0) * target) / loudest : target));
		void room.run({ kind: 'SetOutputVolume', outputId: o.id, volume });
	}
}
