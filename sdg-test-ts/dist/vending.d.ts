import { type ExecCommandFn } from './local.js';
import type { SdgSliceData, SdgSliceOptions } from './types.js';
/**
 * Dual-mode dataset vending helper:
 * - Uses `@sdg-studio/sdk` `SdgClient` when `serverUrl` or `SDG_URL` is configured.
 * - Defaults to offline `sdg vend` CLI execution (`LocalSliceVendor`).
 */
export declare function vendSlice(options?: SdgSliceOptions, execFn?: ExecCommandFn): Promise<SdgSliceData>;
