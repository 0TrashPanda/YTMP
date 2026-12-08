/**
 * A checkbox that switches something that may take a while or not happen (a speaker, a TV):
 * it stays ticked as clicked while [change] runs, then shows what is true ([now]).
 *
 * Needed because Svelte only writes `checked={x}` when x changes: when the switch fails, x
 * stays what it was, so the box kept showing the click (a speaker ticked that doesn't play).
 */
export async function settle(input: { checked: boolean }, change: unknown, now: () => boolean): Promise<void> {
	try {
		await change;
	} catch {
		// What went wrong was shown where it happened; the box still has to show the truth.
	} finally {
		input.checked = now();
	}
}
