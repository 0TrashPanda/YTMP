// Where the song playing sits in Up next (Settings → Player): at the top, in the middle or at
// the bottom of the list, moved by a number of songs.

/** Which part of the list the song playing sits at. */
export type UpNextAlign = 'top' | 'middle' | 'bottom';

/** Top and bottom: the songs that may show between it and that edge. */
export const EDGE_OFFSETS = [0, 1, 2, 3, 4, 5];
/** The middle: how many songs higher (below 0) or lower it sits. */
export const MIDDLE_OFFSETS = [-3, -2, -1, 0, 1, 2, 3];

/**
 * How far below the top of a list [height] high the song playing starts, with rows of [row].
 * In a low list (a phone on its side) an offset from an edge goes no further than the middle,
 * and the song always stays in view.
 */
export function placeInList(height: number, row: number, align: UpNextAlign, edge: number, middle: number): number {
	const room = Math.max(0, height - row);
	if (align === 'middle') return Math.min(room, Math.max(0, room / 2 + middle * row));
	const away = Math.min(edge * row, room / 2);
	return align === 'top' ? away : room - away;
}
