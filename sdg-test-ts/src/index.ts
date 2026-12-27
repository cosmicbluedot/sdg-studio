/**
 * `@sdg-studio/test` — Dual-mode TypeScript & Playwright test helper for SDG Studio.
 */

export { vendLocalSlice, type ExecCommandFn } from './local.js';
export { vendSlice } from './vending.js';
export { expectSdgSliceValid } from './assertions.js';
export {
  createPlaywrightSdgFixture,
  useSdgSlice,
  type DisposableSdgSlice,
  type PlaywrightSdgFixtures,
  type PlaywrightTestInfoLike,
} from './playwright.js';
export type {
  ColumnPredicateExpectation,
  ForeignKeyExpectation,
  SdgClientLike,
  SdgSliceData,
  SdgSliceOptions,
  SdgValidationOptions,
  SliceFormat,
} from './types.js';
