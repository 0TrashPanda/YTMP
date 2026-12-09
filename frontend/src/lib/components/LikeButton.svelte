<script lang="ts">
	// Thumbs up for the song playing. Held (or right-clicked): Dislike, and dislike while leaving the
	// artist or the song out of radios (Settings → Song menu → Holding → Like).
	import type { Song } from '../protocol.gen';
	import type { RoomConnection } from '../room.svelte';
	import { hold } from '../hold';
	import { likes } from '../likes.svelte';
	import { dislikeChoices } from '../dislike';
	import { holds, shownChoices } from '../songMenu.svelte';
	import type { Toast } from '../songActions';
	import HoldChoices from './HoldChoices.svelte';
	import Icon from './Icon.svelte';

	let { room, song, onToast, size = 24, class: className = '' }: { room: RoomConnection; song: Song; onToast: Toast; size?: number; class?: string } = $props();

	const liked = $derived(likes.get(song.id));
	let choosing = $state<Song | null>(null);
	const choices = $derived(choosing ? dislikeChoices(room, choosing, true, onToast).filter((c) => shownChoices('like').includes(c.id)) : []);
</script>

{#if choosing && choices.length}
	<HoldChoices title={choosing.title} choices={choices.map((c) => ({ ...c, run: () => void c.run() }))} onClose={() => (choosing = null)} />
{/if}

<button
	class="{className} {liked ? 'text-white' : ''}"
	disabled={liked === null}
	aria-label={liked ? 'Remove like' : 'Like'}
	aria-pressed={!!liked}
	use:hold={holds('like') && likes.rating(song.id) !== null ? () => (choosing = song) : null}
	onclick={() => liked !== null && likes.set(song.id, !liked, onToast)}
>
	<Icon name={liked ? 'liked' : 'like'} {size} />
</button>
