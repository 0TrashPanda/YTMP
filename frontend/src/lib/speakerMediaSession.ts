// The desktop app's media controls (Windows' media overlay, MPRIS on Linux) while the room
// plays on speakers this computer's host drives (computerSpeakers.ts) and not in the page: the
// room's song, and buttons that are room commands, like the phone app's speaker session
// (android/.../PlaybackService.kt, `showSpeakers`). In the desktop app `navigator.mediaSession`
// is the app's own (desktop/src-tauri/src/media.rs), which shows what it's told without any
// audio playing. While the page's own player plays, it has the media session (player.svelte.ts,
// `setMediaKeys`) and this one stays out of its way.
import { artistNames, artUrl } from './format';
import type { NearbyState } from './native';
import type { RoomConnection } from './room.svelte';
import { positionNow } from './sync';

type Room = Pick<RoomConnection, 'roomCode' | 'state' | 'run' | 'next' | 'hostNow' | 'interruptsOthers'>;

const ACTIONS: MediaSessionAction[] = ['play', 'pause', 'nexttrack', 'previoustrack', 'seekto'];

export class SpeakerMediaSession {
	private onSpeakers = false;
	/** This one has the media session (its handlers and song). */
	private shown = false;
	private shownItem: string | null = null;
	private shownPosition = '';

	/** [playsHere]: the page's own player is on (then it has the media session). */
	constructor(
		private readonly room: Room,
		private readonly playsHere: () => boolean,
		private readonly onScreen = () => document.visibilityState === 'visible'
	) {}

	/** What this computer's host plays now (null: it couldn't be asked; the last answer stays). */
	speakers(near: NearbyState | null): void {
		if (near) this.onSpeakers = near.playing?.roomCode === this.room.roomCode && near.playing.speakers.length > 0;
		this.update();
	}

	/** Brings the media session in line with the room; call on every change. */
	update(): void {
		const session = mediaSession();
		if (!session) return;
		if (this.playsHere()) {
			// The player took it over (and clears it when it stops): leave it alone.
			this.forget();
			return;
		}
		const state = this.room.state;
		const now = state?.nowPlaying;
		if (!state || !now || !this.onSpeakers) {
			if (this.shown) this.clear(session);
			return;
		}
		if (!this.shown) {
			for (const action of ACTIONS) setHandler(session, action, this.handler(action));
			this.shown = true;
		}
		const song = now.item.song;
		if (this.shownItem !== now.item.itemId) {
			const art = artUrl(song, 544);
			session.metadata = new MediaMetadata({
				title: song.title,
				artist: artistNames(song),
				album: song.album?.name ?? '',
				artwork: art ? [{ src: art, sizes: '544x544' }] : []
			});
			this.shownItem = now.item.itemId;
		}
		const playback = state.playback;
		session.playbackState = playback.playing || playback.starting ? 'playing' : 'paused';
		// Only when the room's position changes, not on every call (it moves by itself while playing).
		const position = `${now.item.itemId} ${playback.playing} ${playback.positionMs} ${playback.hostTimeMs} ${playback.speed ?? 1}`;
		if (position !== this.shownPosition && session.setPositionState) {
			this.shownPosition = position;
			const duration = song.durationMs / 1000;
			try {
				if (duration > 0) {
					const at = Math.min(duration, positionNow(playback, this.room.hostNow()) / 1000);
					session.setPositionState({ duration, position: at, playbackRate: playback.playing ? (playback.speed ?? 1) : 1 });
				} else session.setPositionState();
			} catch {
				// A length the browser won't take.
			}
		}
	}

	/** The room page closes. */
	stop(): void {
		const session = mediaSession();
		if (session && this.shown && !this.playsHere()) this.clear(session);
		this.forget();
	}

	private handler(action: MediaSessionAction): MediaSessionActionHandler {
		const room = this.room;
		switch (action) {
			case 'play':
				return () => void room.run({ kind: 'Play' }, false);
			case 'pause':
				// A pause stops the music for whoever is near the speakers: on screen asked first
				// like YTMP's own button; in the background, with no one to ask, not then.
				return () => {
					const pause = { kind: 'Pause' } as const;
					if (this.onScreen()) void room.run(pause, true);
					else if (!room.interruptsOthers(pause)) void room.run(pause, false);
				};
			case 'nexttrack':
				return () => void room.next(this.onScreen());
			case 'previoustrack':
				return () => void room.run({ kind: 'Previous' }, this.onScreen());
			default:
				return (details) => {
					if (details.seekTime != null) void room.run({ kind: 'Seek', positionMs: Math.round(details.seekTime * 1000) }, this.onScreen());
				};
		}
	}

	private clear(session: MediaSession): void {
		for (const action of ACTIONS) setHandler(session, action, null);
		session.metadata = null;
		session.playbackState = 'none';
		try {
			session.setPositionState?.();
		} catch {
			// Nothing to clear.
		}
		this.forget();
	}

	private forget(): void {
		this.shown = false;
		this.shownItem = null;
		this.shownPosition = '';
	}
}

const mediaSession = (): MediaSession | undefined => (typeof navigator !== 'undefined' ? navigator.mediaSession : undefined);

function setHandler(session: MediaSession, action: MediaSessionAction, handler: MediaSessionActionHandler | null): void {
	try {
		session.setActionHandler(action, handler);
	} catch {
		// Not every browser supports every action.
	}
}
