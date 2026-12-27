import { vendSlice } from './vending.js';
export async function useSdgSlice(options = {}, fn) {
    const slice = await vendSlice(options);
    if (fn) {
        try {
            return await fn(slice);
        }
        finally {
            await slice.release?.();
        }
    }
    return {
        ...slice,
        async [Symbol.asyncDispose]() {
            await slice.release?.();
        },
    };
}
/**
 * Builds a Playwright `test.extend(...)` fixture definition supplying `sdgSlice` with
 * automatic lease release on test teardown.
 */
export function createPlaywrightSdgFixture(defaults = {}) {
    return {
        sdgOptions: defaults,
        sdgSlice: async (deps, use, testInfo) => {
            const baseOpts = deps.sdgOptions ?? defaults;
            let annotationOverrides = {};
            const sdgAnn = testInfo?.annotations?.find((a) => a.type === 'sdg' && a.description);
            if (sdgAnn?.description) {
                try {
                    annotationOverrides = JSON.parse(sdgAnn.description);
                }
                catch {
                    // Ignore non-JSON sdg annotation descriptions
                }
            }
            const merged = { ...baseOpts, ...annotationOverrides };
            const slice = await vendSlice(merged);
            try {
                await use(slice);
            }
            finally {
                await slice.release?.();
            }
        },
    };
}
