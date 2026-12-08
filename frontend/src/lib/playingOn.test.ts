import { describe, expect, it } from 'vitest';
import { playingOnText, speakersPlaying } from './playingOn';
import type { Participant, RoomState } from './protocol.gen';

const person = (speakers: string[]) => ({ speakers, screen: false, online: true, listening: false }) as unknown as Participant;
const state = (outputs: { name: string; active: boolean }[], participants: Participant[] = []) => ({ outputs, participants }) as unknown as RoomState;

describe('speakersPlaying', () => {
	it("counts the room's speakers that are on", () => {
		expect(speakersPlaying(state([{ name: 'Kitchen', active: true }, { name: 'Bedroom', active: false }]))).toEqual(['Kitchen']);
	});

	it('counts the speakers a phone or computer plays the room on (Near this phone / computer)', () => {
		// The desktop app playing on a Sonos near it: the icon stayed unlit, the full player said "Not playing here".
		expect(speakersPlaying(state([{ name: 'Kitchen', active: false }], [person(['Badkamer'])]))).toEqual(['Badkamer']);
		expect(speakersPlaying(state([{ name: 'Kitchen', active: true }], [person(['Badkamer', 'Kitchen'])]))).toEqual(['Kitchen', 'Badkamer']);
	});

	it('counts TVs showing the party screen, which play the music too', () => {
		const tv = (name: string, listening: boolean) => ({ name, screen: true, online: true, listening, speakers: [] }) as unknown as Participant;
		const s = { outputs: [{ name: 'Living room TV', active: true }], participants: [tv('Woonkamer TV', true), tv('Living room TV', true), tv('Hallway', false)] } as unknown as RoomState;
		// A TV near this computer showing it: the icon stayed unlit. A screen that only shows (linked by code) doesn't play.
		expect(speakersPlaying(s)).toEqual(['Living room TV', 'Woonkamer TV']);
	});

	it('is empty without a room', () => {
		expect(speakersPlaying(null)).toEqual([]);
	});
});

describe('playingOnText', () => {
	it('names where it plays', () => {
		expect(playingOnText([], false)).toBeNull();
		expect(playingOnText(['Kitchen'], true)).toBe('this device and Kitchen');
		expect(playingOnText(['Kitchen', 'Badkamer'], false)).toBe('Kitchen and Badkamer');
		expect(playingOnText(['Kitchen', 'Badkamer'], true)).toBe('this device and 2 more');
	});
});

