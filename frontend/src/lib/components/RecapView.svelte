<script lang="ts">
	// Recap (docs/features/music/history-and-recommendations.md#recap): your history over a period
	// as full-screen cards, like Wrapped. Tap the right side (or swipe left) for the next card, the
	// left side for the one before. Custom picks another period, what counts and which cards
	// show; that's kept on your account (key `recap`), the period only while it's open.
	import { onMount } from 'svelte';
	import { fade } from 'svelte/transition';
	import { motionMs } from '../motion.svelte';
	import { modal } from '../modal';
	import { listening } from '../listening.svelte';
	import { preferences } from '../preferences.svelte';
	import { playList } from '../songActions';
	import type { RoomConnection } from '../room.svelte';
	import type { Recap, Song } from '../protocol.gen';
	import {
		CARDS,
		cardsFor,
		dayName,
		defaultPeriod,
		hoursOrMinutes,
		inCommon,
		monthPeriod,
		recapPrefs,
		shareText,
		withoutHidden,
		yearPeriod,
		yearType,
		type CardId,
		type Period,
		type RecapPrefs
	} from '../recap';
	import Art from './Art.svelte';
	import Icon from './Icon.svelte';

	let { room, onClose, onToast }: { room: RoomConnection; onClose: () => void; onToast: (text: string) => void } = $props();

	const prefs = $derived(recapPrefs(preferences.get<Partial<RecapPrefs>>('recap')));
	function setPrefs(change: Partial<RecapPrefs>) {
		preferences.set('recap', { ...prefs, ...change });
	}

	let period = $state<Period>(defaultPeriod());
	let raw = $state<Recap | null>(null);
	let error = $state<string | null>(null);
	let loading = $state(false);
	let index = $state(0);
	let custom = $state(false);
	let asked = 0;

	const recap = $derived(raw ? withoutHidden(raw, prefs) : null);
	const cards = $derived(recap ? cardsFor(recap, prefs) : []);
	const card = $derived<CardId | undefined>(cards[Math.min(index, cards.length - 1)]);

	async function load() {
		const mine = ++asked;
		loading = true;
		error = null;
		try {
			const r = await listening.recap(period.from, period.to, prefs.kind, prefs.imports, prefs.minHeard);
			if (mine !== asked) return;
			raw = r;
			index = 0;
		} catch (e) {
			if (mine === asked) error = e instanceof Error ? e.message : "Couldn't make your recap";
		} finally {
			if (mine === asked) loading = false;
		}
	}
	onMount(() => void load());

	// What counts changed (here or on another device): added up again.
	let counted = '';
	$effect(() => {
		const key = `${prefs.kind}|${prefs.imports}|${prefs.minHeard}`;
		if (counted && key !== counted) void load();
		counted = key;
	});

	function go(step: number) {
		if (!cards.length) return;
		const next = index + step;
		if (next >= cards.length) onClose();
		else index = Math.max(0, next);
	}

	// Taps and swipes on the card (not on its buttons).
	let downX = 0;
	let downY = 0;
	function onDown(e: PointerEvent) {
		downX = e.clientX;
		downY = e.clientY;
	}
	function onUp(e: PointerEvent) {
		if ((e.target as HTMLElement).closest('button, a, input, select, label')) return;
		const dx = e.clientX - downX;
		const dy = e.clientY - downY;
		if (Math.abs(dx) > 50 && Math.abs(dx) > Math.abs(dy)) go(dx < 0 ? 1 : -1);
		else if (Math.abs(dx) < 10 && Math.abs(dy) < 10) go(e.clientX < window.innerWidth / 3 ? -1 : 1);
	}
	function onKey(e: KeyboardEvent) {
		if (custom) return;
		if (e.key === 'ArrowRight' || e.key === ' ') (e.preventDefault(), go(1));
		else if (e.key === 'ArrowLeft') (e.preventDefault(), go(-1));
	}

	async function play(songs: Song[], name: string) {
		if (!songs.length) return;
		await playList(room, songs, onToast);
		onToast(`Playing ${name}`);
	}

	function hideSong(song: Song) {
		setPrefs({ hiddenSongs: [...prefs.hiddenSongs, song.id] });
		onToast(`${song.title} is left out of your recap`);
	}
	function hideArtist(name: string) {
		setPrefs({ hiddenArtists: [...prefs.hiddenArtists, name] });
		onToast(`${name} is left out of your recap`);
	}

	async function share() {
		if (!recap) return;
		const text = shareText(recap, period);
		try {
			if (navigator.share) await navigator.share({ text });
			else {
				await navigator.clipboard.writeText(text);
				onToast('Copied your recap');
			}
		} catch {
			/* Closed the share sheet. */
		}
	}

	/** [at] is well after your history starts (so "first heard" is really the first time). */
	function reaches(at: number): boolean {
		return !!recap && recap.historySince !== null && at - recap.historySince > 30 * 86_400_000;
	}

	// Each card its own dark colour, so going on feels like a new page.
	const TINTS = ['#4a1b1b', '#1b2f4a', '#1f3d24', '#3d1f45', '#4a3a12', '#123d3d'];
	const tint = $derived(TINTS[index % TINTS.length]);
	const title = $derived(period.year ? `Your ${period.label} Recap` : `Your recap: ${period.label}`);
	const artistOf = (s: Song) => s.artists.map((a) => a.name).join(', ');
	const monthShort = (m: string) => new Date(`${m}-15T12:00:00`).toLocaleDateString(undefined, { month: 'narrow' });

	// Custom: the period being picked.
	const now = new Date();
	let pick = $state<'year' | 'lastYear' | 'month' | 'dates'>('year');
	let pickMonth = $state(`${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}`);
	let pickFrom = $state(`${now.getFullYear()}-01-01`);
	let pickTo = $state(now.toISOString().slice(0, 10));
	function applyCustom() {
		if (pick === 'year') period = yearPeriod(now.getFullYear());
		else if (pick === 'lastYear') period = yearPeriod(now.getFullYear() - 1);
		else if (pick === 'month') {
			const [y, m] = pickMonth.split('-').map(Number);
			period = monthPeriod(y, m - 1);
		} else {
			const from = new Date(`${pickFrom}T00:00:00`);
			const to = new Date(`${pickTo}T00:00:00`);
			to.setDate(to.getDate() + 1);
			if (!(to > from)) return onToast('The end is before the start');
			period = { from: from.getTime(), to: to.getTime(), label: `${dayName(from.getTime(), true)} to ${dayName(to.getTime() - 86_400_000, true)}` };
		}
		custom = false;
		void load();
	}
	function toggleCard(id: string) {
		setPrefs({ off: prefs.off.includes(id) ? prefs.off.filter((x) => x !== id) : [...prefs.off, id] });
	}
</script>

<svelte:window onkeydown={onKey} />

<div
	class="fixed inset-0 z-[65] flex flex-col text-white"
	style="background: linear-gradient(170deg, {tint} 0%, #121212 60%, #0f0f0f 100%)"
	role="dialog"
	aria-label={title}
	use:modal={onClose}
	transition:fade|global={{ duration: motionMs(120) }}
>
	<div class="flex shrink-0 gap-1 px-3 pt-[max(env(safe-area-inset-top),0.75rem)]" aria-hidden="true">
		{#each cards as _, i (i)}
			<div class="h-[3px] flex-1 rounded-full {i <= index ? 'bg-white' : 'bg-white/25'}"></div>
		{/each}
	</div>
	<header class="flex shrink-0 items-center gap-1 px-2 py-1">
		<h2 class="min-w-0 flex-1 truncate px-2 text-sm font-bold">{title}</h2>
		<button class="hit flex items-center gap-1.5 rounded-full px-3 py-2 text-sm hover:bg-white/10" onclick={() => (custom = true)}>
			<Icon name="tune" size={18} /> Custom
		</button>
		<button class="hit rounded-full p-2 hover:bg-white/10" aria-label="Close" onclick={onClose}><Icon name="close" /></button>
	</header>

	<!-- svelte-ignore a11y_no_static_element_interactions -->
	<div class="relative mx-auto flex min-h-0 w-full max-w-md flex-1 flex-col overflow-y-auto px-6 pb-[max(env(safe-area-inset-bottom),1rem)]" onpointerdown={onDown} onpointerup={onUp}>
		{#if error}
			<div class="m-auto text-center">
				<p class="text-muted">{error}</p>
				<button class="mt-4 rounded-full bg-raised px-5 py-2.5 font-medium" onclick={load}>Try again</button>
			</div>
		{:else if !recap}
			<p class="m-auto text-muted">{loading ? 'Adding up your listening…' : ''}</p>
		{:else if !card}
			<div class="m-auto text-center">
				<Icon name="history" size={56} class="mx-auto text-muted" />
				<h3 class="mt-4 text-xl font-bold">Nothing to recap yet</h3>
				<p class="mt-2 text-muted">
					There's no listening in your history for {period.label}. Your recap is made from your listening history: turn it on in Settings → Account, or import your YouTube Music history from Google Takeout on your server's history page.
				</p>
				<button class="mt-4 rounded-full bg-raised px-5 py-2.5 font-medium" onclick={() => (custom = true)}>Pick another period</button>
			</div>
		{:else}
			{#key `${card}-${period.from}`}
				<div class="flex flex-1 flex-col" in:fade={{ duration: motionMs(150) }}>
					{#if card === 'intro'}
						<div class="my-auto">
							<p class="text-lg text-white/80">{period.year ? 'Your year in music' : period.label}</p>
							<h3 class="mt-2 text-5xl font-extrabold tracking-tight">{period.year ? period.label : 'Recap'}</h3>
							<p class="mt-6 text-lg text-white/80">
								{recap.days.toLocaleString()} days with music, {recap.songs.toLocaleString()} different songs. Tap to see what stood out.
							</p>
							{#if recap.historySince !== null && recap.historySince > period.from}
								<p class="mt-6 text-sm text-white/60">Your history starts on {dayName(recap.historySince, true)}, so that's where this begins.</p>
							{/if}
						</div>
					{:else if card === 'numbers'}
						<!-- Several tiles on one card. -->
						<p class="mt-6 text-white/80">You listened to</p>
						<p class="text-5xl font-extrabold tracking-tight">{recap.minutes.toLocaleString()}</p>
						<p class="text-white/80">minutes{recap.days ? `, about ${Math.round(recap.minutes / recap.days)} on a day with music` : ''}</p>
						<div class="mt-6 grid grid-cols-2 gap-2">
							<div class="rounded-xl bg-white/10 p-3"><p class="text-xs text-white/70">Songs</p><p class="text-2xl font-extrabold">{recap.songs.toLocaleString()}</p></div>
							<div class="rounded-xl bg-white/10 p-3"><p class="text-xs text-white/70">Artists</p><p class="text-2xl font-extrabold">{recap.artists.toLocaleString()}</p></div>
							{#if recap.podcastMinutes}
								<div class="rounded-xl bg-white/10 p-3"><p class="text-xs text-white/70">Podcasts</p><p class="text-2xl font-extrabold">{hoursOrMinutes(recap.podcastMinutes)}</p></div>
							{/if}
							<div class="rounded-xl bg-white/10 p-3"><p class="text-xs text-white/70">Skipped</p><p class="text-2xl font-extrabold">{Math.round(recap.skipRate * 100)}%</p></div>
						</div>
						{#if recap.months.length > 1}
							{@const most = Math.max(1, ...recap.months.map((m) => m.minutes))}
							{@const best = recap.months.reduce((a, b) => (b.minutes > a.minutes ? b : a))}
							<div class="mt-2 rounded-xl bg-white/10 p-3">
								<p class="text-xs text-white/70">Month by month</p>
								<div class="mt-2 flex h-20 items-end gap-1">
									{#each recap.months as m (m.month)}
										<div class="flex flex-1 flex-col items-center gap-1">
											<div class="w-full rounded-sm {m === best ? 'bg-white' : 'bg-white/30'}" style="height: {Math.max(2, (m.minutes / most) * 64)}px"></div>
											<span class="text-[10px] text-white/60">{monthShort(m.month)}</span>
										</div>
									{/each}
								</div>
								<p class="mt-1 text-xs text-white/80">
									Most in {new Date(`${best.month}-15T12:00:00`).toLocaleDateString(undefined, { month: 'long' })}: {best.minutes.toLocaleString()} min{best.top ? `, mostly ${best.top.title}` : ''}
								</p>
							</div>
						{/if}
					{:else if card === 'topSong'}
						{@const top = recap.topSongs[0]}
						<p class="mt-6 text-white/80">Your top song</p>
						<div class="mx-auto mt-6 w-full max-w-[16rem]"><Art song={top.song} size={512} class="aspect-square w-full rounded-lg shadow-2xl" /></div>
						<h3 class="mt-6 text-center text-3xl font-extrabold">{top.song.title}</h3>
						<p class="mt-1 text-center text-white/80">{artistOf(top.song)}</p>
						<p class="mt-3 text-center text-white/80">{top.plays.toLocaleString()} plays, {hoursOrMinutes(top.minutes)}</p>
						{#if recap.numberOneSince}
							<p class="mt-2 text-center text-sm text-white/60">You first heard it on {dayName(recap.numberOneSince, true)}{reaches(recap.numberOneSince) ? '' : ' (as far as your history goes)'}.</p>
						{/if}
						<div class="mt-auto flex justify-center gap-2 pt-6">
							<button class="rounded-full bg-accent-strong px-5 py-2.5 font-bold" onclick={() => play([top.song], top.song.title)}><Icon name="play" size={18} class="-ml-1 inline" /> Play</button>
							<button class="rounded-full border border-white/40 px-4 py-2.5 text-sm" onclick={() => hideSong(top.song)}>Leave out</button>
						</div>
					{:else if card === 'topSongs'}
						<p class="mt-6 text-white/80">Your top songs</p>
						<ol class="mt-4 flex flex-col gap-2">
							{#each recap.topSongs.slice(0, 5) as s, i (s.song.id)}
								<li class="flex items-center gap-3">
									<span class="w-5 text-right text-lg font-bold text-white/70">{i + 1}</span>
									<Art song={s.song} size={112} class="h-14 w-14 shrink-0 rounded" />
									<div class="min-w-0 flex-1">
										<p class="truncate font-medium">{s.song.title}</p>
										<p class="truncate text-sm text-white/70">{artistOf(s.song)} · {s.plays} plays</p>
									</div>
								</li>
							{/each}
						</ol>
						<div class="mt-auto flex justify-center pt-6">
							<button class="rounded-full bg-accent-strong px-5 py-2.5 font-bold" onclick={() => play(recap.topSongs.map((s) => s.song), 'your top songs')}>
								<Icon name="play" size={18} class="-ml-1 inline" /> Play your top {recap.topSongs.length}
							</button>
						</div>
					{:else if card === 'topArtist'}
						{@const top = recap.topArtists[0]}
						<p class="mt-6 text-white/80">Your top artist</p>
						<div class="mx-auto mt-6 w-full max-w-[13rem]"><Art song={top.song ?? null} size={512} class="aspect-square w-full rounded-full shadow-2xl" /></div>
						<h3 class="mt-6 text-center text-3xl font-extrabold">{top.name}</h3>
						<p class="mt-1 text-center text-white/80">{hoursOrMinutes(top.minutes)} · {top.plays.toLocaleString()} plays</p>
						{#if recap.topArtists.length > 1}
							<ol class="mt-6 flex flex-col gap-1 text-white/80">
								{#each recap.topArtists.slice(1, 5) as a, i (a.name)}
									<li class="flex justify-between"><span class="truncate">{i + 2}. {a.name}</span><span class="shrink-0 text-white/60">{hoursOrMinutes(a.minutes)}</span></li>
								{/each}
							</ol>
						{/if}
						<div class="mt-auto flex justify-center pt-6">
							<button class="rounded-full border border-white/40 px-4 py-2.5 text-sm" onclick={() => hideArtist(top.name)}>Leave {top.name} out</button>
						</div>
					{:else if card === 'genres'}
						{@const total = Math.max(1, recap.topGenres.reduce((a, g) => a + g.plays, 0))}
						<p class="mt-6 text-white/80">Your genres</p>
						<h3 class="mt-2 text-4xl font-extrabold">{recap.topGenres[0].name}</h3>
						<div class="mt-8 flex flex-col gap-4">
							{#each recap.topGenres.slice(0, 5) as g (g.name)}
								{@const share = Math.round((g.plays / total) * 100)}
								<div>
									<div class="flex justify-between text-sm"><span>{g.name}</span><span class="text-white/70">{share}%</span></div>
									<div class="mt-1 h-2 rounded-full bg-white/15"><div class="h-2 rounded-full bg-white" style="width: {share}%"></div></div>
								</div>
							{/each}
						</div>
						<p class="mt-6 text-xs text-white/60">Of the songs with a genre.</p>
					{:else if card === 'obsession' && recap.obsession}
						{@const o = recap.obsession}
						<p class="mt-6 text-white/80">Obsession of the year</p>
						<div class="mx-auto mt-6 w-full max-w-[14rem]"><Art song={o.song} size={512} class="aspect-square w-full rounded-lg shadow-2xl" /></div>
						<h3 class="mt-6 text-center text-3xl font-extrabold">{o.plays}× in one day</h3>
						<p class="mt-2 text-center text-white/80">{o.song.title} by {artistOf(o.song)}, on {dayName(o.day)}.</p>
						<div class="mt-auto flex justify-center pt-6">
							<button class="rounded-full bg-accent-strong px-5 py-2.5 font-bold" onclick={() => o && play([o.song], o.song.title)}><Icon name="play" size={18} class="-ml-1 inline" /> Play</button>
						</div>
					{:else if card === 'streak' && recap.streak}
						<div class="my-auto">
							<p class="text-white/80">Your longest streak</p>
							<h3 class="mt-2 text-6xl font-extrabold">{recap.streak.days} days</h3>
							<p class="mt-4 text-lg text-white/80">in a row with music, from {dayName(recap.streak.from)} to {dayName(recap.streak.to)}.</p>
						</div>
					{:else if card === 'clock'}
						{@const total = Math.max(1, recap.hours.reduce((a, b) => a + b, 0))}
						{@const night = [22, 23, 0, 1, 2, 3, 4].reduce((a, h) => a + (recap.hours[h] ?? 0), 0)}
						{@const morning = [5, 6, 7, 8, 9].reduce((a, h) => a + (recap.hours[h] ?? 0), 0)}
						{@const peak = Math.max(1, ...recap.hours)}
						<p class="mt-6 text-white/80">When you listen</p>
						<h3 class="mt-2 text-4xl font-extrabold">{night >= morning ? 'Night owl' : 'Early bird'}</h3>
						<p class="mt-2 text-white/80">{Math.round((Math.max(night, morning) / total) * 100)}% of your listening was {night >= morning ? 'late at night (10 in the evening to 5 in the morning)' : 'early (5 to 10 in the morning)'}.</p>
						<div class="mt-6 flex h-24 items-end gap-0.5" aria-hidden="true">
							{#each recap.hours as h, i (i)}
								<div class="flex-1 rounded-t-sm bg-white/60" style="height: {Math.max(2, (h / peak) * 96)}px"></div>
							{/each}
						</div>
						<div class="flex justify-between text-[10px] text-white/60"><span>0:00</span><span>6:00</span><span>12:00</span><span>18:00</span><span>24:00</span></div>
						<div class="mt-6 flex flex-col gap-3">
							{#each [{ label: 'Your night song', s: recap.nightSong }, { label: 'Your morning song', s: recap.morningSong }] as row (row.label)}
								{#if row.s}
									<div class="flex items-center gap-3">
										<Art song={row.s.song} size={112} class="h-14 w-14 shrink-0 rounded" />
										<div class="min-w-0"><p class="text-xs text-white/70">{row.label}</p><p class="truncate font-medium">{row.s.song.title}</p><p class="truncate text-sm text-white/70">{artistOf(row.s.song)}</p></div>
									</div>
								{/if}
							{/each}
						</div>
					{:else if card === 'comeback' && recap.comeback}
						{@const c = recap.comeback}
						<p class="mt-6 text-white/80">The comeback</p>
						<div class="mx-auto mt-6 w-full max-w-[14rem]"><Art song={c.song} size={512} class="aspect-square w-full rounded-lg shadow-2xl" /></div>
						<h3 class="mt-6 text-center text-3xl font-extrabold">{c.song.title}</h3>
						<p class="mt-2 text-center text-white/80">
							{c.gapDays >= 365 ? `Over ${Math.floor(c.gapDays / 365)} year${c.gapDays >= 730 ? 's' : ''}` : `${Math.round(c.gapDays / 30)} months`} without it, then back on {dayName(c.back)}, and {c.plays} plays since.
						</p>
					{:else if card === 'first' && recap.firstSong}
						{@const f = recap.firstSong}
						<p class="mt-6 text-white/80">{period.year ? 'Your first song of the year' : 'Where it started'}</p>
						<div class="mx-auto mt-6 w-full max-w-[14rem]"><Art song={f} size={512} class="aspect-square w-full rounded-lg shadow-2xl" /></div>
						<h3 class="mt-6 text-center text-3xl font-extrabold">{f.title}</h3>
						<p class="mt-2 text-center text-white/80">{artistOf(f)}{recap.firstSongAt ? `, on ${dayName(recap.firstSongAt)} at ${new Date(recap.firstSongAt).toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' })}` : ''}.</p>
					{:else if card === 'explorer'}
						{@const share = Math.round((recap.newSongs / Math.max(1, recap.songs)) * 100)}
						<div class="my-auto">
							<p class="text-white/80">Loyal or explorer?</p>
							<h3 class="mt-2 text-4xl font-extrabold">{share >= 50 ? 'Explorer' : 'Loyal'}</h3>
							<p class="mt-4 text-lg text-white/80">{share}% of your songs were new to you: {recap.newSongs.toLocaleString()} {recap.newSongs === 1 ? 'song' : 'songs'} and {recap.newArtists.toLocaleString()} {recap.newArtists === 1 ? 'artist' : 'artists'} you hadn't heard here before.</p>
						</div>
					{:else if card === 'compare' && recap.lastPeriod}
						{@const lp = recap.lastPeriod}
						<p class="mt-6 text-white/80">Compared with {period.year ? 'last year' : 'the period before'}</p>
						<h3 class="mt-2 text-4xl font-extrabold">{recap.minutes >= lp.minutes ? '+' : ''}{(recap.minutes - lp.minutes).toLocaleString()} min</h3>
						<p class="text-white/80">{lp.minutes.toLocaleString()} minutes then, {recap.minutes.toLocaleString()} now.</p>
						{#if lp.risen.length}
							<p class="mt-6 text-sm font-bold">Went up</p>
							{#each lp.risen as r (r.name)}
								<p class="mt-1 flex justify-between"><span class="truncate">{r.name}</span><span class="shrink-0 text-white/70">{r.before ? `#${r.before} → #${r.now}` : `new at #${r.now}`}</span></p>
							{/each}
						{/if}
						{#if lp.dropped.length}
							<p class="mt-6 text-sm font-bold">Dropped out</p>
							<p class="mt-1 text-white/80">{lp.dropped.join(', ')}</p>
						{/if}
					{:else if card === 'podcasts'}
						{@const top = recap.podcasts[0]}
						<p class="mt-6 text-white/80">Podcasts</p>
						<h3 class="mt-2 text-5xl font-extrabold">{hoursOrMinutes(recap.podcastMinutes)}</h3>
						<p class="mt-1 text-white/80">of podcasts, most of it {top.name}.</p>
						<ol class="mt-6 flex flex-col gap-3">
							{#each recap.podcasts.slice(0, 5) as p (p.name)}
								<li class="flex items-center gap-3">
									<Art song={p.song ?? null} size={112} class="h-12 w-12 shrink-0 rounded" />
									<span class="min-w-0 flex-1 truncate">{p.name}</span>
									<span class="shrink-0 text-sm text-white/70">{hoursOrMinutes(p.minutes)}</span>
								</li>
							{/each}
						</ol>
					{:else if card === 'party'}
						{@const same = inCommon(recap.soloTop, recap.partyTop)}
						<p class="mt-6 text-white/80">Solo you and party you</p>
						<h3 class="mt-2 text-3xl font-extrabold">{same === 0 ? 'Two different people' : same >= 3 ? 'The same you' : 'A bit different'}</h3>
						<p class="mt-1 text-white/80">{same} of your top 5 songs are the same. {hoursOrMinutes(recap.soloMinutes)} solo, {hoursOrMinutes(recap.partyMinutes)} with others.</p>
						<div class="mt-6 grid grid-cols-2 gap-2">
							{#each [{ label: 'Solo', list: recap.soloTop }, { label: 'Parties', list: recap.partyTop }] as col (col.label)}
								<div class="min-w-0 rounded-xl bg-white/10 p-3">
									<p class="text-xs text-white/70">{col.label}</p>
									{#each col.list as s, i (s.song.id)}
										<p class="mt-1 truncate text-sm">{i + 1}. {s.song.title}</p>
									{/each}
								</div>
							{/each}
						</div>
					{:else if card === 'biggestParty' && recap.biggestParty}
						{@const p = recap.biggestParty}
						<div class="my-auto">
							<p class="text-white/80">Your biggest party</p>
							<h3 class="mt-2 text-4xl font-extrabold">{p.roomName}</h3>
							<p class="mt-4 text-lg text-white/80">
								{dayName(p.start)}, {hoursOrMinutes(Math.round((p.end - p.start) / 60_000))} long, {p.songs.length} songs{p.people ? ` with ${p.people} ${p.people === 1 ? 'other' : 'others'}` : ''}.
							</p>
						</div>
						<div class="flex justify-center pt-6">
							<button class="rounded-full bg-accent-strong px-5 py-2.5 font-bold" onclick={() => p && play(p.songs, `${p.roomName} again`)}><Icon name="play" size={18} class="-ml-1 inline" /> Play its songs</button>
						</div>
					{:else if card === 'buddies'}
						{@const b = recap.buddies[0]}
						<p class="mt-6 text-white/80">Listening together</p>
						<h3 class="mt-2 text-4xl font-extrabold">{hoursOrMinutes(b.minutes)} with {b.name}</h3>
						{#if b.song}
							<p class="mt-2 text-white/80">Your song together: {b.song.title}{b.artist ? `. Your artist: ${b.artist}` : ''}.</p>
						{/if}
						{#if recap.buddies.length > 1}
							<ol class="mt-6 flex flex-col gap-1 text-white/80">
								{#each recap.buddies.slice(1, 5) as x (x.accountId ?? x.name)}
									<li class="flex justify-between"><span class="truncate">{x.name}</span><span class="shrink-0 text-white/60">{hoursOrMinutes(x.minutes)}</span></li>
								{/each}
							</ol>
						{/if}
					{:else if card === 'found'}
						<p class="mt-6 text-white/80">Found through friends</p>
						<h3 class="mt-2 text-3xl font-extrabold">Songs someone else brought</h3>
						<p class="mt-1 text-white/80">that you then played on your own.</p>
						<ol class="mt-6 flex flex-col gap-3">
							{#each recap.found.slice(0, 5) as f (f.song.id)}
								<li class="flex items-center gap-3">
									<Art song={f.song} size={112} class="h-12 w-12 shrink-0 rounded" />
									<div class="min-w-0 flex-1"><p class="truncate font-medium">{f.song.title}</p><p class="truncate text-sm text-white/70">from {f.addedByName} · {f.laterPlays}× since</p></div>
								</li>
							{/each}
						</ol>
						<div class="mt-auto flex justify-center pt-6">
							<button class="rounded-full bg-accent-strong px-5 py-2.5 font-bold" onclick={() => play(recap.found.map((f) => f.song), 'songs from friends')}><Icon name="play" size={18} class="-ml-1 inline" /> Play them</button>
						</div>
					{:else if card === 'type'}
						{@const t = yearType(recap)}
						<div class="my-auto text-center">
							<p class="text-white/80">{period.year ? 'Your year as one type' : 'Your type'}</p>
							<h3 class="mt-4 text-5xl font-extrabold">{t.name}</h3>
							<p class="mt-4 text-lg text-white/80">{t.why}</p>
						</div>
					{:else if card === 'outro'}
						<p class="mt-6 text-white/80">{title}</p>
						<div class="mt-4 grid grid-cols-2 gap-2">
							<div class="rounded-xl bg-white/10 p-3"><p class="text-xs text-white/70">Minutes</p><p class="text-2xl font-extrabold">{recap.minutes.toLocaleString()}</p></div>
							{#if recap.topGenres[0]}
								<div class="rounded-xl bg-white/10 p-3"><p class="text-xs text-white/70">Top genre</p><p class="truncate text-2xl font-extrabold">{recap.topGenres[0].name}</p></div>
							{/if}
						</div>
						{#if recap.topSongs.length}
							<p class="mt-6 text-sm font-bold">Top songs</p>
							{#each recap.topSongs.slice(0, 5) as s, i (s.song.id)}
								<p class="mt-1 truncate text-white/90">{i + 1}. {s.song.title} <span class="text-white/60">· {artistOf(s.song)}</span></p>
							{/each}
						{/if}
						{#if recap.topArtists.length}
							<p class="mt-4 text-sm font-bold">Top artists</p>
							<p class="mt-1 text-white/90">{recap.topArtists.slice(0, 5).map((a) => a.name).join(', ')}</p>
						{/if}
						<div class="mt-auto flex justify-center gap-2 pt-6">
							<button class="rounded-full bg-accent-strong px-5 py-2.5 font-bold" onclick={share}><Icon name="share" size={18} class="-ml-1 inline" /> Share</button>
							<button class="rounded-full border border-white/40 px-4 py-2.5 text-sm" onclick={() => (index = 0)}>Again</button>
						</div>
					{/if}
				</div>
			{/key}
			<p class="shrink-0 pt-3 text-center text-[11px] text-white/50">Tap the right side for the next card · {index + 1} of {cards.length}</p>
		{/if}
	</div>

	{#if custom}
		<div class="absolute inset-0 z-10 flex flex-col bg-surface" transition:fade={{ duration: motionMs(100) }}>
			<header class="flex shrink-0 items-center gap-2 px-2 pt-[max(env(safe-area-inset-top),0.5rem)] pb-2">
				<button class="hit rounded-full p-2 hover:bg-raised" aria-label="Back" onclick={() => (custom = false)}><Icon name="back" /></button>
				<h2 class="flex-1 font-bold">Custom recap</h2>
			</header>
			<div class="mx-auto flex w-full max-w-md flex-1 flex-col gap-6 overflow-y-auto px-4 pb-24">
				<section>
					<h3 class="font-bold">Period</h3>
					<div class="mt-2 flex rounded-full bg-[#1f1f1f] p-1 text-sm" role="radiogroup">
						{#each [{ v: 'year', l: String(now.getFullYear()) }, { v: 'lastYear', l: String(now.getFullYear() - 1) }, { v: 'month', l: 'A month' }, { v: 'dates', l: 'Dates' }] as o (o.v)}
							<button class="flex-1 rounded-full py-2 {pick === o.v ? 'bg-[#3d3d3d] font-bold' : 'text-muted'}" role="radio" aria-checked={pick === o.v} onclick={() => (pick = o.v as typeof pick)}>{o.l}</button>
						{/each}
					</div>
					{#if pick === 'month'}
						<input type="month" class="mt-3 w-full rounded-lg bg-raised px-3 py-2" bind:value={pickMonth} />
					{:else if pick === 'dates'}
						<div class="mt-3 flex items-center gap-2">
							<input type="date" class="min-w-0 flex-1 rounded-lg bg-raised px-3 py-2" aria-label="From" bind:value={pickFrom} />
							<span class="text-muted">to</span>
							<input type="date" class="min-w-0 flex-1 rounded-lg bg-raised px-3 py-2" aria-label="To" bind:value={pickTo} />
						</div>
					{/if}
				</section>
				<section>
					<h3 class="font-bold">Count</h3>
					<div class="mt-2 flex rounded-full bg-[#1f1f1f] p-1 text-sm" role="radiogroup">
						{#each [{ v: 'all', l: 'Everything' }, { v: 'solo', l: 'Solo' }, { v: 'party', l: 'Parties' }] as o (o.v)}
							<button class="flex-1 rounded-full py-2 {prefs.kind === o.v ? 'bg-[#3d3d3d] font-bold' : 'text-muted'}" role="radio" aria-checked={prefs.kind === o.v} onclick={() => setPrefs({ kind: o.v as RecapPrefs['kind'] })}>{o.l}</button>
						{/each}
					</div>
					<label class="mt-3 flex items-center justify-between gap-3">
						<span>Plays imported from YouTube Music (Google Takeout)</span>
						<input type="checkbox" class="h-5 w-5 accent-[#e6002e]" checked={prefs.imports} onchange={(e) => setPrefs({ imports: e.currentTarget.checked })} />
					</label>
					<p class="mt-3">A skipped song still counts after</p>
					<div class="mt-2 flex rounded-full bg-[#1f1f1f] p-1 text-sm" role="radiogroup">
						{#each [10, 30, 60] as s (s)}
							<button class="flex-1 rounded-full py-2 {prefs.minHeard === s ? 'bg-[#3d3d3d] font-bold' : 'text-muted'}" role="radio" aria-checked={prefs.minHeard === s} onclick={() => setPrefs({ minHeard: s })}>{s} s</button>
						{/each}
					</div>
				</section>
				<section>
					<h3 class="font-bold">Cards</h3>
					<p class="text-xs text-muted">Cards with too little to say are left out by themselves (party cards need an hour of parties).</p>
					<div class="mt-2 flex flex-col">
						{#each CARDS.filter((c) => c.id !== 'intro') as c (c.id)}
							<label class="flex min-h-12 items-center justify-between gap-3">
								<span>{c.name}</span>
								<input type="checkbox" class="h-5 w-5 accent-[#e6002e]" checked={!prefs.off.includes(c.id)} onchange={() => toggleCard(c.id)} />
							</label>
						{/each}
					</div>
				</section>
				{#if prefs.hiddenSongs.length || prefs.hiddenArtists.length}
					<section>
						<h3 class="font-bold">Left out</h3>
						<p class="text-xs text-muted">Still in your history, just not in your recap.</p>
						<div class="mt-2 flex flex-wrap gap-2">
							{#each prefs.hiddenArtists as a (a)}
								<button class="rounded-full border border-line px-3 py-1.5 text-sm" onclick={() => setPrefs({ hiddenArtists: prefs.hiddenArtists.filter((x) => x !== a) })}>{a} ✕</button>
							{/each}
							{#each prefs.hiddenSongs as id (id)}
								{@const s = raw?.topSongs.find((x) => x.song.id === id)?.song}
								<button class="rounded-full border border-line px-3 py-1.5 text-sm" onclick={() => setPrefs({ hiddenSongs: prefs.hiddenSongs.filter((x) => x !== id) })}>{s?.title ?? 'A song'} ✕</button>
							{/each}
						</div>
					</section>
				{/if}
			</div>
			<div class="absolute inset-x-0 bottom-0 flex justify-center bg-surface/95 px-4 pt-3 pb-[max(env(safe-area-inset-bottom),1rem)]">
				<button class="w-full max-w-md rounded-full bg-accent-strong py-3 font-bold" onclick={applyCustom}>Show this recap</button>
			</div>
		</div>
	{/if}
</div>
