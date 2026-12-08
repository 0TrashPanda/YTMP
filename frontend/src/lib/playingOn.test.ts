import { describe, expect, it } from 'vitest';
import { playingOnText, speakersPlaying } from './playingOn';
import { settle } from './settle';
import type { Participant, RoomState } from './protocol.gen';

const state = (outputs: { name: string; active: boolean }[]) => ({ outputs }) as unknown as RoomState;
const me = (speakers: string[]) => ({ speakers }) as unknown as Participant;

describe('speakersPlaying', () => {
	it("counts the room's speakers that are on", () => {
		expect(speakersPlaying(state([{ name: 'Kitchen', active: true }, { name: 'Bedroom', active: false }]), me([]))).toEqual(['Kitchen']);
	});

	it('counts the speakers this computer or phone plays the room on itself', () => {
		// The desktop app playing on a Sonos near it: the icon stayed unlit, the full player said "Not playing here".
		expect(speakersPlaying(state([{ name: 'Kitchen', active: false }]), me(['Badkamer']))).toEqual(['Badkamer']);
		expect(speakersPlaying(state([{ name: 'Kitchen', active: true }]), me(['Badkamer', 'Kitchen']))).toEqual(['Kitchen', 'Badkamer']);
	});

	it('counts TVs showing the party screen, which play the music too', () => {
		const tv = (name: string, listening: boolean) => ({ name, screen: true, online: true, listening }) as unknown as Participant;
		const s = { outputs: [{ name: 'Living room TV', active: true }], participants: [tv('Woonkamer TV', true), tv('Living room TV', true), tv('Hallway', false)] } as unknown as RoomState;
		// A TV near this computer showing it: the icon stayed unlit. A screen that only shows (linked by code) doesn't play.
		expect(speakersPlaying(s, me([]))).toEqual(['Living room TV', 'Woonkamer TV']);
	});

	it('is empty without a room', () => {
		expect(speakersPlaying(null, null)).toEqual([]);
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

describe('settle', () => {
	it('shows what is true when the switch failed', async () => {
		const box = { checked: true };
		await settle(box, Promise.reject(new Error("didn't answer")), () => false);
		expect(box.checked).toBe(false);
	});

	it('shows what is true when the switch did nothing', async () => {
		const box = { checked: true };
		await settle(box, Promise.resolve(null), () => false);
		expect(box.checked).toBe(false);
	});

	it('stays as clicked while the switch runs, and when it worked', async () => {
		const box = { checked: true };
		let on = false;
		let done!: () => void;
		const settled = settle(box, new Promise<void>((r) => (done = r)), () => on);
		expect(box.checked).toBe(true);
		on = true;
		done();
		await settled;
		expect(box.checked).toBe(true);
	});
});
