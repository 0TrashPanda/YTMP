import { describe, expect, it } from 'vitest';
import { decide, GONE_MS, type Situation } from './carryOn.svelte';

const alone: Situation = { goneMs: GONE_MS + 1000, onlyMe: true, playingHere: true, playing: true, songEnded: true };

describe('carrying on offline', () => {
	it('does nothing for a short drop, even at the end of a song', () => {
		expect(decide({ ...alone, goneMs: 2000 })).toBe('wait');
		expect(decide({ ...alone, goneMs: GONE_MS - 1 })).toBe('wait');
	});

	it('moves at the end of the song, not before', () => {
		expect(decide({ ...alone, songEnded: false })).toBe('wait');
		expect(decide(alone)).toBe('move');
	});

	it('only asks when others or speakers play the room, it plays elsewhere, or it is paused', () => {
		expect(decide({ ...alone, onlyMe: false })).toBe('offer');
		expect(decide({ ...alone, playingHere: false })).toBe('offer');
		expect(decide({ ...alone, playing: false })).toBe('offer');
	});
});
