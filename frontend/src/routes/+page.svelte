<script lang="ts">
	import { MediaQuery } from 'svelte/reactivity';
	import { resumePending } from '../lib/appQuit';
	import { modal } from '../lib/modal';
	import { goto } from '$app/navigation';
	import { onDestroy, onMount } from 'svelte';
	import { identity, logInOnce, type Identity } from '../lib/account';
	import { ApiRequestError, closeRoom, createRoom, getHost, getRoom, getRoomsElsewhere, linkAuthServer, listRooms, moveRoomHere } from '../lib/api';
	import Icon from '../lib/components/Icon.svelte';
	import AvatarMenu from '../lib/components/AvatarMenu.svelte';
	import SettingsScreen, { type SettingsSection } from '../lib/components/settings/SettingsScreen.svelte';
	import { youtube } from '../lib/youtube.svelte';
	import { nativeBridge, type NearbyRoom } from '../lib/native';
	import { hasComputerRooms, openComputerRoom, watchComputerRooms } from '../lib/computerRooms';
	import { roomLine, roomTitle } from '../lib/roomLabels';
	import RoomCovers from '../lib/components/RoomCovers.svelte';
	import { desktopApp } from '../lib/ownModule.svelte';
	import type { HostInfo, RoomInfo, RoomOpenMode, RoomVisibility, SyncedRoom } from '../lib/protocol.gen';
	import { settings } from '../lib/settings.svelte';
	import { saved } from '../lib/storage';
	import SharedSong from '../lib/components/SharedSong.svelte';
	import SongShareSheet from '../lib/components/SongShareSheet.svelte';
	import SaveSheet from '../lib/components/SaveSheet.svelte';
	import PlayItIn, { type RoomChoice } from '../lib/components/PlayItIn.svelte';
	import { onSharedSong, roomLinkWith, type SharedAction } from '../lib/share.svelte';
	import type { Song } from '../lib/protocol.gen';
	import { swipeDown } from '../lib/swipeDown';

	let name = $state(saved.displayName);
	let code = $state('');
	let roomName = $state('');
	/** A room code of your own choosing (empty: a random one). */
	let roomCode = $state('');
	const codeOk = $derived(!roomCode.trim() || /^[A-Za-z0-9]{3,12}$/.test(roomCode.trim()));
	/** The host said the chosen code is taken (shown at the code, not at the bottom). */
	let codeTaken = $state<string | null>(null);
	$effect(() => {
		void roomCode;
		codeTaken = null;
	});
	let error = $state<string | null>(null);
	let busy = $state(false);

	let host = $state<HostInfo | null>(null);
	let myRooms = $state<RoomInfo[]>([]);
	const wide = new MediaQuery('min-width: 1024px');
	/** On phones your rooms are above Join and Host: only the first few, so those stay near. */
	const FIRST_ROOMS = 4;
	let allRooms = $state(false);
	/** Start a room: the name and code fields are open (Change). */
	let changing = $state(false);
	/** Your rooms came in (or couldn't, or take too long to wait for). */
	let roomsKnown = $state(false);
	/** It takes long: show what there is. */
	let slow = $state(false);
	let nearby = $state<NearbyRoom[]>([]);
	// The desktop app on your server's page finds them with its own host; on a phone's page it goes back to your server.
	const computerRooms = hasComputerRooms();
	let stopComputerRooms = () => {};
	/** Logged in with an account this host accepts. */
	let me = $state<Identity | null>(null);
	let authUrl = $state('');
	let editingAuth = $state(false);
	let hideFromHistory = $state(saved.hideFromHistory);
	let profileOpen = $state(false);
	let settingsAt = $state<SettingsSection | null | undefined>(undefined);
	let settingsScreen = $state<SettingsScreen>();
	let toastText = $state<string | null>(null);
	function showToast(text: string) {
		toastText = text;
		setTimeout(() => toastText === text && (toastText = null), 3000);
	}

	// A song another phone shared with this one (held against it, or Share → YTMP) while no room
	// is open: its song screen; playing it asks where first (Play it in).
	let shared = $state<
		{ kind: 'song'; songId: string } | { kind: 'pick'; song: Song; action: SharedAction } | { kind: 'share'; song: Song } | { kind: 'save'; song: Song } | null
	>(null);
	let stopShared = () => {};
	const PICK_TITLES: Record<SharedAction, string> = { play: 'Play it in', next: 'Play it next in', end: 'Add it to the queue in', radio: 'Start its radio in' };
	const roomChoices = $derived.by((): RoomChoice[] => {
		const pick = shared?.kind === 'pick' ? shared : null;
		if (!pick) return [];
		const go = (path: string) => () => {
			shared = null;
			saved.displayName = name.trim() || saved.displayName;
			void goto(roomLinkWith(path, pick.song.id, pick.action));
		};
		return [
			...myRooms.map((r) => ({ key: `mine:${r.code}`, name: r.name, where: onThisPhone ? 'On this phone' : `On ${location.host}`, open: go(`/room/${r.code}`) })),
			...nearby.map((r) => ({
				key: `near:${r.url}:${r.code}`,
				name: r.name,
				where: 'Nearby',
				open: () => {
					shared = null;
					location.href = roomLinkWith(`${r.url}/room/${r.code}`, pick.song.id, pick.action);
				}
			}))
		];
	});
	async function newSoloRoom(song: Song, action: SharedAction) {
		shared = null;
		await attempt(async () => {
			const created = await createRoom(name.trim() ? defaultRoomName : 'Solo room', 'private', me?.token ?? null, null, null);
			saved.setOwnerToken(created.code, created.ownerToken);
			await goto(roomLinkWith(`/room/${created.code}`, song.id, action));
		});
	}
	$effect(() => {
		saved.hideFromHistory = hideFromHistory;
	});

	const validName = $derived(!!me || (name.trim().length > 0 && name.trim().length <= 32));
	/** The page is shown by the phone that hosts it: it can host rooms itself. */
	const onThisPhone = $derived(host?.kind === 'phone' && host.canCreateRooms);
	/** The desktop app on this computer's own page: your server can't be reached, so it plays offline here. */
	const onThisComputer = $derived(host?.kind === 'computer' && host.canCreateRooms);
	const defaultRoomName = $derived(name.trim() ? `${name.trim()}'s room` : 'Room name');

	onMount(async () => {
		if (await reopen()) return;
		// Not when the app went back into a room: that room shows it.
		stopShared = onSharedSong((songId) => (shared = { kind: 'song', songId }));
		setTimeout(() => (slow = true), 400);
		setTimeout(() => (roomsKnown = true), 1500);
		try {
			host = await getHost();
			me = await logInOnce(host);
			if (me) name = me.account.displayName;
			if (onThisPhone || onThisComputer) myRooms = await listRooms();
			else if (host.kind === 'server') myRooms = await serverRooms();
			if (me) loadElsewhere();
		} catch (e) {
			error = e instanceof Error ? e.message : "Can't reach the host";
		}
		roomsKnown = true;
		if (nativeBridge) {
			nearby = JSON.parse(nativeBridge.nearbyRooms());
			// The room list is the app's first page: Back from here puts the app away.
			window.__ytmpNative = { ...window.__ytmpNative, onNearbyRooms: (rooms) => (nearby = rooms), onBack };
			youtube.load();
		}
		if (computerRooms && host?.kind === 'server') stopComputerRooms = watchComputerRooms((rooms) => (nearby = rooms));
		// Opened offline: straight into the room here (once per start of the window; back here, it stays).
		if (onThisComputer && !sessionStorage.getItem(OFFLINE_ENTERED)) {
			sessionStorage.setItem(OFFLINE_ENTERED, '1');
			await playOffline();
		}
	});

	const OFFLINE_ENTERED = 'ytmp.offlineEntered';

	/** The room on this computer (the newest), or a new solo room. */
	async function playOffline() {
		await attempt(async () => {
			const room = myRooms[0];
			saved.displayName = name.trim() || saved.displayName || 'Me';
			if (room) {
				await goto(`/room/${room.code}`);
				return;
			}
			const created = await createRoom('Offline', 'private', null, null, null);
			saved.setOwnerToken(created.code, created.ownerToken);
			await goto(`/room/${created.code}`);
		});
	}

	let tryingServer = $state(false);

	/** Back to your server, when it can be reached again. */
	async function tryServer() {
		tryingServer = true;
		error = '';
		try {
			await desktopApp()?.openHome?.();
		} catch (e) {
			error = typeof e === 'string' ? e : e instanceof Error ? e.message : "Can't reach your server";
		} finally {
			tryingServer = false;
		}
	}

	/**
	 * The app was closed in a room: back into it, if that's set for its kind (Settings → App) and
	 * it's still there. True when it goes there.
	 */
	async function reopen(): Promise<boolean> {
		const last = saved.lastRoom;
		saved.lastRoom = null;
		// Restarted for an update while it played there: always back (it plays on, appQuit.ts).
		const wanted = last && (resumePending(last.code) || (last.solo ? settings.reopenSolo.value : settings.reopenParty.value));
		if (!(nativeBridge || window.YtmpDesktop) || !last || !wanted) return false;
		try {
			const room = await getRoom(last.code);
			await goto(`/room/${room.code}`, { replaceState: true });
			return true;
		} catch {
			return false;
		}
	}

	function closeSettings() {
		settingsAt = undefined;
		// Logged in or out meanwhile.
		if (host) me = identity.get(host.authServers);
	}

	// The phone's Back button: settings go back a step, then close; then the avatar menu.
	function onBack(): 'handled' | 'exit' {
		if (shared) shared = null;
		else if (settingsAt !== undefined) {
			if (!settingsScreen?.back()) closeSettings();
		} else if (profileOpen) profileOpen = false;
		else return 'exit';
		return 'handled';
	}

	onDestroy(() => {
		finishClosing();
		stopShared();
		stopComputerRooms();
		if (window.__ytmpNative) window.__ytmpNative = { ...window.__ytmpNative, onNearbyRooms: undefined, onBack: undefined };
	});

	/**
	 * A button pressed while something it needs is missing (a name, a code) says what, at that
	 * field: it gets the focus, shakes and says it, instead of the button just looking faded.
	 */
	let nameInput = $state<HTMLInputElement>();
	let joinCodeInput = $state<HTMLInputElement>();
	let roomCodeInput = $state<HTMLInputElement>();
	let missing = $state<{ field: 'name' | 'joinCode' | 'roomCode'; text: string | null } | null>(null);
	let shaking = $state<string | null>(null);
	$effect(() => {
		void name;
		void code;
		void roomCode;
		missing = null;
	});

	function needs(fields: ('name' | 'joinCode' | 'roomCode')[]): boolean {
		for (const field of fields) {
			if (field === 'name' && !validName) return flag(field, 'Enter your name first', nameInput);
			if (field === 'joinCode' && !code.trim()) return flag(field, "Enter the room's code", joinCodeInput);
			// It already says what's wrong under it.
			if (field === 'roomCode' && !codeOk) return flag(field, null, roomCodeInput);
		}
		return false;
	}

	function flag(field: 'name' | 'joinCode' | 'roomCode', text: string | null, input: HTMLInputElement | undefined): true {
		missing = { field, text };
		input?.focus();
		shaking = field;
		setTimeout(() => shaking === field && (shaking = null), 300);
		return true;
	}

	async function join(event: SubmitEvent) {
		event.preventDefault();
		if (needs(['name', 'joinCode'])) return;
		await attempt(async () => {
			const room = await getRoom(code.trim());
			saved.displayName = name.trim();
			await goto(`/room/${room.code}`);
		});
	}

	async function hostRoom(visibility: RoomVisibility) {
		await attempt(async () => {
			let created;
			try {
				created = await createRoom(roomName.trim() || defaultRoomName, visibility, me?.token ?? null, null, roomCode.trim().toUpperCase() || null);
			} catch (e) {
				if (!(e instanceof ApiRequestError && e.status === 409)) throw e;
				codeTaken = e.message;
				return;
			}
			saved.displayName = name.trim();
			saved.setOwnerToken(created.code, created.ownerToken);
			await goto(`/room/${created.code}`);
		});
	}

	/**
	 * Your rooms on a server: the ones your account owns (any device), and the ones made in
	 * this browser (it has their owner tokens). Rooms that are gone are forgotten.
	 */
	async function serverRooms(): Promise<RoomInfo[]> {
		const mine = me ? await listRooms().catch(() => []) : [];
		const here = await Promise.all(
			saved.ownedRooms
				.filter((code) => !mine.some((r) => r.code === code))
				.map((code) =>
					getRoom(code).catch(() => {
						saved.forgetOwnerToken(code);
						return null;
					})
				)
		);
		return [...mine, ...here.filter((r): r is RoomInfo => r !== null)];
	}

	// Your rooms on your other device (docs/features/rooms/room-sync.md): on the phone, the ones on
	// your server; on the server, the ones on your phone. Opening one either opens it where it
	// lives or moves it here, as your account (or the room) says.
	let elsewhere = $state<SyncedRoom[]>([]);
	let openMode = $state<RoomOpenMode>('ask');
	let choosing = $state<SyncedRoom | null>(null);

	async function loadElsewhere() {
		try {
			const answer = await getRoomsElsewhere();
			elsewhere = answer.rooms;
			openMode = answer.openElsewhere;
		} catch {
			// No server linked, or it can't be reached: nothing to show.
		}
	}

	/** Its home checked in recently: probably up. */
	const seenRecently = (room: SyncedRoom) => Date.now() - room.lastSeen < 60_000;

	function openElsewhere(room: SyncedRoom) {
		const mode = room.openElsewhere ?? openMode;
		if (mode === 'move' || !room.home.url) return moveHere(room);
		if (mode === 'move_if_away') return seenRecently(room) ? openThere(room) : moveHere(room);
		choosing = room;
	}

	function openThere(room: SyncedRoom) {
		location.href = `${room.home.url}/room/${room.code}`;
	}

	async function moveHere(room: SyncedRoom) {
		choosing = null;
		await attempt(async () => {
			const code = await moveRoomHere(room.syncId);
			await goto(`/room/${code}`);
		});
	}

	function seen(room: SyncedRoom): string {
		const minutes = Math.round((Date.now() - room.lastSeen) / 60_000);
		if (room.home.kind === 'server' || minutes < 1) return room.playing && room.nowPlaying ? `playing ${room.nowPlaying}` : 'up now';
		return minutes < 60 ? `seen ${minutes} min ago` : `seen ${Math.round(minutes / 60)} h ago`;
	}

	/**
	 * Closing a room from the list, as Settings → Playback says for its kind: at once with Undo
	 * (it's gone from the list and closes for real after a few seconds), or asked first.
	 */
	const CLOSE_UNDO_MS = 6000;
	let closing = $state<{ room: RoomInfo; timer: ReturnType<typeof setTimeout> } | null>(null);
	let askingClose = $state<RoomInfo | null>(null);
	let dontAskClose = $state(false);
	const closeSetting = (room: RoomInfo) => (room.visibility === 'private' ? settings.closeSolo : settings.closeParty);

	function startClose(room: RoomInfo) {
		if (closeSetting(room).value === 'ask') {
			dontAskClose = false;
			askingClose = room;
		} else closeWithUndo(room);
	}

	function closeWithUndo(room: RoomInfo) {
		finishClosing(); // An earlier one closes now.
		closing = { room, timer: setTimeout(finishClosing, CLOSE_UNDO_MS) };
	}

	function finishClosing() {
		const c = closing;
		if (!c) return;
		clearTimeout(c.timer);
		closing = null;
		void close(c.room);
	}

	function undoClose() {
		if (closing) clearTimeout(closing.timer);
		closing = null;
	}

	function confirmClose() {
		const room = askingClose;
		askingClose = null;
		if (!room) return;
		if (dontAskClose) closeSetting(room).set('undo');
		void close(room);
	}

	async function close(room: RoomInfo) {
		await attempt(async () => {
			await closeRoom(room.code);
			saved.forgetOwnerToken(room.code);
			myRooms = onThisPhone ? await listRooms() : await serverRooms();
		});
	}

	async function linkAccounts(url: string | null) {
		await attempt(async () => {
			await linkAuthServer(url);
			host = await getHost();
			me = identity.get(host.authServers);
			editingAuth = false;
		});
	}

	function joinNearby(room: NearbyRoom) {
		saved.displayName = name.trim();
		if (computerRooms) void attempt(() => openComputerRoom(room));
		else location.href = `${room.url}/room/${room.code}`;
	}

	async function attempt(action: () => Promise<void>) {
		busy = true;
		error = null;
		try {
			await action();
		} catch (e) {
			error = e instanceof Error ? e.message : 'Something went wrong';
		} finally {
			busy = false;
		}
	}

	// Room lists: rows on phones; on wide screens a grid of tiles with big covers, like albums in
	// YouTube Music (cover, then the name and a line under it).
	const roomGrid = 'flex flex-col gap-1 lg:grid lg:grid-cols-4 lg:gap-x-5 lg:gap-y-6 xl:grid-cols-5';
	const roomGridTitle = 'px-1 pb-1 text-sm font-medium tracking-wide text-muted uppercase lg:col-span-full lg:pb-0';
	const roomItem = 'flex items-center gap-3 rounded-lg px-3 py-2 text-left hover:bg-surface lg:flex-col lg:items-stretch lg:bg-transparent lg:p-0 lg:ring-0';
	const roomCover = 'h-11 w-11 lg:h-auto lg:w-full lg:aspect-square lg:rounded-md lg:transition-[filter] lg:group-hover:brightness-75 lg:[&_[data-placeholder]_svg]:h-12 lg:[&_[data-placeholder]_svg]:w-12';
	const roomTitleCls = 'block truncate lg:font-medium';
	const roomSubCls = 'block truncate text-xs text-muted lg:mt-0.5 lg:text-sm';
</script>

{#if host && !(host.accountsOnly && !me)}
	<!-- Who you are and Settings, like in a room. -->
	<button class="tap absolute top-3 right-3 z-10 flex rounded-full p-1" aria-label="Account and settings" title="Account and settings" onclick={() => (profileOpen = true)}>
		{#if youtube.account?.photoUrl}
			<img src={youtube.account.photoUrl} alt="" referrerpolicy="no-referrer" class="h-8 w-8 rounded-full" />
		{:else}
			<span class="grid h-8 w-8 place-items-center rounded-full bg-raised"><Icon name="person" size={22} class="text-muted" /></span>
		{/if}
	</button>
{/if}
{#if profileOpen}
	<AvatarMenu {host} onClose={() => (profileOpen = false)} onSettings={(section) => (settingsAt = section ?? null)} />
{/if}
{#if settingsAt !== undefined}
	<SettingsScreen
		bind:this={settingsScreen}
		start={settingsAt}
		onClose={closeSettings}
		onToast={showToast}
	/>
{/if}
{#if shared?.kind === 'song'}
	<SharedSong
		songId={shared.songId}
		room={null}
		onClose={() => (shared = null)}
		onToast={showToast}
		onPickRoom={(song, action) => (shared = { kind: 'pick', song, action })}
		onSave={youtube.account ? (song) => (shared = { kind: 'save', song }) : undefined}
		onShare={(song) => (shared = { kind: 'share', song })}
	/>
{:else if shared?.kind === 'pick'}
	{@const pick = shared}
	<PlayItIn title={PICK_TITLES[pick.action]} rooms={roomChoices} onNew={() => newSoloRoom(pick.song, pick.action)} onClose={() => (shared = null)} />
{:else if shared?.kind === 'share'}
	<SongShareSheet song={shared.song} onClose={() => (shared = null)} onToast={showToast} />
{:else if shared?.kind === 'save'}
	<SaveSheet songs={[shared.song]} title={shared.song.title} onClose={() => (shared = null)} onToast={showToast} />
{/if}
{#if askingClose}
	{@const room = askingClose}
	<div class="fixed inset-0 z-50 flex items-end justify-center bg-black/60 sm:items-center" role="presentation" onclick={() => (askingClose = null)}>
		<!-- Keys: use:modal (Escape, Tab). The click only keeps it from reaching the backdrop. -->
		<!-- svelte-ignore a11y_click_events_have_key_events -->
		<div
			class="sheet flex max-h-screen-90 w-full max-w-sm flex-col gap-4 overflow-y-auto rounded-t-2xl bg-surface p-6 ring-1 ring-line sm:rounded-2xl"
			use:swipeDown={() => (askingClose = null)}
			role="dialog"
			aria-label="Close {room.name}"
			tabindex="-1"
			onclick={(e) => e.stopPropagation()}
			use:modal={() => (askingClose = null)}
		>
			<h2 class="text-lg font-bold">Close '{room.name}'?</h2>
			<p class="text-sm text-muted">
				{room.visibility === 'private' ? 'Its queue is deleted.' : 'Everyone in it is removed and its queue is deleted.'} This can't be undone.
			</p>
			<label class="flex items-center gap-3 text-sm">
				<input type="checkbox" class="h-5 w-5 shrink-0 accent-accent" bind:checked={dontAskClose} />
				<span>Don't ask again: close with Undo instead <span class="text-muted">(Settings → Playback)</span></span>
			</label>
			<div class="flex justify-end gap-2">
				<button class="rounded-full px-4 py-2 text-sm font-medium hover:bg-raised" onclick={() => (askingClose = null)}>Cancel</button>
				<button class="rounded-full bg-accent-strong px-4 py-2 text-sm font-medium" onclick={confirmClose}>Close room</button>
			</div>
		</div>
	</div>
{/if}
{#if closing}
	<div class="fixed inset-x-0 bottom-8 z-[80] mx-auto flex w-fit max-w-[calc(100%-2rem)] items-center gap-3 rounded-lg bg-white px-4 py-2 text-sm text-black shadow-lg" role="status">
		<span class="min-w-0 truncate">Closed '{closing.room.name}'</span>
		<button class="shrink-0 font-bold" onclick={undoClose}>Undo</button>
	</div>
{/if}
{#if toastText}
	<p class="fixed inset-x-0 bottom-8 z-[80] mx-auto w-fit rounded-lg bg-white px-4 py-2 text-sm text-black shadow-lg">{toastText}</p>
{/if}

{#snippet elsewhereList()}
	{#each [...new Set(elsewhere.map((r) => r.home.hostId))] as hostId (hostId)}
		{@const list = elsewhere.filter((r) => r.home.hostId === hostId)}
		<section class={roomGrid}>
			<h2 class={roomGridTitle}>On {list[0].home.kind === 'server' ? 'your server' : list[0].home.hostName}</h2>
			{#each list as room (room.syncId)}
				<button class="group {roomItem} disabled:opacity-40" disabled={busy} onclick={() => openElsewhere(room)}>
					<RoomCovers covers={room.summary?.covers ?? []} party={room.visibility !== 'private'} class={roomCover} />
					<span class="min-w-0 flex-1 lg:mt-2">
						<span class={roomTitleCls}>{roomTitle(room.name, room.summary)}</span>
						<span class={roomSubCls}>{seen(room)}</span>
					</span>
				</button>
			{/each}
		</section>
	{/each}
{/snippet}

{#if choosing}
	{@const room = choosing}
	<!-- Ask: open it where it lives, or move it here. -->
	<div class="fixed inset-0 z-50 flex items-end justify-center bg-black/60 sm:items-center" role="presentation" onclick={() => (choosing = null)}>
		<!-- Keys: use:modal (Escape, Tab). The click only keeps it from reaching the backdrop. -->
		<!-- svelte-ignore a11y_click_events_have_key_events -->
		<div
			class="sheet flex max-h-screen-90 w-full max-w-sm flex-col gap-3 overflow-y-auto rounded-t-2xl bg-surface p-6 ring-1 ring-line sm:rounded-2xl"
			use:swipeDown={() => (choosing = null)}
			role="dialog"
			aria-label="Open {room.name}"
			tabindex="-1"
			onclick={(e) => e.stopPropagation()}
			use:modal={() => (choosing = null)}
		>
			<h2 class="text-lg font-bold">{room.name}</h2>
			<p class="text-sm text-muted">
				This room is on {room.home.kind === 'server' ? 'your server' : room.home.hostName} ({seen(room)}). Open it there, or move it here: it continues here, and
				stops there.
			</p>
			<button class="rounded-full bg-white py-2.5 font-medium text-black" onclick={() => openThere(room)}>
				Open on {room.home.kind === 'server' ? 'your server' : room.home.hostName}
			</button>
			<button class="rounded-full bg-raised py-2.5 font-medium hover:bg-line" onclick={() => moveHere(room)}>Move it here</button>
			{#if room.home.kind === 'phone'}
				<p class="text-xs text-muted">Opening it on your phone only works on the phone's Wi-Fi.</p>
			{/if}
		</div>
	</div>
{/if}

<!-- Your own room code instead of a random one (the host says when it's taken). -->
{#snippet codeInput()}
	<label class="flex flex-col gap-1">
		<input
			class="rounded-lg bg-raised px-4 py-3 font-mono tracking-[0.2em] uppercase outline-none placeholder:font-sans placeholder:tracking-normal placeholder:normal-case {codeOk && !codeTaken
				? 'ring-white/40 focus:ring-2'
				: 'ring-2 ring-accent'} {shaking === 'roomCode' ? 'shake' : ''}"
			bind:this={roomCodeInput}
			bind:value={roomCode}
			maxlength="12"
			placeholder="Code (optional)"
			aria-label="Room code"
			autocapitalize="characters"
			autocomplete="off"
			spellcheck="false"
		/>
		{#if !codeOk}
			<span class="text-xs text-accent">3 to 12 letters and digits</span>
		{:else if codeTaken}
			<span class="text-xs text-accent">{codeTaken}</span>
		{/if}
	</label>
{/snippet}

<!-- Start a room (the design, 2026-12-24): the name and code it gets, Change to pick them, and Solo or Party. -->
{#snippet startRoom(title: string, solo: boolean, soloLine: string, partyLine: string)}
	<section class="flex flex-col gap-3 rounded-xl max-lg:pt-2 lg:bg-surface lg:p-5 lg:ring-1 lg:ring-line">
		<div class="flex items-center gap-2">
			<div class="min-w-0 flex-1">
				<h2 class="text-xl font-bold lg:text-lg">{title}</h2>
				<p class="truncate text-sm text-muted">
					{roomName.trim() || (name.trim() ? defaultRoomName : 'Your room')} · {codeOk && roomCode.trim() ? `code ${roomCode.trim().toUpperCase()}` : 'code picked for you'}
				</p>
			</div>
			<button class="shrink-0 rounded-full px-3 py-1.5 text-sm font-medium ring-1 ring-line hover:bg-raised" aria-expanded={changing} onclick={() => (changing = !changing)}>
				{changing ? 'Done' : 'Change'}
			</button>
		</div>
		{#if changing || !codeOk || codeTaken}
			<input class="rounded-lg bg-raised px-4 py-3 outline-none ring-white/40 focus:ring-2" bind:value={roomName} maxlength="64" placeholder={defaultRoomName} aria-label="Room name" />
			{@render codeInput()}
		{/if}
		{#if solo}
			<div class="grid grid-cols-2 gap-3">
				<button
					class="flex items-center justify-center gap-2 rounded-full bg-raised py-3 font-medium hover:bg-line disabled:opacity-40"
					disabled={busy}
					onclick={() => !needs(['name', 'roomCode']) && hostRoom('public')}
				>
					<Icon name="people" size={20} />Start the party
				</button>
				<button
					class="flex items-center justify-center gap-2 rounded-full bg-raised py-3 font-medium hover:bg-line disabled:opacity-40"
					disabled={busy}
					onclick={() => !needs(['name', 'roomCode']) && hostRoom('private')}
				>
					<Icon name="headphones" size={20} />Start solo
				</button>
			</div>
			<p class="text-xs text-muted">Party: {partyLine}. Solo: {soloLine}.</p>
		{:else}
			<button
				class="flex items-center justify-center gap-2 rounded-full bg-raised py-3 font-medium hover:bg-line disabled:opacity-40"
				disabled={busy}
				onclick={() => !needs(['name', 'roomCode']) && hostRoom('public')}
			>
				<Icon name="people" size={20} />Start the party
			</button>
			<p class="text-xs text-muted">{partyLine}.</p>
		{/if}
	</section>
{/snippet}

{#snippet myRoomList()}
	{@const rooms = myRooms.filter((r) => r.code !== closing?.room.code)}
	{@const hero = wide.current ? null : (rooms[0] ?? null)}
	{@const rest = hero ? rooms.slice(1) : rooms}
	{#if hero}
		<!-- Phones: the room you were in last, big, with one button back into it (the design, 2026-12-24). -->
		{@const line = roomLine(hero.name, hero.summary)}
		{@const title = roomTitle(hero.name, hero.summary)}
		<section class="flex flex-col gap-4 rounded-2xl bg-surface p-4 ring-1 ring-line">
			<div class="flex items-center gap-3">
				<RoomCovers covers={hero.summary?.covers ?? []} party={hero.visibility !== 'private'} class="h-20 w-20 rounded-lg" />
				<div class="min-w-0 flex-1">
					<p class="flex items-center gap-1 text-xs text-muted">
						<Icon name={hero.visibility === 'private' ? 'headphones' : 'people'} size={14} />{hero.visibility === 'private' ? 'Solo' : `Party · code ${hero.code}`}
					</p>
					<p class="truncate text-xl font-bold">{title}</p>
					{#if line}<p class="truncate text-sm text-muted">{line}</p>{/if}
				</div>
				<button class="tap flex shrink-0 self-start rounded-full p-1.5 text-muted hover:bg-line hover:text-white" aria-label="Close {hero.name}" title="Close room" onclick={() => startClose(hero)}>
					<Icon name="close" size={18} />
				</button>
			</div>
			<a href="/room/{hero.code}" class="flex items-center justify-center gap-2 rounded-full bg-white py-3 font-medium text-black">
				<Icon name="play" size={22} /><span class="truncate">Open {title}</span>
			</a>
		</section>
	{/if}
	{#if rest.length > 0}
		<section class={roomGrid}>
			<h2 class={roomGridTitle}>{hero ? 'Your other rooms' : onThisPhone ? 'Your rooms on this phone' : onThisComputer ? 'Your rooms on this computer' : 'Your rooms'}</h2>
			{#each allRooms || wide.current ? rest : rest.slice(0, FIRST_ROOMS) as room (room.code)}
				{@const line = roomLine(room.name, room.summary)}
				<div class="group relative {roomItem} max-lg:!p-0 max-lg:!pr-3">
					<a href="/room/{room.code}" class="flex min-w-0 flex-1 items-center gap-3 max-lg:py-2 max-lg:pl-3 lg:flex-col lg:items-stretch lg:gap-2" title="{room.name} · {room.code}">
						<RoomCovers covers={room.summary?.covers ?? []} party={room.visibility !== 'private'} class={roomCover} />
						<span class="min-w-0 flex-1">
							<span class={roomTitleCls}>{roomTitle(room.name, room.summary)}</span>
							{#if line}<span class={roomSubCls}>{line}</span>{/if}
						</span>
					</a>
					<button
						class="tap ml-1 flex rounded-full p-1.5 text-muted hover:bg-line hover:text-white lg:absolute lg:top-2 lg:right-2 lg:ml-0 lg:bg-black/70 lg:text-white lg:opacity-0 lg:group-focus-within:opacity-100 lg:group-hover:opacity-100 lg:hover:bg-black"
						aria-label="Close {room.name}"
						title="Close room"
						onclick={() => startClose(room)}
					>
						<Icon name="close" size={18} />
					</button>
				</div>
			{/each}
			{#if rest.length > FIRST_ROOMS && !allRooms && !wide.current}
				<button class="hit self-start rounded-full px-3 py-1.5 text-sm font-medium ring-1 ring-line hover:bg-raised" onclick={() => (allRooms = true)}>
					Show all {rest.length}
				</button>
			{/if}
		</section>
	{/if}
{/snippet}

<!-- Not drawn for the moment it takes to know the host: the name would start in the middle and jump up. -->
<main class="mx-auto flex min-h-full max-w-md flex-col gap-6 px-4 pt-4 pb-12 lg:justify-center lg:py-12 lg:max-w-6xl lg:gap-10 lg:px-10 {roomsKnown || slow || error ? '' : 'invisible'}">
	<!-- Phones: a page title next to your avatar, like YouTube Music (the design, 2026-12-24); computers: the logo. -->
	<header class="max-lg:pr-12 lg:text-center">
		<h1 class="text-3xl font-bold lg:text-5xl lg:font-black lg:tracking-tight">
			<span class="lg:hidden">Listen together</span><span class="max-lg:hidden">YT<span class="text-accent">MP</span></span>
		</h1>
		<p class="mt-2 text-muted max-lg:hidden">One queue for everyone.</p>
	</header>

	{#if host?.accountsOnly && !me}
		<!-- An accounts-only server: nothing works without logging in. -->
		<section class="flex flex-col gap-3 rounded-xl bg-surface p-5 text-center ring-1 ring-line">
			<p>This server is for accounts only.</p>
			{#each host.authServers as server (server.issuer)}
				<a href={identity.loginUrl(server)} onclick={(e) => identity.logIn(server, false, e)} class="rounded-full bg-white py-3 font-medium text-black">Log in{host.authServers.length > 1 ? ` on ${server.issuer}` : ''}</a>
			{/each}
		</section>
	{:else}
		<!-- Logged in: who you are is behind the avatar, and Log out in Settings → Account. -->
		{#if !me}
			<label class="flex flex-col gap-2">
				<span class="text-sm text-muted">Your name</span>
				<input
					bind:this={nameInput}
					class="rounded-lg bg-raised px-4 py-3 outline-none focus:ring-2 {missing?.field === 'name' ? 'ring-2 ring-accent' : 'ring-white/40'} {shaking === 'name' ? 'shake' : ''}"
					aria-invalid={missing?.field === 'name'}
					aria-describedby={missing?.field === 'name' ? 'name-missing' : undefined}
					bind:value={name}
					maxlength="32"
					placeholder="What should others see?"
					autocomplete="nickname"
				/>
				{#if missing?.field === 'name'}
					<span id="name-missing" class="text-sm text-accent" role="alert">{missing.text}</span>
				{/if}
			</label>
			{#each host?.authServers ?? [] as server (server.issuer)}
				<a href={identity.loginUrl(server)} onclick={(e) => identity.logIn(server, false, e)} class="-mt-3 text-center text-sm text-muted underline">
					Or log in with your account on {server.issuer}
				</a>
			{/each}
			{#if host?.authServers.length}
				<label class="-mt-3 flex items-center justify-center gap-2 text-sm text-muted">
					<input type="checkbox" class="h-5 w-5 shrink-0 accent-accent" bind:checked={hideFromHistory} />
					Keep me out of others' listening history
				</label>
			{/if}
		{/if}

		<!-- Phones: your rooms first, as coming back to one is what you open this page for most (computers have room to show them under Join and Host). -->
		{#if !wide.current}{@render myRoomList()}{/if}

		{#if !wide.current && !roomsKnown}
			<!-- A moment: your rooms go above what's below, which would jump down when they come in. -->
		{:else if onThisPhone}
			<!-- On the phone itself: host here, see your rooms, find rooms nearby. -->
			{@render startRoom('Start a room on this phone', true, 'just you', 'friends on this Wi-Fi join')}

			<section class="flex flex-col gap-2 rounded-xl bg-surface p-4 ring-1 ring-line">
				{#if host?.authServers.length && !editingAuth}
					<p class="text-sm">
						<span class="text-muted">Accounts:</span>
						{host.authServers[0].issuer}
						<button class="ml-1 text-muted underline" onclick={() => ((authUrl = host?.authServers[0].url ?? ''), (editingAuth = true))}>Change</button>
						·
						<button class="text-muted underline" disabled={busy} onclick={() => linkAccounts(null)}>Guests only</button>
					</p>
				{:else if editingAuth}
					<form
						class="flex gap-2"
						onsubmit={(e) => {
							e.preventDefault();
							linkAccounts(authUrl.trim());
						}}
					>
						<input
							class="min-w-0 flex-1 rounded-lg bg-raised px-3 py-2 outline-none ring-white/40 focus:ring-2"
							bind:value={authUrl}
							placeholder="https://ytmp.example.com"
							autocapitalize="none"
							spellcheck="false"
						/>
						<button class="rounded-full bg-raised px-4 text-sm hover:bg-line disabled:opacity-40" disabled={busy || !authUrl.trim()}>Use</button>
					</form>
					<p class="text-xs text-muted">Friends can then join with their account on that YTMP server.</p>
				{:else}
					<p class="text-sm text-muted">
						Only guests can join rooms on this phone.
						<button class="underline" onclick={() => ((authUrl = nativeBridge?.serverUrl() ?? ''), (editingAuth = true))}>Use accounts from a YTMP server</button>
					</p>
				{/if}
			</section>

			{#if wide.current}{@render myRoomList()}{/if}
			{@render elsewhereList()}
		{:else if onThisComputer}
			<!-- The desktop app offline: this computer's own page, with a solo room of its own. -->
			<section class="flex flex-col gap-3 rounded-xl bg-surface p-5 ring-1 ring-line">
				<h2 class="text-lg font-bold">Offline on this computer</h2>
				<p class="text-sm text-muted">
					Your server can't be reached. The songs saved on this computer still play here: the song cache (Local → Cached on this computer) and your music
					folders. Search and new songs need the internet.
				</p>
				<button class="rounded-full bg-white px-4 py-3 font-medium text-black disabled:opacity-40" disabled={busy} onclick={playOffline}>
					{myRooms.length ? 'Back to your room' : 'Play'}
				</button>
				<button class="text-sm text-muted underline disabled:opacity-40" disabled={tryingServer} onclick={tryServer}>
					{tryingServer ? 'Trying your server…' : 'Try your server again'}
				</button>
			</section>
			{#if wide.current}{@render myRoomList()}{/if}
		{:else if host}
			<div class="flex flex-col gap-6 {host.canCreateRooms ? 'lg:grid lg:grid-cols-2' : ''}">
				{#if host.canCreateRooms}
					{@render startRoom('Start a room', host.supportsPrivateRooms, me ? 'just you, on all your devices' : `just you, in this ${window.YtmpDesktop ? 'app' : 'browser'}`, 'friends join with the code')}
				{/if}
				<!-- Join with a code: one field with its button (the design, 2026-12-24). -->
				<form class="flex flex-col gap-1 lg:order-first lg:justify-center" onsubmit={join}>
					<div class="flex items-center gap-2 rounded-2xl bg-surface py-2 pr-2 pl-4 ring-1 focus-within:ring-white/40 {missing?.field === 'joinCode' ? 'ring-accent' : 'ring-line'} {shaking === 'joinCode' ? 'shake' : ''}">
						<label class="min-w-0 flex-1">
							<span class="block text-xs text-muted">The code is on the host's phone or TV</span>
							<input
								bind:this={joinCodeInput}
								class="w-full bg-transparent py-0.5 font-mono text-lg tracking-widest uppercase outline-none placeholder:font-sans placeholder:tracking-normal placeholder:normal-case"
								aria-label="Room code to join"
								aria-invalid={missing?.field === 'joinCode'}
								bind:value={code}
								maxlength="12"
								placeholder="Type the room code"
								autocapitalize="characters"
								autocomplete="off"
								spellcheck="false"
							/>
						</label>
						<button class="grid h-11 w-11 shrink-0 place-items-center rounded-full {code.trim() ? 'bg-white text-black' : 'bg-raised'} disabled:opacity-40" aria-label="Join" disabled={busy}>
							<Icon name="chevron" size={24} />
						</button>
					</div>
					{#if missing?.field === 'joinCode'}
						<span class="px-4 text-sm text-accent" role="alert">{missing.text}</span>
					{/if}
				</form>
			</div>

			{#if wide.current}{@render myRoomList()}{/if}
			{@render elsewhereList()}
		{/if}

		{#if nativeBridge || (computerRooms && host?.kind === 'server')}
			<section class="flex flex-col gap-1">
				<h2 class="px-1 pb-1 text-sm font-medium tracking-wide text-muted uppercase">Nearby rooms</h2>
				{#each nearby as room (room.url + room.code)}
					<button
						class="flex items-center gap-3 rounded-lg bg-surface px-3 py-3 text-left ring-1 ring-line disabled:opacity-40"
						onclick={() => !needs(['name']) && joinNearby(room)}
					>
						<Icon name="people" size={20} class="text-muted" />
						<span class="min-w-0 flex-1 truncate">{room.name}</span>
						<span class="font-mono text-sm text-muted">{room.code}</span>
					</button>
				{:else}
					<p class="px-1 text-sm text-muted">No rooms found on this {nativeBridge ? 'Wi-Fi' : 'network'}.</p>
				{/each}
			</section>
		{/if}
		{#if !nativeBridge && host && host.kind === 'phone' && desktopApp()?.openHome}
			<p class="text-center text-sm text-muted">
				On {location.host} ·
				<button class="underline" onclick={() => desktopApp()?.openHome?.()}>Back to your server</button>
			</p>
		{/if}

		{#if nativeBridge}
			<p class="text-center text-sm text-muted">
				{#if onThisPhone}
					<button class="underline" onclick={() => nativeBridge?.openServer()}>Join a room on a server</button>
					·
					<button class="underline" onclick={() => nativeBridge?.changeServer()}>Change server</button>
				{:else}
					On {location.host} ·
					<button class="underline" onclick={() => nativeBridge?.openHome()}>Back to this phone</button>
				{/if}
			</p>
		{/if}

		{#if host?.kind === 'server'}
			<a href="/account" class="hit self-center text-center text-sm text-muted underline">{me ? 'Your account' : 'Accounts on this server'}</a>
		{/if}

		{#if error}
			<p class="text-center text-accent">{error}</p>
		{/if}
	{/if}
</main>
