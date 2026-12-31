import { expect, it } from 'vitest';
import { placeInList } from './queuePlace';

it('puts the song playing at the top, in the middle or at the bottom', () => {
	expect(placeInList(664, 64, 'top', 0, 0)).toBe(0);
	expect(placeInList(664, 64, 'middle', 0, 0)).toBe(300);
	expect(placeInList(664, 64, 'bottom', 0, 0)).toBe(600);
});

it('moves it by a number of songs: away from the edge, or up and down from the middle', () => {
	expect(placeInList(664, 64, 'top', 3, 0)).toBe(192);
	expect(placeInList(664, 64, 'bottom', 3, 0)).toBe(408);
	expect(placeInList(664, 64, 'middle', 3, -2)).toBe(172);
	expect(placeInList(664, 64, 'middle', 3, 2)).toBe(428);
});

it('keeps it in view in a low list', () => {
	expect(placeInList(264, 64, 'top', 5, 0)).toBe(100);
	expect(placeInList(264, 64, 'bottom', 5, 0)).toBe(100);
	expect(placeInList(264, 64, 'middle', 0, 3)).toBe(200);
	expect(placeInList(264, 64, 'middle', 0, -3)).toBe(0);
	expect(placeInList(0, 64, 'bottom', 1, 0)).toBe(0);
});
