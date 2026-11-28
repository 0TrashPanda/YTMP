<script lang="ts">
	// Carrying on offline (carryOn.svelte.ts): on your server's room page in the desktop app, the
	// room moves to this computer when the connection is gone for a while and the song has ended
	// (or offers to, when others or speakers play it, or it's paused); on the computer's page,
	// it says the room plays here and goes back when your server answers.
	import { onDestroy } from 'svelte';
	import { awayState, canCarryOn, carryOn, decide, giveBack, watchSavedHere } from '../carryOn.svelte';
	import { onComputerPage } from '../offline';
	import { desktopApp } from '../ownModule.svelte';
	import type { RoomPlayer } from '../player.svelte';
	import type { RoomConnection } from '../room.svelte';
	import { positionNow } from '../sync';

	let { room, player, code }: { room: RoomConnection; player: RoomPlayer | null; code: string } = $props();

	const onServer = canCarryOn();
	const onComputer = onComputerPage() && !!desktopApp()?.host;

	// --- on your server's page ---
	/** When the connection went: this computer's clock, and the room's (for the server). */
	let goneAt: { local: number; host: number } | null = null;
	let offer = $state(false);
	let moving = $state(false);
	let error = $state('');

	function songEnded(): boolean {
		const s = room.state;
		const item = s?.nowPlaying?.item;
		if (!s || !item) return true;
		if (item.song.durationMs <= 0) return false;
		return positionNow(s.playback, room.hostNow()) >= item.song.durationMs - 300;
	}

	function onlyMe(): boolean {
		const s = room.state;
		if (!s) return false;
		return room.listeningAlone && s.participants.every((p) => p.id === room.me?.id || !p.online || p.screen);
	}

	async function move(next: boolean) {
		if (moving || !goneAt) return;
		moving = true;
		error = '';
		try {
			await carryOn(room, goneAt.host, next);
		} catch (e) {
			error = e instanceof Error ? e.message : String(e);
			moving = false;
		}
	}

	function check() {
		if (room.status === 'connected' || room.status === 'connecting' || room.status === 'rejected') {
			goneAt = null;
			offer = false;
			return;
		}
		goneAt ??= { local: Date.now(), host: room.hostNow() };
		const what = decide({
			goneMs: Date.now() - goneAt.local,
			onlyMe: onlyMe(),
			playingHere: !!player?.enabled,
			playing: !!room.state?.playback.playing,
			songEnded: songEnded()
		});
		offer = what === 'offer';
		if (what === 'move') void move(true);
	}

	// --- on the computer's page ---
	let away = $state(false);
	let serverBack = $state(false);
	let wentOn = $state(false);
	let returning = false;
	let lastItem: string | null = null;

	async function poll() {
		if (!away || returning) return;
		try {
			const state = await awayState(room.state?.room.code ?? code);
			away = state.away;
			serverBack = state.serverBack;
		} catch {
			// The host is busy: next time.
		}
	}

	/** Back to your server at a song change, or right away while paused. */
	async function maybeReturn(songChanged: boolean) {
		if (!away || !serverBack || returning) return;
		if (!songChanged && room.state?.playback.playing) return;
		returning = true;
		try {
			const result = await giveBack(room.state?.room.code ?? code);
			if (result === 'changed') {
				away = false;
				wentOn = true;
			}
		} catch {
			// Next time.
		} finally {
			returning = false;
		}
	}

	$effect(() => {
		if (!onComputer) return;
		const item = room.state?.nowPlaying?.item.itemId ?? null;
		const playing = room.state?.playback.playing;
		void playing;
		const changed = lastItem !== null && item !== lastItem;
		lastItem = item;
		void maybeReturn(changed);
	});

	let timer: ReturnType<typeof setInterval> | undefined;
	if (onServer) timer = setInterval(check, 1000);
	if (onComputer) {
		void watchSavedHere();
		void (async () => {
			try {
				const state = await awayState(code);
				away = state.away;
				serverBack = state.serverBack;
			} catch {
				away = false;
			}
		})();
		timer = setInterval(() => void poll().then(() => maybeReturn(false)), 15_000);
	}
	onDestroy(() => clearInterval(timer));
</script>

{#if onServer && (offer || moving || error)}
	<div class="flex flex-wrap items-center justify-center gap-x-3 gap-y-1 bg-raised px-4 py-1 text-center text-sm text-muted" role="status">
		{#if moving}
			<span>Your server can't be reached: carrying on on this computer…</span>
		{:else}
			<span>Your server can't be reached.</span>
			<button class="text-white underline" onclick={() => move(false)}>Keep listening on this computer</button>
		{/if}
		{#if error}<span class="text-accent">{error}</span>{/if}
	</div>
{:else if onComputer && away}
	<div class="bg-raised px-4 py-1 text-center text-sm text-muted" role="status">
		{serverBack ? 'Your server is back: this room goes back at the next song.' : 'Playing on this computer: your server can’t be reached.'}
	</div>
{:else if onComputer && wentOn}
	<div class="flex flex-wrap items-center justify-center gap-x-3 gap-y-1 bg-raised px-4 py-1 text-center text-sm text-muted" role="status">
		<span>Your server’s room went on without you; this one stays on this computer.</span>
		<button class="text-white underline" onclick={() => desktopApp()?.openHome?.(`/room/${room.state?.room.code ?? code}`)}>Open it</button>
	</div>
{/if}
