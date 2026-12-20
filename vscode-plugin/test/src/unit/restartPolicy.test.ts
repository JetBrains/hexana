import {expect} from 'chai';
import {restartPolicy} from './languageServerKit';

const SECOND = 1000;

/** Replays closes at [times] (ms) and returns each decision. */
function replay(times: number[]): boolean[] {
    const {recordClose} = restartPolicy();
    let history: number[] = [];
    return times.map((now) => {
        const decision = recordClose(history, now);
        history = decision.history;
        return decision.restart;
    });
}

describe('restart policy (crash counting)', function () {
    it('allows three closes in the window and stops the restarts on the third', function () {
        const {MAX_CLOSES, CLOSE_WINDOW_MS} = restartPolicy();

        expect(MAX_CLOSES).to.equal(3);
        expect(CLOSE_WINDOW_MS).to.equal(3 * 60 * SECOND);
    });

    it('restarts after the first and second close within three minutes, not after the third', function () {
        expect(replay([0, 60 * SECOND, 120 * SECOND])).to.deep.equal([true, true, false]);
    });

    it('restarts after a single close and after two', function () {
        expect(replay([5 * SECOND])).to.deep.equal([true]);
        expect(replay([5 * SECOND, 7 * SECOND])).to.deep.equal([true, true]);
    });

    it('slides: closes that left the window no longer count', function () {
        // 0, 100 s, 200 s: at 200 s the window holds only 100 s and 200 s.
        expect(replay([0, 100 * SECOND, 200 * SECOND])).to.deep.equal([true, true, true]);
        // 100 s, 200 s and 250 s are all inside the three minutes before 250 s.
        expect(replay([0, 100 * SECOND, 200 * SECOND, 250 * SECOND])).to.deep.equal([true, true, true, false]);
    });

    it('does not count a lone old crash against a later pair', function () {
        const ten = 10 * 60 * SECOND;
        expect(replay([0, ten, ten + SECOND])).to.deep.equal([true, true, true]);
    });

    it('keeps only the closes inside the window in the history it returns', function () {
        const {recordClose} = restartPolicy();

        const first = recordClose([], 0);
        const second = recordClose(first.history, 100 * SECOND);
        const third = recordClose(second.history, 400 * SECOND);

        expect(third.history).to.deep.equal([400 * SECOND]);
        expect(third.restart).to.equal(true);
    });

    it('does not change the history it is given', function () {
        const {recordClose} = restartPolicy();
        const history = [0, 10 * SECOND];

        recordClose(history, 20 * SECOND);

        expect(history).to.deep.equal([0, 10 * SECOND]);
    });
});
