import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { NearbyState } from './native';
import type { Command } from './protocol.gen';
import { SpeakerMediaSession } from './speakerMediaSession';

// The desktop app's media controls while the room plays on speakers near this computer: the
// app's own Media Session (media.rs) shows the room's song, its buttons are room commands.
class FakeMetadata {
	constructor(readonly init: { title: string; artist: string; album: string }) {}
}

let session: {
	metadata: FakeMetadata | null;
	playbackState: string;
	handlers: Map<string, (details: { seekTime?: number }) => void>;
	position: { duration: number; position: number } | null | undefined;
	setActionHandler(action: string, handler: ((details: { seekTime?: number }) => void) | null): void;
	setPositionState(state?: { duration: number; position: number }): void;
};

beforeEach(() => {
	session = {
		metadata: null,
		playbackState: 'none',
		handlers: new Map(),
		position: undefined,
		setActionHandler(action, handler) {
			if (handler) this.handlers.set(action, handler);
			else this.handlers.delete(action);
		},
		setPositionState(state) {
			this.position = state ?? null;
		}
	};
	vi.stubGlobal('MediaMetadata', FakeMetadata);
	vi.stubGlobal('navigator', { mediaSession: session });
});

afterEach(() => vi.unstubAllGlobals());

function fakeRoom() {
	const sent: { command: Command; ask: boolean }[] = [];
	const room = {
		roomCode: 'ABCD',
		state: {
			nowPlaying: { item: { itemId: 'i1', song: { title: 'Song', artists: [{ name: 'Artist' }], album: { name: 'Album' }, thumbnails: [], durationMs: 200_000 } } },
			playback: { playing: true, starting: false, loading: false, positionMs: 10_000, hostTimeMs: 1_000, speed: 1 }
		},
		hostNow: () => 3_000,
		interruptsOthers: () => true,
		run: (command: Command, ask = true) => {
			sent.push({ command, ask });
			return Promise.resolve(null);
		},
		next: (ask = true) => {
			sent.push({ command: { kind: 'Skip', play: false } as Command, ask });
			return Promise.resolve(null);
		}
	};
	return { room, sent };
}

const playingOn = (roomCode: string): NearbyState => ({ devices: [], shown: [], playing: { roomCode, speakers: [{ id: 's1', name: 'Kitchen', volume: 0.5 }] } });
const nothingPlaying: NearbyState = { devices: [], shown: [], playing: null };

describe('the media session for speakers near this computer', () => {
	it('shows the room’s song while it plays on them and not here', () => {
		const { room } = fakeRoom();
		const media = new SpeakerMediaSession(room as never, () => false, () => false);
		media.speakers(playingOn('ABCD'));
		expect(session.metadata?.init).toMatchObject({ title: 'Song', artist: 'Artist', album: 'Album' });
		expect(session.playbackState).toBe('playing');
		expect(session.position).toEqual({ duration: 200, position: 12, playbackRate: 1 });
		expect([...session.handlers.keys()].sort()).toEqual(['nexttrack', 'pause', 'play', 'previoustrack', 'seekto']);
	});

	it('shows nothing for another room’s speakers, and clears when they stop', () => {
		const { room } = fakeRoom();
		const media = new SpeakerMediaSession(room as never, () => false, () => false);
		media.speakers(playingOn('OTHER'));
		expect(session.metadata).toBeNull();
		expect(session.handlers.size).toBe(0);
		media.speakers(playingOn('ABCD'));
		media.speakers(nothingPlaying);
		expect(session.metadata).toBeNull();
		expect(session.playbackState).toBe('none');
		expect(session.handlers.size).toBe(0);
	});

	it('keeps the last answer when the host couldn’t be asked', () => {
		const { room } = fakeRoom();
		const media = new SpeakerMediaSession(room as never, () => false, () => false);
		media.speakers(playingOn('ABCD'));
		media.speakers(null);
		expect(session.metadata?.init.title).toBe('Song');
	});

	it('leaves the media session to the page’s own player while it plays here', () => {
		const { room } = fakeRoom();
		let here = false;
		const media = new SpeakerMediaSession(room as never, () => here, () => false);
		media.speakers(playingOn('ABCD'));
		here = true;
		// The player sets its own song and handlers; this one mustn't clear them.
		session.metadata = new FakeMetadata({ title: 'Player’s', artist: '', album: '' });
		media.update();
		media.stop();
		expect(session.metadata?.init.title).toBe('Player’s');
		// Listening here stops (the player cleared the session): the speakers' song again.
		here = false;
		session.metadata = null;
		session.handlers.clear();
		media.update();
		expect((session.metadata as FakeMetadata | null)?.init.title).toBe('Song');
		expect(session.handlers.has('play')).toBe(true);
	});

	it('sends room commands for the buttons', () => {
		const { room, sent } = fakeRoom();
		const media = new SpeakerMediaSession(room as never, () => false, () => false);
		media.speakers(playingOn('ABCD'));
		session.handlers.get('play')!({});
		session.handlers.get('nexttrack')!({});
		session.handlers.get('previoustrack')!({});
		session.handlers.get('seekto')!({ seekTime: 42.5 });
		expect(sent).toEqual([
			{ command: { kind: 'Play' }, ask: false },
			{ command: { kind: 'Skip', play: false }, ask: false },
			{ command: { kind: 'Previous' }, ask: false },
			{ command: { kind: 'Seek', positionMs: 42_500 }, ask: false }
		]);
	});

	it('pauses in the background only when that stops nobody else, and asks on screen', () => {
		const { room, sent } = fakeRoom();
		let onScreen = false;
		const media = new SpeakerMediaSession(room as never, () => false, () => onScreen);
		media.speakers(playingOn('ABCD'));
		session.handlers.get('pause')!({});
		expect(sent).toEqual([]);
		room.interruptsOthers = () => false;
		session.handlers.get('pause')!({});
		expect(sent).toEqual([{ command: { kind: 'Pause' }, ask: false }]);
		onScreen = true;
		room.interruptsOthers = () => true;
		session.handlers.get('pause')!({});
		expect(sent[1]).toEqual({ command: { kind: 'Pause' }, ask: true });
	});

	it('clears what it showed when the room page closes', () => {
		const { room } = fakeRoom();
		const media = new SpeakerMediaSession(room as never, () => false, () => false);
		media.speakers(playingOn('ABCD'));
		media.stop();
		expect(session.metadata).toBeNull();
		expect(session.handlers.size).toBe(0);
	});
});
