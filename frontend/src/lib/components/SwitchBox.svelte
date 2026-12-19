<script lang="ts">
	// A tick box for something that switches somewhere else (the room, this computer's host, the
	// phone app) and may take a while, or not happen: a speaker, a TV, another device.
	//
	// It has no ticked state of its own: it draws [checked] (what is true), and while [onchange]
	// runs, the click. A native checkbox ticks itself when clicked, and Svelte only writes
	// `checked={x}` when x changes, so when the switch failed the box stayed ticked
	// (docs/implementation/debugging.md#lessons). Inside a <label>, a click on the label works too.
	import Icon from './Icon.svelte';

	let {
		checked,
		onchange,
		disabled = false,
		small = false,
		label
	}: {
		checked: boolean;
		/** The switch; the box shows the click until it's done (resolved or failed). */
		onchange: (on: boolean) => unknown;
		disabled?: boolean;
		/** A box under another one (the party screen under its TV). */
		small?: boolean;
		label?: string;
	} = $props();

	/** The click, while its switch runs. */
	let pending = $state<boolean | null>(null);
	const shown = $derived(pending ?? checked);

	async function click() {
		if (pending !== null) return;
		pending = !checked;
		try {
			await onchange(pending);
		} catch {
			// Shown where it went wrong; the box shows what's true again.
		} finally {
			pending = null;
		}
	}
</script>

<button
	type="button"
	role="checkbox"
	aria-checked={shown}
	aria-label={label}
	aria-busy={pending !== null}
	{disabled}
	class="grid shrink-0 place-items-center rounded-[3px] disabled:cursor-not-allowed disabled:opacity-50
		{small ? 'h-4 w-4' : 'h-5 w-5'} {shown ? 'bg-accent text-white' : 'border-2 border-muted'} {pending !== null ? 'animate-pulse' : ''}"
	onclick={click}
>
	{#if shown}<Icon name="check" size={small ? 14 : 18} />{/if}
</button>
