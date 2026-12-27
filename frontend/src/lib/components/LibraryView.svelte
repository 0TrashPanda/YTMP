<script lang="ts">
	// Your library, like YTM's: your playlists (Liked music first) and podcasts, through your
	// YouTube Music sign-in. Signed out, it asks you to sign in. With Settings → Search's Library
	// tab setting on, the search bar at the top searches your library; off, the search field
	// here filters it by name (and author), as you type. Import, under your playlists, brings
	// them from Spotify. Your history and Recap are in the avatar's menu (AvatarMenu.svelte).
	import { libraryChanges } from '../libraryChanges.svelte';
	import { getLibrary, lastSeen } from '../api';
	import { itemCard, type PageHandlers } from '../cards';
	import { fuzzyFind } from '../format';
	import type { HomePage } from '../protocol.gen';
	import type { Card } from './CardGrid.svelte';
	import { settings } from '../settings.svelte';
	import { youtube } from '../youtube.svelte';
	import CardGrid from './CardGrid.svelte';
	import { screen } from '../screen.svelte';
	import Icon from './Icon.svelte';

	let {
		onToast,
		onImport,
		onSearch,
		...open
	}: {
		onToast: (text: string) => void;
		onImport: () => void;
		/** Phones with only a search icon at the top: opens the search bar (a field here says what it searches). */
		onSearch?: () => void;
	} & PageHandlers = $props();

	let library = $state<HomePage | null>(null);
	let error = $state<string | null>(null);
	let query = $state('');
	/** A chip: only that section (Playlists, Podcasts…), like YouTube Music's library. */
	let only = $state<string | null>(null);

	const sections = $derived(
		(library?.sections ?? [])
			.map((section) => ({
				title: section.title,
				cards: fuzzyFind(
					section.items.flatMap((i) => itemCard(i, open) ?? []),
					query,
					(card: Card) => `${card.title} ${card.subtitle ?? ''}`
				)
			}))
			.filter((section) => section.cards.length)
	);
	const shownSections = $derived(only ? sections.filter((s) => s.title === only) : sections);

	$effect(() => {
		void youtube.version;
		void libraryChanges.count;
		if (!youtube.account) return;
		library = lastSeen('me:library');
		error = null;
		getLibrary()
			.then((l) => (library = l))
			.catch((e) => (error = e instanceof Error ? e.message : "Couldn't load your library"));
	});

	async function signIn() {
		const problem = await youtube.signIn();
		if (problem) onToast(problem);
	}
</script>

{#snippet importRow()}
	<!-- Used once or twice: after your playlists, not above them. -->
	<button class="-mt-3 flex items-center gap-3 rounded-md px-2 py-1.5 text-left hover:bg-raised sm:mt-0 sm:max-w-md" onclick={onImport}>
		<span class="grid h-12 w-12 shrink-0 place-items-center rounded bg-raised text-muted"><Icon name="playlistAdd" size={24} /></span>
		<span class="min-w-0">
			<span class="block truncate font-medium">Import playlists</span>
			<span class="block truncate text-sm text-muted">From Spotify</span>
		</span>
	</button>
{/snippet}

<div class="flex flex-col gap-8 pb-4">
	{#if settings.libraryTabSearch.value && onSearch && youtube.account && library}
		<!-- Phones (computers search in the bar at the top). -->
		<button class="mx-2 flex min-h-12 items-center gap-3 rounded-lg bg-raised px-4 text-left text-muted sm:hidden" onclick={onSearch}>
			<Icon name="search" size={22} class="shrink-0" />
			<span class="truncate">Search your library</span>
		</button>
	{/if}
	{#if !youtube.account && !youtube.available}
		<!-- Not known yet whether you can sign in here. -->
	{:else if !youtube.account}
		<div class="flex flex-col items-center gap-4 px-6 py-16 text-center">
			<Icon name="library" size={56} class="text-muted" />
			<h2 class="text-xl font-bold">Your playlists and podcasts</h2>
			<p class="max-w-sm text-muted">Sign in to YouTube Music to see your playlists, liked songs and podcasts here, and get your own suggestions on Home.</p>
			{#if youtube.linkedServer}
				<button class="rounded-full bg-white px-6 py-2.5 font-medium text-black" onclick={() => youtube.useServerSignIn()}>
					Use the one from your account on {new URL(youtube.linkedServer).host}
				</button>
			{/if}
			<button
				class="rounded-full px-6 py-2.5 font-medium disabled:opacity-50 {youtube.linkedServer ? 'bg-raised hover:bg-line' : 'bg-white text-black'}"
				disabled={youtube.busy}
				onclick={signIn}
			>
				{youtube.busy ? 'Signing in…' : youtube.phoneAccount ? `Use ${youtube.phoneAccount.name} from this phone` : 'Sign in'}
			</button>
		</div>
	{:else if error && !library}
		<p class="px-2 text-muted">{error}</p>
	{:else if !library}
		<div class="grid animate-pulse grid-cols-[repeat(auto-fill,minmax(9rem,1fr))] gap-4 px-2">
			{#each [0, 1, 2, 3, 4, 5] as i (i)}
				<div class="aspect-square rounded-md bg-raised"></div>
			{/each}
		</div>
	{:else}
		{#if !settings.libraryTabSearch.value}
			<label class="mx-2 flex items-center gap-3 rounded-lg bg-raised px-4 py-2 sm:max-w-md">
				<Icon name="search" size={22} class="shrink-0 text-muted" />
				<input class="min-w-0 flex-1 bg-transparent py-1 outline-none placeholder:text-muted" type="text" bind:value={query} placeholder="Search your library" aria-label="Search your library" autocapitalize="none" spellcheck="false" enterkeyhint="search" />
				{#if query}
					<button class="-my-1 -mr-2 rounded-full p-1.5 text-muted hover:text-white" aria-label="Clear" onclick={() => (query = '')}><Icon name="close" size={20} /></button>
				{/if}
			</label>
		{/if}
		{#if sections.length > 1}
			<!-- Chips: one kind only (tap again for all). -->
			<div class="-mt-4 -mb-2 flex gap-2 overflow-x-auto px-2 [scrollbar-width:none]" role="group" aria-label="Show">
				{#each sections as section (section.title)}
					<button class="hit shrink-0 rounded-full px-4 py-2 text-sm font-medium {only === section.title ? 'bg-white text-black' : 'bg-raised hover:bg-line'}" aria-pressed={only === section.title} onclick={() => (only = only === section.title ? null : section.title)}>{section.title}</button>
				{/each}
			</div>
		{/if}
		{#each shownSections as section, i (section.title + i)}
			<section class="flex flex-col gap-3">
				<h2 class="px-2 text-xl font-bold sm:text-2xl">{section.title}</h2>
				<!-- Phones: a list, like YouTube Music's library (more at a glance); computers: covers. -->
				<CardGrid cards={section.cards} list={!screen.wide} />
				{#if i === 0 && !query.trim()}{@render importRow()}{/if}
			</section>
		{:else}
			<p class="px-2 text-muted">{query.trim() ? `Nothing in your library matches “${query.trim()}”.` : 'Your library is empty.'}</p>
			{#if !query.trim()}{@render importRow()}{/if}
		{/each}
	{/if}
</div>
