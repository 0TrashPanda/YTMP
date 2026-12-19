<script lang="ts">
	// What's next, in the player itself: the first song coming up. Pressing it opens Up next.
	import { artistNames } from '../format';
	import type { RoomConnection } from '../room.svelte';
	import Art from './Art.svelte';
	import Icon from './Icon.svelte';

	let { room, onOpen }: { room: RoomConnection; onOpen: () => void } = $props();
	const next = $derived(room.state?.queue[0] ?? room.state?.autoplay[0]);
</script>

{#if next}
	<!-- Not on a short screen: the cover needs the room more, and the Up next tab is right there. -->
	<button class="[@media(max-height:719px)]:hidden flex h-16 w-full items-center gap-3 px-3 text-left" aria-label="Up next: {next.song.title}" onclick={onOpen}>
		<Art song={next.song} size={96} class="h-12 w-12" />
		<span class="min-w-0 flex-1">
			<span class="block truncate text-base">{next.song.title}</span>
			<span class="block truncate text-sm text-muted">Next • {artistNames(next.song)}</span>
		</span>
		<Icon name="chevron" size={24} class="-rotate-90 text-muted" />
	</button>
{/if}
