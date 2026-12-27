import { execFile } from 'node:child_process';
import { existsSync } from 'node:fs';
import path from 'node:path';
import { promisify } from 'node:util';
import type { SdgSliceData, SdgSliceOptions, SliceFormat } from './types.js';

const execFileAsync = promisify(execFile);

export type ExecCommandFn = (
  file: string,
  args: string[]
) => Promise<{ stdout: string; stderr: string }>;

const defaultExec: ExecCommandFn = (file, args) =>
  execFileAsync(file, args, { maxBuffer: 32 * 1024 * 1024 });

function buildCliArgs(options: SdgSliceOptions): string[] {
  const projectFile = options.projectFile?.trim() || 'sdg-project.yaml';
  const rows = Math.max(1, options.rows ?? 1);
  const format: SliceFormat = options.format ?? 'JSON';
  const args = [
    'vend',
    '-p',
    projectFile,
    '--rows',
    String(rows),
    '--format',
    format,
    '--local',
    '--json',
  ];
  if (options.seed !== undefined) {
    args.push('--seed', String(options.seed));
  }
  if (options.tables && options.tables.length > 0) {
    args.push('--tables', options.tables.join(','));
    if (options.includeChildren === false) {
      args.push('--no-include-children');
    }
  }
  return args;
}

function resolveCandidateJar(options: SdgSliceOptions): string | undefined {
  const explicit = options.sdgCliJar?.trim() || process.env.SDG_CLI_JAR?.trim();
  if (explicit) return explicit;
  const cwdDefault = path.resolve(process.cwd(), 'sdg-cli/target/sdg-cli.jar');
  if (existsSync(cwdDefault)) return cwdDefault;
  const parentDefault = path.resolve(process.cwd(), '../sdg-cli/target/sdg-cli.jar');
  if (existsSync(parentDefault)) return parentDefault;
  return undefined;
}

async function runCli(
  args: string[],
  options: SdgSliceOptions,
  execFn: ExecCommandFn
): Promise<string> {
  const explicitBin = options.sdgBin?.trim() || process.env.SDG_BIN?.trim();
  if (explicitBin) {
    const res = await execFn(explicitBin, args);
    return res.stdout;
  }
  try {
    const res = await execFn('sdg', args);
    return res.stdout;
  } catch (err) {
    const code = (err as NodeJS.ErrnoException | undefined)?.code;
    if (code !== 'ENOENT') {
      throw err;
    }
  }
  const jarPath = resolveCandidateJar(options);
  if (jarPath) {
    const res = await execFn('java', ['-jar', jarPath, ...args]);
    return res.stdout;
  }
  throw new Error(
    'Unable to locate local sdg CLI binary (SDG_BIN / sdg on PATH) or sdg-cli.jar (SDG_CLI_JAR).'
  );
}

/**
 * Vends a synthetic dataset slice locally via the `sdg` CLI (`LocalSliceVendor`).
 */
export async function vendLocalSlice(
  options: SdgSliceOptions = {},
  execFn: ExecCommandFn = defaultExec
): Promise<SdgSliceData> {
  const args = buildCliArgs(options);
  const stdout = await runCli(args, options, execFn);
  const trimmed = stdout.trim();
  if (!trimmed) {
    throw new Error('sdg vend returned empty stdout.');
  }
  const parsed = JSON.parse(trimmed) as Record<string, unknown>;
  const format = ((parsed.format as SliceFormat | undefined) ?? options.format ?? 'JSON') as SliceFormat;
  return {
    mode: 'local',
    vendId: String(parsed.vendId ?? ''),
    project: options.project,
    scenario: options.scenario,
    seed: Number(parsed.seed ?? options.seed ?? 0),
    durationMs: Number(parsed.durationMs ?? 0),
    format,
    qualityPassed: parsed.qualityPassed !== false,
    truncated: Boolean(parsed.truncated),
    servedFromPool: false,
    rowCounts: (parsed.rowCounts as Record<string, number> | undefined) ?? {},
    columns: (parsed.columns as Record<string, string[]> | undefined) ?? {},
    tables: (parsed.tables as Record<string, Record<string, unknown>[]> | undefined) ?? {},
    formattedText: (parsed.formattedText as string | null | undefined) ?? null,
    formattedFiles: (parsed.formattedFiles as Record<string, string> | null | undefined) ?? null,
  };
}
