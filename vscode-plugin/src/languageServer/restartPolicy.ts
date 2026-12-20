/** This many unexpected server closes within [CLOSE_WINDOW_MS] stop the automatic restarts. */
export const MAX_CLOSES = 3;

/** Three minutes. */
export const CLOSE_WINDOW_MS = 3 * 60 * 1000;

/**
 * Records a close at [now] (milliseconds) after the closes in [history]. `restart` is false when this is the
 * [MAX_CLOSES]th close within the window. The returned history holds only the closes still inside the window;
 * [history] itself is not changed.
 */
export function recordClose(history: readonly number[], now: number): { restart: boolean; history: number[] } {
    const recent = [...history.filter((at) => now - at < CLOSE_WINDOW_MS), now];
    return { restart: recent.length < MAX_CLOSES, history: recent };
}
