<script lang="ts">
	// A setting's name, with what it does one tap away: the name is short, and with a [hint] a
	// small ⓘ after it shows that tapping the name opens the explanation right under it (and
	// closes it again). The switch or options next to it still change the setting, so the rows stay
	// short without losing anything (docs/features/ui/README.md, Settings). The explanation stays
	// in the page while closed, so the settings search still finds its words; a search that finds
	// a row opens it (data-hit, SettingsScreen.svelte).
	import Icon from '../Icon.svelte';

	let { label, hint }: { label: string; hint?: string } = $props();

	let open = $state(false);
	const id = `hint-${Math.random().toString(36).slice(2, 10)}`;
</script>

{#if hint}
	<p class="text-sm font-medium">
		<button
			class="setting-name -my-1 inline-flex min-h-8 items-center gap-1.5 py-1 text-left"
			aria-expanded={open}
			aria-controls={id}
			onclick={() => (open = !open)}
			>{label}<Icon name="info" size={16} class="shrink-0 {open ? 'text-white' : 'text-muted'}" /></button
		>
	</p>
	<p {id} class="setting-hint text-xs text-muted" class:open>{hint}</p>
{:else}
	<p class="text-sm font-medium">{label}</p>
{/if}

<style>
	.setting-hint:not(.open) {
		display: none;
	}
	/* A search that finds the row shows what it does too (its words may be what matched). */
	:global([data-hit]) .setting-hint {
		display: block;
	}
</style>
