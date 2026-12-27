import type { SdgSliceData, SdgSliceOptions } from './types.js';
export type ExecCommandFn = (file: string, args: string[]) => Promise<{
    stdout: string;
    stderr: string;
}>;
/**
 * Vends a synthetic dataset slice locally via the `sdg` CLI (`LocalSliceVendor`).
 */
export declare function vendLocalSlice(options?: SdgSliceOptions, execFn?: ExecCommandFn): Promise<SdgSliceData>;
