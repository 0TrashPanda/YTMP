<script lang="ts">
	// The Room tab (party rooms, the picked design 2026-12-24): how to join, who's here, what the
	// room plays on with one room volume, and Leave room. Solo rooms keep the Queue tab instead.
	import { renderSVG } from 'uqr';
	import type { HostInfo, Participant } from '../protocol.gen';
	import type { RoomConnection } from '../room.svelte';
	import { DEFAULT_ROLE_COLOR } from '../permissions';
	import { playingOutputs, roomVolumeOf, setRoomVolume } from '../roomVolume';
	import { wheelAdjust } from '../wheel';
	import Icon from './Icon.svelte';

	let {
		room,
		host,
		onShare,
		onPlayOn,
		onPeople,
		onSettings,
		onLeave,
		onToast
	}: {
		room: RoomConnection;
		host: HostInfo | null;
		onShare: () => void;
		/** Missing when this device can't play or send music anywhere. */
		onPlayOn?: () => void;
		onPeople: () => void;
		/** Missing when you may not change the room. */
		onSettings?: () => void;
		onLeave: () => void;
		onToast: (text: string) => void;
	} = $props();

	const info = $derived(room.state?.room);
	const roles = $derived(room.state?.roles ?? []);
	// You first, then who's here, then who closed the app; TV screens aren't people.
	const people = $derived(
		[...(room.state?.participants ?? [])]
			.filter((p) => !p.screen)
			.sort((a, b) => Number(b.id === room.participantId) - Number(a.id === room.participantId) || Number(b.online) - Number(a.online))
	);
	const roleOf = (p: Participant) => roles.find((r) => r.id === p.roleId);
	const link = $derived(info ? `${host?.shareUrl ?? location.origin}/room/${info.code}` : '');
	const qr = $derived(link ? renderSVG(link, { whiteColor: '#ffffff', blackColor: '#000000', border: 1 }) : '');

	const outputs = $derived(room.state?.outputs ?? []);
	const active = $derived(outputs.filter((o) => o.active));
	const playing = $derived(playingOutputs(outputs));
	const volume = $derived(roomVolumeOf(playing));
	const mayChange = $derived(room.can('output_volume'));
	let showSpeakers = $state(false);

	async function copy() {
		try {
			await navigator.clipboard.writeText(link);
			onToast('Link copied');
		} catch {
			onToast(link);
		}
	}
</script>

<div class="flex flex-col gap-6 pb-6">
	<div class="flex items-center gap-2 pt-2">
		<h1 class="min-w-0 flex-1 truncate text-3xl font-bold">{info?.name ?? 'Room'}</h1>
		{#if onSettings}
			<button class="rounded-full p-2 hover:bg-white/10" aria-label="Room settings" onclick={onSettings}><Icon name="settings" size={24} /></button>
		{/if}
	</div>

	{#if info}
		<!-- How to join: the QR code and the code, and Invite (the share sheet picks the address). -->
		<div class="flex items-center gap-3 rounded-xl bg-raised p-3">
			<button class="h-16 w-16 shrink-0 overflow-hidden rounded-md bg-white [&>svg]:h-full [&>svg]:w-full" aria-label="Show the QR code" onclick={onShare}>
				{@html qr}
			</button>
			<div class="min-w-0 flex-1">
				<p class="text-xs text-muted">Join with code</p>
				<p class="truncate text-xl font-bold tracking-widest">{info.code}</p>
			</div>
			<button class="flex items-center gap-1.5 rounded-full bg-accent-strong px-4 py-2.5 text-sm font-medium text-white" onclick={onShare}><Icon name="share" size={18} />Invite</button>
			<button class="rounded-full p-2.5 ring-1 ring-line hover:bg-white/10" aria-label="Copy the link" onclick={copy}><Icon name="copy" size={20} /></button>
		</div>
	{/if}

	<section class="flex flex-col gap-3">
		<div class="flex items-baseline justify-between">
			<h2 class="text-xl font-bold">People</h2>
			<button class="text-sm text-muted hover:text-white" onclick={onPeople}>See all</button>
		</div>
		<div class="-mx-1 flex gap-3 overflow-x-auto px-1 pt-1 pb-1">
			{#each people as person (person.id)}
				{@const role = roleOf(person)}
				<button class="flex w-20 shrink-0 flex-col items-center gap-1 text-center" onclick={onPeople}>
					<span class="relative">
						<span
							class="flex h-12 w-12 items-center justify-center rounded-full text-lg font-medium text-white {person.id === room.participantId ? 'ring-2 ring-white ring-offset-2 ring-offset-bg' : ''}"
							style:background={role?.color ?? DEFAULT_ROLE_COLOR}>{person.name[0]?.toUpperCase()}</span
						>
						{#if !person.online}<span class="absolute -right-0.5 -bottom-0.5 h-3.5 w-3.5 rounded-full border-2 border-bg bg-muted"></span>{/if}
					</span>
					<span class="w-full truncate text-sm font-medium">{person.id === room.participantId ? 'You' : person.name}</span>
					<span class="w-full truncate text-xs text-muted">{!person.online ? 'App closed' : person.isOwner ? 'Host' : (role?.name ?? '')}</span>
				</button>
			{/each}
		</div>
	</section>

	<!-- What the room plays on, with one room volume (design C): read-only without the permission. -->
	<section class="flex flex-col gap-3 rounded-xl bg-raised p-4">
		<div class="flex items-center gap-2">
			<div class="min-w-0 flex-1">
				<h2 class="text-xl font-bold">Playing on</h2>
				<p class="truncate text-xs text-muted">
					{#if active.length}{active.length === 1 ? active[0].name : `${active.length} speakers`}{#if playing.length} · this phone's own volume stays separate{/if}{:else}Each phone plays on its own{/if}
				</p>
			</div>
			{#if onPlayOn}
				<button class="flex shrink-0 items-center gap-1.5 rounded-full px-3 py-2 text-sm font-medium ring-1 ring-line hover:bg-white/10" onclick={onPlayOn}><Icon name="cast" size={18} />Play on</button>
			{/if}
		</div>
		{#if volume !== null}
			<div class="flex items-center gap-2">
				<Icon name="volume" size={20} class="shrink-0" />
				<span class="flex-1 font-medium">{playing.length > 1 ? 'Room volume' : 'Volume'}</span>
				<span class="text-sm text-muted tabular-nums">{Math.round(volume * 100)}%</span>
			</div>
			<input
				type="range"
				class="w-full accent-white"
				min="0"
				max="1"
				step="0.02"
				value={volume}
				disabled={!mayChange}
				aria-label="Room volume: {playing.map((o) => o.name).join(', ')}"
				use:wheelAdjust
				onchange={(e) => setRoomVolume(room, playing, Number(e.currentTarget.value))}
			/>
			{#if !mayChange}<p class="text-xs text-muted">Only people who may change the volume can.</p>{/if}
		{/if}
		{#if active.length > 1}
			<button class="flex items-center gap-2 border-t border-line pt-3 text-left text-sm text-muted" aria-expanded={showSpeakers} onclick={() => (showSpeakers = !showSpeakers)}>
				<span class="min-w-0 flex-1 truncate">Speakers · {active.map((o) => o.name).join(', ')}</span>
				<Icon name={showSpeakers ? 'expand' : 'collapse'} size={20} />
			</button>
			{#if showSpeakers}
				<ul class="flex flex-col gap-1 text-sm">
					{#each active as o (o.id)}
						<li class="flex items-center gap-2">
							<span class="min-w-0 flex-1 truncate">{o.name}</span>
							{#if o.volume !== null}<span class="text-muted tabular-nums">{Math.round(o.volume * 100)}%</span>{/if}
						</li>
					{/each}
				</ul>
			{/if}
		{/if}
	</section>

	<button class="flex items-center gap-3 border-t border-line pt-4 text-left text-muted hover:text-white" onclick={onLeave}>
		<Icon name="logout" size={20} />Leave room
	</button>
</div>
