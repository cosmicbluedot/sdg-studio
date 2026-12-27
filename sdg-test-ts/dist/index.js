/**
 * `@sdg-studio/test` — Dual-mode TypeScript & Playwright test helper for SDG Studio.
 */
export { vendLocalSlice } from './local.js';
export { vendSlice } from './vending.js';
export { expectSdgSliceValid } from './assertions.js';
export { createPlaywrightSdgFixture, useSdgSlice, } from './playwright.js';
