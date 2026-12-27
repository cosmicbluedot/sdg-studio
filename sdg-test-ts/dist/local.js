import { execFile } from 'node:child_process';
import { existsSync } from 'node:fs';
import path from 'node:path';
import { promisify } from 'node:util';
const execFileAsync = promisify(execFile);
const defaultExec = (file, args) => execFileAsync(file, args, { maxBuffer: 32 * 1024 * 1024 });
function buildCliArgs(options) {
    const projectFile = options.projectFile?.trim() || 'sdg-project.yaml';
    const rows = Math.max(1, options.rows ?? 1);
    const format = options.format ?? 'JSON';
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
function resolveCandidateJar(options) {
    const explicit = options.sdgCliJar?.trim() || process.env.SDG_CLI_JAR?.trim();
    if (explicit)
        return explicit;
    const cwdDefault = path.resolve(process.cwd(), 'sdg-cli/target/sdg-cli.jar');
    if (existsSync(cwdDefault))
        return cwdDefault;
    const parentDefault = path.resolve(process.cwd(), '../sdg-cli/target/sdg-cli.jar');
    if (existsSync(parentDefault))
        return parentDefault;
    return undefined;
}
async function runCli(args, options, execFn) {
    const explicitBin = options.sdgBin?.trim() || process.env.SDG_BIN?.trim();
    if (explicitBin) {
        const res = await execFn(explicitBin, args);
        return res.stdout;
    }
    try {
        const res = await execFn('sdg', args);
        return res.stdout;
    }
    catch (err) {
        const code = err?.code;
        if (code !== 'ENOENT') {
            throw err;
        }
    }
    const jarPath = resolveCandidateJar(options);
    if (jarPath) {
        const res = await execFn('java', ['-jar', jarPath, ...args]);
        return res.stdout;
    }
    throw new Error('Unable to locate local sdg CLI binary (SDG_BIN / sdg on PATH) or sdg-cli.jar (SDG_CLI_JAR).');
}
/**
 * Vends a synthetic dataset slice locally via the `sdg` CLI (`LocalSliceVendor`).
 */
export async function vendLocalSlice(options = {}, execFn = defaultExec) {
    const args = buildCliArgs(options);
    const stdout = await runCli(args, options, execFn);
    const trimmed = stdout.trim();
    if (!trimmed) {
        throw new Error('sdg vend returned empty stdout.');
    }
    const parsed = JSON.parse(trimmed);
    const format = (parsed.format ?? options.format ?? 'JSON');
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
        rowCounts: parsed.rowCounts ?? {},
        columns: parsed.columns ?? {},
        tables: parsed.tables ?? {},
        formattedText: parsed.formattedText ?? null,
        formattedFiles: parsed.formattedFiles ?? null,
    };
}
