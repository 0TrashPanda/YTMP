<script lang="ts">
	// "Next" / "In queue" at the right end of a song's row: a label you notice while scrolling,
	// without taking room from the artist's name (the owner picked this over words in the line).
	let { mark }: { mark: 'Next' | 'In queue' | null } = $props();
</script>

{#if mark}
	<span class="shrink-0 rounded-full px-2.5 py-1 text-xs font-semibold whitespace-nowrap {mark === 'Next' ? 'bg-white text-black' : 'bg-line text-white'}">{mark}</span>
{/if}
