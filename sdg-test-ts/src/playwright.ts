import { vendSlice } from './vending.js';
import type { SdgSliceData, SdgSliceOptions } from './types.js';

export interface PlaywrightTestInfoLike {
  annotations?: Array<{ type: string; description?: string }>;
}

export interface DisposableSdgSlice extends SdgSliceData {
  [Symbol.asyncDispose](): Promise<void>;
}

export interface PlaywrightSdgFixtures {
  sdgSlice: (
    deps: Record<string, unknown>,
    use: (slice: SdgSliceData) => Promise<void>,
    testInfo?: PlaywrightTestInfoLike
  ) => Promise<void>;
  sdgOptions: SdgSliceOptions;
}

/**
 * Runs a scoped test callback with an automatically released SDG slice, or returns a
 * `Symbol.asyncDispose`-enabled slice handle when no callback is provided.
 */
export async function useSdgSlice(options: SdgSliceOptions): Promise<DisposableSdgSlice>;
export async function useSdgSlice<T>(
  options: SdgSliceOptions,
  fn: (slice: SdgSliceData) => Promise<T> | T
): Promise<T>;
export async function useSdgSlice<T>(
  options: SdgSliceOptions = {},
  fn?: (slice: SdgSliceData) => Promise<T> | T
): Promise<T | DisposableSdgSlice> {
  const slice = await vendSlice(options);
  if (fn) {
    try {
      return await fn(slice);
    } finally {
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
export function createPlaywrightSdgFixture(defaults: SdgSliceOptions = {}): PlaywrightSdgFixtures {
  return {
    sdgOptions: defaults,
    sdgSlice: async (deps, use, testInfo) => {
      const baseOpts = (deps.sdgOptions as SdgSliceOptions | undefined) ?? defaults;
      let annotationOverrides: SdgSliceOptions = {};
      const sdgAnn = testInfo?.annotations?.find((a) => a.type === 'sdg' && a.description);
      if (sdgAnn?.description) {
        try {
          annotationOverrides = JSON.parse(sdgAnn.description) as SdgSliceOptions;
        } catch {
          // Ignore non-JSON sdg annotation descriptions
        }
      }
      const merged: SdgSliceOptions = { ...baseOpts, ...annotationOverrides };
      const slice = await vendSlice(merged);
      try {
        await use(slice);
      } finally {
        await slice.release?.();
      }
    },
  };
}
