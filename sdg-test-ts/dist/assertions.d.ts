import type { SdgSliceData, SdgValidationOptions } from './types.js';
/**
 * Validates quality status, row counts, non-null columns, FK integrity, and custom column predicates
 * for a vended synthetic dataset slice.
 */
export declare function expectSdgSliceValid(slice: SdgSliceData, options?: SdgValidationOptions): void;
