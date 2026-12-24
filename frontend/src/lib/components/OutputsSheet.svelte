<script lang="ts">
	import { modal } from '../modal';
	import { wheelAdjust } from '../wheel';
	import { swipeDown } from '../swipeDown';
	// "Play on": this device (with its sync adjustment and volume) and the speakers and TVs the host found.
	import { MediaQuery } from 'svelte/reactivity';
	import { rememberOutput } from '../playOn';
	import { castScreen, unlinkScreen } from '../api';
	import { nativeBridge, type CastScreenState, type NearbyState } from '../native';
	import {
		computerSpeakers,
		hasComputerSpeakers,
		playOnComputerSpeaker,
		setComputerSpeakerVolume,
		setComputerTvVolume,
		showOnComputerTv,
		stopComputerSpeaker,
		stopComputerTv
	} from '../computerSpeakers';
	import type { RoomPlayer } from '../player.svelte';
	import type { RoomConnection } from '../room.svelte';
	import { saved } from '../storage';
	import SwitchBox from './SwitchBox.svelte';
	import Icon from './Icon.svelte';
	import NumberField from './NumberField.svelte';

	let {
		room,
		player,
		onClose,
		onToast
	}: { room: RoomConnection; player: RoomPlayer; onClose: () => void; onToast: (text: string) => void } = $props();

	const outputs = $derived(room.state?.outputs ?? []);
	const phone = new MediaQuery('max-width: 639px');

	async function toggle(outputId: string, active: boolean, screen = false) {
		const error = await room.run({ kind: 'SetOutput', outputId, active, screen });
		if (error && !room.wasNoticed(error)) onToast(error.message);
		else if (active && !screen) rememberOutput(outputId);
	}


	/**
	 * Room volume (2 or more of the room's speakers playing, the picked design C, 2026-12-24): one
	 * slider for all of them, which keeps how loud they are next to each other (each moves by the
	 * same factor; the loudest is where the slider is). Each speaker's own slider stays below.
	 * Same permission as each speaker's (output_volume); nothing new in the room.
	 */
	const playing = $derived(outputs.filter((o) => o.active && o.volume !== null));
	const roomVolume = $derived(playing.length > 1 ? Math.max(...playing.map((o) => o.volume ?? 0)) : null);
	function setRoomVolume(target: number) {
		const loudest = roomVolume ?? 0;
		for (const o of playing) setVolume(o.id, Math.min(1, Math.max(0, loudest > 0 ? ((o.volume ?? 0) * target) / loudest : target)));
	}

	function setVolume(outputId: string, volume: number) {
		room.run({ kind: 'SetOutputVolume', outputId, volume });
	}

	// Your other devices (the same account) in this room: switch "Play here" there on or off when
	// they allow it, and their volume while they play (docs/features/playback-and-outputs.md#your-devices).
	const myDevices = $derived.by(() => {
		const me = room.me;
		if (!me?.accountId) return [];
		return (room.state?.participants ?? []).filter(
			(p) => p.id !== me.id && p.accountId === me.accountId && !p.screen && p.online && (p.listening || p.remotePlay)
		);
	});

	async function setDeviceListening(participantId: string, on: boolean) {
		const error = await room.run({ kind: 'SetDeviceListening', participantId, on });
		if (error) onToast(error.message);
	}

	async function setDeviceVolume(participantId: string, volume: number) {
		const error = await room.run({ kind: 'SetDeviceVolume', volume, participantId });
		if (error) onToast(error.message);
	}

	// Speakers and TVs on this phone's own network that the host can't reach (a room on a
	// server): the app plays the room there itself, getting the audio from the phone, and a TV
	// can show the party screen instead (docs/features/playback-and-outputs.md#host-outputs).
	// Older apps (bridge 7) only know the TVs, for the party screen.
	function readNearby(): NearbyState | null {
		try {
			if (nativeBridge?.nearby) return JSON.parse(nativeBridge.nearby()) as NearbyState;
			if (nativeBridge?.castScreens) {
				const old = JSON.parse(nativeBridge.castScreens()) as CastScreenState;
				return { devices: old.devices.map((d) => ({ ...d, kind: 'chromecast' as const })), shown: old.shown, playing: null };
			}
		} catch {
			// No app, or an app that doesn't know.
		}
		return null;
	}
	let near = $state(readNearby());
	// The desktop app: its own host plays the room on speakers near this computer (computerSpeakers.ts).
	const onDesktop = !nativeBridge && hasComputerSpeakers();
	const canPlayNear = !!nativeBridge?.playNearby || onDesktop;
	/** The party screen on a TV: the phone app and the desktop app show it. */
	const canShowScreen = !!nativeBridge?.showCastScreen || onDesktop;
	/** Desktop: the host answered once (until then, "no speakers found" would be too soon). */
	let looked = $state(!onDesktop);
	$effect(() => {
		if (!onDesktop) return;
		let open = true;
		const look = () =>
			computerSpeakers().then((state) => {
				if (!open) return;
				looked = true;
				if (state) near = state;
			});
		void look();
		const timer = setInterval(look, LOOK_EVERY_MS);
		return () => {
			open = false;
			clearInterval(timer);
		};
	});
	const nearDevices = $derived(
		room.can('listen_locally')
			? (near?.devices ?? []).filter((d) => !outputs.some((o) => o.id === d.id) && (canPlayNear || d.kind === 'chromecast'))
			: []
	);
	const ourPage = $derived(`${location.origin}/tv#cast=${encodeURIComponent(room.roomCode)}.`);
	let starting = $state<string | null>(null);
	const answers = new Map<string, (error: string | null) => void>();
	/** The phone app: what waits for its next state (it says nothing when a switch did nothing). */
	const nearChanged: (() => void)[] = [];
	const NEAR_ANSWER_MS = 15_000;
	function nextNearState(): Promise<void> {
		return new Promise((resolve) => {
			nearChanged.push(resolve);
			setTimeout(resolve, NEAR_ANSWER_MS);
		});
	}

	$effect(() => {
		if (!near) return;
		window.__ytmpNative = {
			...window.__ytmpNative,
			onNearby: (state) => {
				near = state;
				for (const done of nearChanged.splice(0)) done();
			},
			onCastScreens: (state) => {
				if (!canPlayNear) near = { devices: state.devices.map((d) => ({ ...d, kind: 'chromecast' })), shown: state.shown, playing: null };
			},
			onCastScreenShown: (deviceId, error) => {
				answers.get(deviceId)?.(error);
				answers.delete(deviceId);
			}
		};
		return () => {
			window.__ytmpNative = { ...window.__ytmpNative, onNearby: undefined, onCastScreens: undefined, onCastScreenShown: undefined };
			for (const answer of answers.values()) answer(null);
			for (const done of nearChanged.splice(0)) done();
			answers.clear();
		};
	});

	function shownHere(deviceId: string) {
		return near?.shown.find((s) => s.deviceId === deviceId) ?? null;
	}

	/** The speaker plays a room from this phone: this one (with its volume), or another. */
	function playingOn(deviceId: string) {
		const speaker = near?.playing?.speakers.find((s) => s.id === deviceId);
		return speaker ? { here: near?.playing?.roomCode === room.roomCode, volume: speaker.volume } : null;
	}

	/** Desktop: what the host does, with its answer as the new state, or why not. */
	async function onComputer(change: Promise<NearbyState>) {
		try {
			near = await change;
		} catch (e) {
			onToast(e instanceof Error ? e.message : 'That speaker could not be reached');
		}
	}

	function setNearVolume(deviceId: string, volume: number) {
		if (onDesktop) void onComputer(setComputerSpeakerVolume(deviceId, volume));
		else nativeBridge?.setNearbyVolume?.(deviceId, volume);
	}

	/** The TV's own volume while it shows this room's party screen (the page plays at full volume). */
	const canSetTvVolume = onDesktop || !!nativeBridge?.setCastScreenVolume;
	function setTvVolume(deviceId: string, volume: number) {
		if (onDesktop) void onComputer(setComputerTvVolume(deviceId, volume));
		else nativeBridge?.setCastScreenVolume?.(deviceId, volume);
	}

	/** Done when the speaker's new state is known (the box then shows it). */
	async function playNear(device: { id: string }, on: boolean): Promise<void> {
		const guestToken = saved.guestToken(room.roomCode);
		if (on && !guestToken) return;
		if (onDesktop) {
			await onComputer(on && guestToken ? playOnComputerSpeaker(device.id, { hostUrl: location.origin, code: room.roomCode, guestToken }) : stopComputerSpeaker(device.id));
			return;
		}
		const answer = nextNearState();
		if (!on) nativeBridge?.stopNearby?.(device.id);
		else {
			// A TV does one thing at a time: the music here instead of the party screen.
			if (shownHere(device.id)) nativeBridge?.stopCastScreen?.(device.id);
			nativeBridge?.playNearby?.(device.id, JSON.stringify({ hostUrl: location.origin, code: room.roomCode, guestToken }));
		}
		await answer;
	}

	/** Done when the TV's new state is known (the box then shows it). */
	async function showOnTv(device: { id: string; name: string }, on: boolean): Promise<void> {
		if (!on) {
			if (onDesktop) return onComputer(stopComputerTv(device.id));
			const answer = nextNearState();
			nativeBridge?.stopCastScreen?.(device.id);
			return answer;
		}
		const guestToken = saved.guestToken(room.roomCode);
		// The party screen plays the music itself (on the desktop, its host stops the music there).
		if (!onDesktop && playingOn(device.id)) nativeBridge?.stopNearby?.(device.id);
		if (!guestToken || !canShowScreen) return;
		starting = device.id;
		try {
			const screen = await castScreen(room.roomCode, guestToken, device.name);
			const url = `${location.origin}/tv#cast=${encodeURIComponent(screen.roomCode)}.${encodeURIComponent(screen.guestToken)}`;
			const error = onDesktop
				? await showOnComputerTv(device.id, url).then(
						(state) => ((near = state), null),
						(e: unknown) => (e instanceof Error ? e.message : String(e))
					)
				: await new Promise<string | null>((resolve) => {
						answers.set(device.id, resolve);
						nativeBridge?.showCastScreen?.(device.id, url);
					});
			if (error) {
				onToast(`${device.name} didn't show it: ${error}`);
				unlinkScreen(screen.roomCode, screen.guestToken).catch(() => {});
			}
		} catch (e) {
			onToast(e instanceof Error ? e.message : String(e));
		} finally {
			starting = null;
		}
	}

	let showSync = $state(false);
	const SYNC_RANGE_MS = 500;

	function nudgeSync(deltaMs: number) {
		player.setSyncOffset(Math.max(-SYNC_RANGE_MS, Math.min(SYNC_RANGE_MS, player.syncOffsetMs + deltaMs)));
	}

	const LOOK_EVERY_MS = 2_000;
</script>

<div class="fixed inset-0 z-50 flex items-end justify-center bg-black/60 sm:items-center" role="presentation" onclick={onClose}>
	<!-- Keys: use:modal (Escape, Tab). The click only keeps it from reaching the backdrop. -->
	<!-- svelte-ignore a11y_click_events_have_key_events -->
	<div
		class="sheet flex max-h-screen-85 w-full max-w-sm flex-col gap-3 overflow-y-auto rounded-t-2xl bg-surface p-6 ring-1 ring-line sm:rounded-2xl"
		use:swipeDown={onClose}
		role="dialog"
		aria-label="Play on"
		tabindex="-1"
		onclick={(e) => e.stopPropagation()}
		use:modal={() => onClose()}
	>
		<div class="flex items-center justify-between">
			<h2 class="text-lg font-bold">Play on</h2>
			<button class="hit rounded-full p-1 text-muted hover:bg-raised" aria-label="Close" onclick={onClose}><Icon name="close" /></button>
		</div>

		<div class="flex flex-col gap-2 rounded-xl bg-raised p-3">
			<label class="-mx-3 -my-1 flex min-h-12 items-center gap-3 px-3.5" data-listen-toggle>
				<Icon name="headphones" size={20} class={player.enabled ? 'text-accent' : 'text-muted'} />
				<span class="min-w-0 flex-1 truncate">{phone.current ? 'This phone' : onDesktop ? 'This computer' : 'This device'}</span>
				<SwitchBox checked={player.enabled} onchange={(on) => (on ? player.enable() : player.disable())} />
			</label>
			{#if player.enabled}
				{#if !phone.current}
					<div class="flex items-center gap-3">
						<input
							type="range"
							class="min-w-0 flex-1 accent-white"
							min="0"
							max="1"
							step="0.01"
							value={player.volume}
							aria-label="Volume"
							use:wheelAdjust
							oninput={(e) => player.setVolume(Number(e.currentTarget.value))}
						/>
						<NumberField value={Math.round(player.volume * 100)} min={0} max={100} unit="%" label="Volume in percent" class="bg-surface py-1.5" onchange={(v) => player.setVolume(v / 100)} />
					</div>
				{/if}
				<button class="-my-1 flex min-h-12 items-center gap-2 self-start text-sm text-muted hover:text-white" onclick={() => (showSync = !showSync)}>
					<Icon name="tune" size={16} />
					Sync adjustment: {player.syncOffsetMs === 0 ? 'none' : `${Math.abs(player.syncOffsetMs)} ms ${player.syncOffsetMs > 0 ? 'earlier' : 'later'}`}
				</button>
				{#if showSync}
					<div class="flex items-center gap-2 text-sm">
						<button class="rounded-full bg-surface px-3 py-1 hover:bg-line" onclick={() => nudgeSync(-10)}>Later</button>
						<input
							type="range"
							class="min-w-0 flex-1 accent-white"
							min={-SYNC_RANGE_MS}
							max={SYNC_RANGE_MS}
							step="10"
							value={player.syncOffsetMs}
							aria-label="Sync adjustment in milliseconds"
							use:wheelAdjust={10}
							oninput={(e) => player.setSyncOffset(Number(e.currentTarget.value))}
						/>
						<button class="rounded-full bg-surface px-3 py-1 hover:bg-line" onclick={() => nudgeSync(10)}>Earlier</button>
					</div>
					<div class="flex items-center gap-2 text-sm text-muted">
						<NumberField
							value={player.syncOffsetMs}
							min={-SYNC_RANGE_MS}
							max={SYNC_RANGE_MS}
							unit="ms"
							label="Sync adjustment in milliseconds (more is earlier)"
							class="bg-surface py-1.5 text-white"
							onchange={(v) => player.setSyncOffset(v)}
						/>
						<span>earlier (a minus makes it later)</span>
					</div>
					<p class="text-xs text-muted">
						Is this device behind the others (for example on Bluetooth)? Move it to <em>earlier</em>. Saved on this device.
						{#if player.syncOffsetMs !== 0}
							<button class="underline" onclick={() => player.setSyncOffset(0)}>Reset</button>
						{/if}
					</p>
				{/if}
			{/if}
		</div>

		{#if myDevices.length > 0}
			<p class="-mb-1 mt-1 text-xs font-medium text-muted">Your other devices</p>
		{/if}
		{#each myDevices as device (device.id)}
			{@const name = device.device || 'Another device'}
			<div class="flex flex-col gap-2 rounded-xl bg-raised p-3">
				<label class="-mx-3 -my-1 flex min-h-12 items-center gap-3 px-3.5">
					<Icon name={/ on (Windows|Mac|Linux|ChromeOS)$/.test(name) ? 'computer' : 'phone'} size={20} class={device.listening ? 'text-accent' : 'text-muted'} />
					<span class="min-w-0 flex-1 truncate">{name}</span>
					{#if device.remotePlay}
						<SwitchBox checked={device.listening} disabled={!device.listening && !device.canStartSound} label="Play on {name}" onchange={(on) => setDeviceListening(device.id, on)} />
					{/if}
				</label>
				{#if device.remotePlay && !device.listening && !device.canStartSound}
					<p class="pl-8 text-xs text-muted">Click once in YTMP on that device first: a browser only plays sound after that.</p>
				{/if}
				{#if !device.listening}
					<!-- Not playing: no volume to set. -->
				{:else if device.volume !== null}
					<input
						type="range"
						class="w-full accent-white"
						min="0"
						max="1"
						step="0.02"
						value={device.volume}
						aria-label="Volume of {name}"
						use:wheelAdjust
						onchange={(e) => setDeviceVolume(device.id, Number(e.currentTarget.value))}
					/>
				{:else}
					<p class="pl-8 text-xs text-muted">Its volume can only be changed there (update YTMP on it).</p>
				{/if}
			</div>
		{/each}

		{#if roomVolume !== null}
			<div class="flex flex-col gap-2 rounded-xl bg-raised p-3">
				<div class="flex items-center gap-3">
					<Icon name="volume" size={20} class="shrink-0" />
					<span class="min-w-0 flex-1 font-medium">Room volume</span>
					<span class="text-sm text-muted tabular-nums">{Math.round(roomVolume * 100)}%</span>
				</div>
				<input
					type="range"
					class="w-full accent-white"
					min="0"
					max="1"
					step="0.02"
					value={roomVolume}
					disabled={!room.can('output_volume')}
					aria-label="Room volume: {playing.map((o) => o.name).join(', ')}"
					use:wheelAdjust
					onchange={(e) => setRoomVolume(Number(e.currentTarget.value))}
				/>
				<p class="text-xs text-muted">{room.can('output_volume') ? `${playing.map((o) => o.name).join(', ')} together, as loud next to each other as now.` : 'Only people who may change the volume can.'}</p>
			</div>
		{/if}
		{#each outputs as output (output.id)}
			<div class="flex flex-col gap-2 rounded-xl bg-raised p-3">
				<label class="-mx-3 -my-1 flex min-h-12 items-center gap-3 px-3.5">
					<Icon name={output.kind === 'chromecast' ? 'cast' : output.kind === 'youtube_tv' ? 'tv' : 'speaker'} size={20} class={output.active ? 'text-accent' : 'text-muted'} />
					<span class="min-w-0 flex-1 truncate">{output.name}</span>
					<SwitchBox checked={output.active} disabled={!room.can('change_outputs')} onchange={(on) => toggle(output.id, on, false)} />
				</label>
				{#if output.kind === 'chromecast'}
					<!-- TVs and displays: the party screen, which plays the music too (docs/features/ui/party-screen.md). -->
					<label class="flex items-center gap-3 pl-8 text-sm">
						<span class="min-w-0 flex-1 {output.screen ? 'text-white' : 'text-muted'}">Show the party screen (TVs and displays)</span>
						<SwitchBox small checked={output.screen} disabled={!room.can('change_outputs')} onchange={(on) => toggle(output.id, on || output.active, on)} />
					</label>
				{/if}
				{#if output.active && output.volume !== null}
					<div class="flex items-center gap-3">
						<input
							type="range"
							class="min-w-0 flex-1 accent-white"
							min="0"
							max="1"
							step="0.02"
							value={output.volume}
							disabled={!room.can('output_volume')}
							aria-label="Volume of {output.name}"
							use:wheelAdjust
							onchange={(e) => setVolume(output.id, Number(e.currentTarget.value))}
						/>
						<NumberField
							value={Math.round(output.volume * 100)}
							min={0}
							max={100}
							unit="%"
							label="Volume of {output.name} in percent"
							disabled={!room.can('output_volume')}
							class="bg-surface py-1.5"
							onchange={(v) => setVolume(output.id, v / 100)}
						/>
					</div>
				{/if}
			</div>
		{/each}
		{#if nearDevices.length > 0}
			<p class="-mb-1 mt-1 text-xs font-medium text-muted">Near this {onDesktop ? 'computer' : 'phone'} (it plays from here)</p>
		{/if}
		{#each nearDevices as device (device.id)}
			{@const shown = shownHere(device.id)}
			{@const showsHere = !!shown?.url.startsWith(ourPage)}
			{@const plays = playingOn(device.id)}
			<div class="flex flex-col gap-2 rounded-xl bg-raised p-3">
				{#if canPlayNear}
					<label class="-mx-3 -my-1 flex min-h-12 items-center gap-3 px-3.5">
						<Icon name={device.kind === 'chromecast' ? 'cast' : device.kind === 'youtube_tv' ? 'tv' : 'speaker'} size={20} class={plays?.here || showsHere ? 'text-accent' : 'text-muted'} />
						<span class="min-w-0 flex-1 truncate">{device.name}</span>
						<SwitchBox checked={!!plays?.here} disabled={starting === device.id} onchange={(on) => playNear(device, on)} />
					</label>
				{/if}
				{#if device.kind === 'chromecast' && canShowScreen}
					<label class="-mx-3 -my-1 flex min-h-12 items-center gap-3 {canPlayNear ? 'pr-4 pl-11.5 text-sm' : 'px-3.5'}">
						{#if !canPlayNear}<Icon name="tv" size={20} class={showsHere ? 'text-accent' : 'text-muted'} />{/if}
						<span class="min-w-0 flex-1 {canPlayNear ? (showsHere ? 'text-white' : 'text-muted') : 'truncate'}">
							{canPlayNear ? 'Show the party screen (TVs and displays)' : device.name}
						</span>
						<SwitchBox small={canPlayNear} checked={showsHere} disabled={starting !== null} onchange={(on) => showOnTv(device, on)} />
					</label>
				{/if}
				{#if plays?.here && plays.volume !== null}
					<div class="flex items-center gap-3">
						<input
							type="range"
							class="min-w-0 flex-1 accent-white"
							min="0"
							max="1"
							step="0.02"
							value={plays.volume}
							aria-label="Volume of {device.name}"
							use:wheelAdjust
							onchange={(e) => setNearVolume(device.id, Number(e.currentTarget.value))}
						/>
						<NumberField
							value={Math.round(plays.volume * 100)}
							min={0}
							max={100}
							unit="%"
							label="Volume of {device.name} in percent"
							class="bg-surface py-1.5"
							onchange={(v) => setNearVolume(device.id, v / 100)}
						/>
					</div>
				{/if}
				{#if showsHere && canSetTvVolume && shown?.volume != null}
					<div class="flex items-center gap-3">
						<input
							type="range"
							class="min-w-0 flex-1 accent-white"
							min="0"
							max="1"
							step="0.02"
							value={shown.volume}
							aria-label="Volume of {device.name}"
							use:wheelAdjust
							onchange={(e) => setTvVolume(device.id, Number(e.currentTarget.value))}
						/>
						<NumberField
							value={Math.round(shown.volume * 100)}
							min={0}
							max={100}
							unit="%"
							label="Volume of {device.name} in percent"
							class="bg-surface py-1.5"
							onchange={(v) => setTvVolume(device.id, v / 100)}
						/>
					</div>
				{/if}
				{#if starting === device.id}
					<p class="pl-8 text-xs text-muted">Starting on the TV…</p>
				{:else if (plays && !plays.here) || (shown && !showsHere)}
					<p class="pl-8 text-xs text-muted">Plays another room now. Switch on for this one.</p>
				{:else if !canPlayNear}
					<p class="pl-8 text-xs text-muted">Shows the party screen and plays the music. Found by this phone.</p>
				{/if}
			</div>
		{/each}
		{#if outputs.length === 0 && nearDevices.length === 0 && looked}
			<p class="text-sm text-muted">
				No speakers or TVs found. Chromecasts (and speakers with Chromecast built in) and Sonos speakers on the host's network{onDesktop ? ' or this computer’s' : ''} show up here.
			</p>
		{/if}
		<p class="text-xs text-muted">Speakers and TVs play for everyone in the room. This device only plays for you.</p>
	</div>
</div>
