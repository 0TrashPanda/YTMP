<script lang="ts">
	// The volume slider under the controls in the full player on phones (Settings → Player →
	// Volume slider in the player). While speakers play (the room's own, or the ones near a
	// phone), it's the room volume (roomVolume.ts), like in Play on; else this device's volume.
	import type { RoomPlayer } from '../player.svelte';
	import type { RoomConnection } from '../room.svelte';
	import { mayMoveAll, roomLevels, roomVolumeOf, setRoomVolume } from '../roomVolume';
	import { wheelAdjust } from '../wheel';
	import Icon from './Icon.svelte';

	let { room, player }: { room: RoomConnection; player: RoomPlayer } = $props();

	const levels = $derived(roomLevels(room));
	const speakers = $derived(levels.length > 0 && mayMoveAll(room, levels));
	const value = $derived(speakers ? roomVolumeOf(levels) : player.enabled ? player.volume : null);

	function set(volume: number) {
		if (speakers) setRoomVolume(levels, volume);
		else player.setVolume(volume);
	}
</script>

{#if value !== null}
	<div class="flex items-center gap-3 px-2">
		<Icon name="volume" size={20} class="shrink-0 text-muted" />
		<input
			type="range"
			class="w-full accent-white"
			min="0"
			max="1"
			step="0.02"
			{value}
			aria-label={speakers ? `Volume: ${levels.map((l) => l.name).join(', ')}` : 'Volume on this device'}
			use:wheelAdjust
			oninput={(e) => !speakers && set(Number(e.currentTarget.value))}
			onchange={(e) => speakers && set(Number(e.currentTarget.value))}
		/>
	</div>
{/if}
