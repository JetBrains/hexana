import { expect } from 'chai';
import { macOsLldbToolCandidates, resolveMacOsLldbTool } from '../../../src/macOsLldbPaths';

describe('macOS LLDB tool resolution', () => {
    for (const tool of ['lldb', 'lldb-dap'] as const) {
        describe(tool, () => {
            const resolve = (installed: string[]) => resolveMacOsLldbTool(tool, p => installed.includes(p));

            it('prefers the standalone Homebrew lldb formula on Apple Silicon', () => {
                expect(resolve([
                    `/opt/homebrew/opt/lldb/bin/${tool}`,
                    `/opt/homebrew/opt/llvm/bin/${tool}`,
                    `/usr/bin/${tool}`,
                ])).to.equal(`/opt/homebrew/opt/lldb/bin/${tool}`);
            });

            it('prefers the standalone Homebrew lldb formula on Intel', () => {
                expect(resolve([
                    `/usr/local/opt/lldb/bin/${tool}`,
                    `/usr/local/opt/llvm/bin/${tool}`,
                    `/usr/bin/${tool}`,
                ])).to.equal(`/usr/local/opt/lldb/bin/${tool}`);
            });

            it('finds the standalone formula when the llvm formula no longer bundles LLDB', () => {
                expect(resolve([`/opt/homebrew/opt/lldb/bin/${tool}`])).to.equal(`/opt/homebrew/opt/lldb/bin/${tool}`);
            });

            it('keeps supporting the pre-split Homebrew llvm layout', () => {
                for (const prefix of ['/opt/homebrew', '/usr/local']) {
                    const legacy = `${prefix}/opt/llvm/bin/${tool}`;
                    expect(resolve([legacy, `/usr/bin/${tool}`])).to.equal(legacy);
                }
            });

            it('uses Apple /usr/bin as the last known location', () => {
                expect(resolve([`/usr/bin/${tool}`])).to.equal(`/usr/bin/${tool}`);
                expect(macOsLldbToolCandidates(tool).at(-1)).to.equal(`/usr/bin/${tool}`);
            });

            it('returns null when no known location exists', () => {
                expect(resolve([])).to.equal(null);
            });
        });
    }
});
