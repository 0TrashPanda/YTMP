import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { createPlayer } from './player.svelte';
import type { RoomConnection } from './room.svelte';

// The system's media controls (Windows' media overlay, MPRIS on Linux, phones' lock screens)
// show what the page's Media Session says.
class FakeAudio {
	paused = true;
	volume = 1;
	preload = '';
	addEventListener() {}
	removeAttribute() {}
	load() {}
	pause() {}
	play() {
		return Promise.resolve();
	}
}

class FakeMetadata {
	constructor(readonly init: { title: string; artist: string }) {}
}

const session = {
	metadata: null as FakeMetadata | null,
	playbackState: 'none',
	setActionHandler: vi.fn()
};

beforeEach(() => {
	vi.stubGlobal('Audio', FakeAudio);
	vi.stubGlobal('MediaMetadata', FakeMetadata);
	vi.stubGlobal('navigator', { mediaSession: session });
	session.metadata = null;
	session.playbackState = 'none';
});

afterEach(() => vi.unstubAllGlobals());

describe("the player's media session", () => {
	it('shows the song again when listening here again on the same song', () => {
		const room = {
			state: { nowPlaying: { item: { song: { title: 'Song', artists: [{ name: 'Artist' }], thumbnails: [] } } } }
		} as unknown as RoomConnection;
		const player = createPlayer(room, { loose: true }) as unknown as { setMediaKeys(on: boolean): void };
		player.setMediaKeys(false);
		expect(session.metadata).toBeNull();
		player.setMediaKeys(true);
		expect(session.metadata?.init.title).toBe('Song');
	});
});
