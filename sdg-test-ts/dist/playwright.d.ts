import type { SdgSliceData, SdgSliceOptions } from './types.js';
export interface PlaywrightTestInfoLike {
    annotations?: Array<{
        type: string;
        description?: string;
    }>;
}
export interface DisposableSdgSlice extends SdgSliceData {
    [Symbol.asyncDispose](): Promise<void>;
}
export interface PlaywrightSdgFixtures {
    sdgSlice: (deps: Record<string, unknown>, use: (slice: SdgSliceData) => Promise<void>, testInfo?: PlaywrightTestInfoLike) => Promise<void>;
    sdgOptions: SdgSliceOptions;
}
/**
 * Runs a scoped test callback with an automatically released SDG slice, or returns a
 * `Symbol.asyncDispose`-enabled slice handle when no callback is provided.
 */
export declare function useSdgSlice(options: SdgSliceOptions): Promise<DisposableSdgSlice>;
export declare function useSdgSlice<T>(options: SdgSliceOptions, fn: (slice: SdgSliceData) => Promise<T> | T): Promise<T>;
/**
 * Builds a Playwright `test.extend(...)` fixture definition supplying `sdgSlice` with
 * automatic lease release on test teardown.
 */
export declare function createPlaywrightSdgFixture(defaults?: SdgSliceOptions): PlaywrightSdgFixtures;
