<script lang="ts">
	// YouTube's bot check (docs/features/music/sources.md): what happened,
	// when the room tries again, and what you can do meanwhile. Opened from the mini player's icon.
	import { onDestroy } from 'svelte';
	import { modal } from '../modal';
	import { askYoutubeAgain } from '../ownModule.svelte';
	import { swipeDown } from '../swipeDown';
	import type { RoomConnection } from '../room.svelte';
	import Icon from './Icon.svelte';

	let { room, onClose, onToast }: { room: RoomConnection; onClose: () => void; onToast: (text: string) => void } = $props();

	let now = $state(Date.now());
	const clock = setInterval(() => (now = Date.now()), 1000);
	onDestroy(() => clearInterval(clock));
	let why = $state(false);

	const block = $derived(room.state?.sourceBlock ?? null);
	const may = $derived(room.can('play_pause'));
	const at = $derived(block ? new Date(block.retryAtMs).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }) : '');
	const minutes = $derived(block ? Math.max(0, Math.ceil((block.retryAtMs - now) / 60_000)) : 0);

	// Gone (YouTube answers again): nothing left to show.
	$effect(() => {
		if (!block) onClose();
	});

	function tryNow() {
		askYoutubeAgain();
		void room.run({ kind: 'TryAgainNow' }, false);
		onToast('Asking YouTube again');
		onClose();
	}

	function savedMeanwhile() {
		void room.run({ kind: 'PlaySavedMeanwhile' }, false);
		onToast('Playing saved songs until YouTube lets songs through again');
		onClose();
	}
</script>

<div class="fixed inset-0 z-[60] flex items-end justify-center bg-black/60 sm:items-center" role="presentation" onclick={onClose}>
	<!-- Keys: use:modal (Escape, Tab). The click only keeps it from reaching the backdrop. -->
	<!-- svelte-ignore a11y_click_events_have_key_events -->
	<div
		class="sheet flex max-h-screen-80 w-full max-w-sm flex-col rounded-t-2xl bg-surface ring-1 ring-line sm:rounded-2xl"
		use:swipeDown={onClose}
		role="dialog"
		aria-label="YouTube is blocking songs"
		tabindex="-1"
		onclick={(e) => e.stopPropagation()}
		use:modal={() => onClose()}
	>
		<div class="flex items-start gap-3 border-b border-line p-4">
			<Icon name="shield" size={22} class="mt-0.5 text-yellow-400" />
			<div class="min-w-0 flex-1">
				<p class="font-medium">YouTube wants to check this isn't a bot</p>
				<p class="mt-1 text-sm text-muted">
					Songs that aren't saved can't load right now. This happens for your whole network and usually passes within minutes.
				</p>
				{#if block}
					<p class="mt-1 text-sm text-yellow-400">
						{block.savedOnly ? 'Playing saved songs. ' : ''}YTMP tries again at {at}{minutes > 0 ? ` (in ${minutes} min)` : ''}.
					</p>
				{/if}
			</div>
			<button class="hit rounded-full p-1 text-muted hover:bg-raised" aria-label="Close" onclick={onClose}><Icon name="close" /></button>
		</div>

		<div class="min-h-0 flex-1 overflow-y-auto py-2">
			{#if may}
				<button class="flex w-full items-center gap-4 px-4 py-3 text-left hover:bg-raised" onclick={tryNow}>
					<Icon name="replay" size={22} class="text-muted" />
					<span>
						<span class="block">Try again now</span>
						<span class="block text-sm text-muted">Asks YouTube once</span>
					</span>
				</button>
				{#if !block?.savedOnly}
					<button class="flex w-full items-center gap-4 px-4 py-3 text-left hover:bg-raised" onclick={savedMeanwhile}>
						<Icon name="download" size={22} class="text-muted" />
						<span>
							<span class="block">Play saved songs meanwhile</span>
							<span class="block text-sm text-muted">Skips songs that aren't saved</span>
						</span>
					</button>
				{/if}
			{/if}
			<button class="flex w-full items-center gap-4 px-4 py-3 text-left hover:bg-raised" aria-expanded={why} onclick={() => (why = !why)}>
				<Icon name="info" size={22} class="text-muted" />
				<span>Why does this happen?</span>
			</button>
			{#if why}
				<p class="px-4 pb-3 pl-14 text-sm text-muted">
					After many songs from one network in a short time, or for reasons of its own, YouTube asks to sign in to prove you're not a bot, for every device at home at once. YTMP then asks again every 2 minutes, one song at a time, and stops downloading songs in the background for a while so it doesn't make it worse. Saved songs keep playing.
				</p>
			{/if}
		</div>
	</div>
</div>
