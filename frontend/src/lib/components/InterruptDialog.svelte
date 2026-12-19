<script lang="ts">
	import { modal } from '../modal';
	import { swipeDown } from '../swipeDown';
	// "Pause for everyone?": in a party room, what would interrupt the music for the others
	// (pause, seek, skip, play something else) waits for this (room.asking). Always runs it and
	// doesn't ask again (Settings → Playback switches it back on).
	import type { RoomConnection } from '../room.svelte';
	import { settings } from '../settings.svelte';

	let { room }: { room: RoomConnection } = $props();

	const asking = $derived(room.asking!);
	const title = $derived.by(() => {
		const command = asking.command;
		if (command.kind === 'SetOutput') return `Stop the music on ${room.state?.outputs.find((o) => o.id === command.outputId)?.name ?? 'this speaker'}?`;
		if (command.kind === 'SetSpeed') return `Play at ${command.speed}× for everyone?`;
		return (
			({
				Pause: 'Pause for everyone?',
				Seek: 'Jump to another point for everyone?',
				Skip: 'Skip this song for everyone?',
				Previous: 'Go back for everyone?'
			} as Record<string, string>)[command.kind] ?? 'Play this now for everyone?'
		);
	});
	const others = $derived.by(() => {
		const s = room.state;
		if (!s) return 0;
		return s.participants.filter((p) => p.id !== room.participantId && p.online && (p.listening || p.speakers.length > 0)).length;
	});

	function always() {
		settings.askInParty.set(false);
		asking.answer(true);
	}
</script>

<div class="fixed inset-0 z-[90] flex items-end justify-center bg-black/60 sm:items-center" role="presentation" onclick={() => asking.answer(false)}>
	<!-- Keys: use:modal (Escape, Tab). The click only keeps it from reaching the backdrop. -->
	<!-- svelte-ignore a11y_click_events_have_key_events -->
	<div
		class="sheet flex w-full max-w-sm flex-col gap-4 rounded-t-2xl bg-surface p-6 ring-1 ring-line sm:rounded-2xl"
		use:swipeDown={() => asking.answer(false)}
		role="alertdialog"
		aria-label={title}
		tabindex="-1"
		onclick={(e) => e.stopPropagation()}
		use:modal={() => asking.answer(false)}
	>
		<h2 class="text-lg font-bold">{title}</h2>
		<p class="text-sm text-muted">
			{asking.command.kind === 'SetOutput' ? 'Whoever is near it stops hearing it.' : others === 1 ? 'Someone else is listening along.' : others > 1 ? `${others} others are listening along.` : 'Others are listening along.'} Always does it and stops asking; you can switch asking back on in Settings → Playback.
		</p>
		<div class="flex justify-end gap-2">
			<button class="rounded-full px-4 py-2 text-sm font-medium hover:bg-raised" onclick={() => asking.answer(false)}>No</button>
			<button class="rounded-full bg-raised px-4 py-2 text-sm font-medium hover:bg-line" onclick={() => asking.answer(true)}>Just once</button>
			<button class="rounded-full bg-accent-strong px-4 py-2 text-sm font-medium" onclick={always}>Always</button>
		</div>
	</div>
</div>
