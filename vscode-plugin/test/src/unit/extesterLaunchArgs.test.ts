import { expect } from 'chai';
import { stripLaunchArgs } from '../extesterLaunchArgs';

describe('ExTester launch argument filter', () => {
    it('drops --disable-telemetry so the extension sees VS Code telemetry as enabled', () => {
        expect(stripLaunchArgs(['--no-sandbox', '--disable-telemetry', '--disable-updates']))
            .to.deep.equal(['--no-sandbox', '--disable-updates']);
    });

    it('flattens array arguments the way selenium Options.addArguments accepts them', () => {
        expect(stripLaunchArgs([['--disable-telemetry', '--skip-welcome'], '--skip-release-notes']))
            .to.deep.equal(['--skip-welcome', '--skip-release-notes']);
    });

    it('keeps flags that only share a prefix', () => {
        expect(stripLaunchArgs(['--disable-telemetry-foo'])).to.deep.equal(['--disable-telemetry-foo']);
    });
});
