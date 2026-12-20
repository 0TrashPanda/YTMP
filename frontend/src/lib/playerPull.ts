// Phones: the mini player swiped up. The full player opens at once and follows the finger up
// from where the bar is, like YouTube Music; let go high enough (or flicked) it settles open,
// otherwise it slides back down. The bar sees the finger (a touch stays with the element it
// started on), the player moves: this is how one tells the other.

export const playerPull = {
	/** Where the player's top starts while it is being pulled open (null: not pulled open). */
	from: null as number | null,
	/** Where the finger has it now (for the player's first frame). */
	y: 0,
	/** Set by the open player: move its top to y px from the top of the screen. */
	move: null as ((y: number) => void) | null,
	/** Set by the open player: the finger let go; stay open or slide back down. */
	end: null as ((open: boolean) => void) | null
};

/** Let go: open when pulled up a quarter of the way, or flicked up. */
export function pullOpens(y: number, from: number, velocity: number): boolean {
	return y < from * 0.75 || velocity < -0.5;
}
