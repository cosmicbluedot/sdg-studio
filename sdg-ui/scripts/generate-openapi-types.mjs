#!/usr/bin/env node
/**
 * Zero-dependency OpenAPI 3.1 -> TypeScript generator for SDG Studio.
 *
 * Reads sdg-ui/openapi/platform-openapi.json (verified in sync with PlatformOpenApiBuilder.java
 * by OpenApiSpecSyncTest) and emits strongly typed schemas, requestBody definitions, response maps,
 * and path parameter contracts into sdg-ui/src/generated/openapi-types.ts.
 *
 * Usage:
 *   node scripts/generate-openapi-types.mjs           # regenerate src/generated/openapi-types.ts
 *   node scripts/generate-openapi-types.mjs --check   # exit 1 if generated file is out of date
 */
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = dirname(fileURLToPath(import.meta.url));
const rootDir = resolve(__dirname, '..');
const specPath = resolve(rootDir, 'openapi/platform-openapi.json');
const outPath = resolve(rootDir, 'src/generated/openapi-types.ts');
const checkOnly = process.argv.includes('--check');

/** Canonical schemas also exported at top level without colliding with domain types in src/types/*. */
const TOP_LEVEL_EXPORT_SCHEMAS = new Set(['CursorPage', 'ProblemDetail', 'SecretProvidersResponse']);

function schemaToTs(schema, indent = '  ') {
  if (!schema || typeof schema !== 'object') return 'unknown';
  if (typeof schema.$ref === 'string') {
    const refName = schema.$ref.split('/').pop();
    return refName ? `ApiSchemas['${refName}']` : 'unknown';
  }
  if (Array.isArray(schema.type)) {
    return schema.type.map((t) => schemaToTs({ ...schema, type: t }, indent)).join(' | ');
  }
  switch (schema.type) {
    case 'null':
      return 'null';
    case 'boolean':
      return 'boolean';
    case 'integer':
    case 'number':
      return 'number';
    case 'string':
      return Array.isArray(schema.enum)
        ? schema.enum.map((v) => JSON.stringify(v)).join(' | ')
        : 'string';
    case 'array': {
      const itemType = schemaToTs(schema.items, indent);
      return itemType.includes(' | ') ? `(${itemType})[]` : `${itemType}[]`;
    }
    case 'object': {
      if (!schema.properties || Object.keys(schema.properties).length === 0) {
        return 'Record<string, unknown>';
      }
      const required = new Set(Array.isArray(schema.required) ? schema.required : []);
      const nextIndent = `${indent}  `;
      const fields = Object.keys(schema.properties)
        .sort()
        .map((key) => {
          const propType = schemaToTs(schema.properties[key], nextIndent);
          const opt = required.has(key) ? '' : '?';
          return `${nextIndent}${key}${opt}: ${propType};`;
        });
      return `{\n${fields.join('\n')}\n${indent}}`;
    }
    default:
      return 'unknown';
  }
}

function generate(spec) {
  const schemas = spec.components?.schemas ?? {};
  const schemaNames = Object.keys(schemas).sort();
  const paths = spec.paths ?? {};
  const pathKeys = Object.keys(paths).sort();

  const lines = [
    '/* eslint-disable */',
    '// AUTO-GENERATED from sdg-ui/openapi/platform-openapi.json by scripts/generate-openapi-types.mjs',
    '// Do not edit by hand — run `npm run gen:api-types` after changing PlatformOpenApiBuilder.java.',
    '',
    `export const OPENAPI_SPEC_VERSION = '${spec.openapi ?? '3.1.0'}' as const;`,
    `export const OPENAPI_API_VERSION = '${spec.info?.version ?? '1.0.0'}' as const;`,
    `export const OPENAPI_SCHEMA_COUNT = ${schemaNames.length} as const;`,
    '',
  ];

  // Top-level canonical primitive exports (backwards-compatible with src/types.ts barrel)
  for (const name of schemaNames) {
    if (!TOP_LEVEL_EXPORT_SCHEMAS.has(name)) continue;
    const def = schemas[name];
    if (def.description) {
      lines.push(`/** ${def.description} */`);
    }
    if (name === 'CursorPage') {
      lines.push('export interface CursorPage<T = Record<string, unknown>> {');
      lines.push('  data: T[];');
      lines.push('  hasMore: boolean;');
      lines.push('  nextCursor: string | null;');
      lines.push('  total: number;');
      lines.push('}');
      lines.push('');
      continue;
    }
    const tsBody = schemaToTs(def, '');
    lines.push(`export interface ${name} ${tsBody}`);
    lines.push('');
  }

  lines.push('export interface ApiSchemas {');
  for (const name of schemaNames) {
    if (TOP_LEVEL_EXPORT_SCHEMAS.has(name)) {
      lines.push(`  ${name}: ${name};`);
    } else {
      const tsBody = schemaToTs(schemas[name], '  ');
      lines.push(`  ${name}: ${tsBody};`);
    }
  }
  lines.push('}');
  lines.push('');
  lines.push('export type OpenApiSchema<K extends keyof ApiSchemas> = ApiSchemas[K];');
  lines.push('');

  lines.push('export interface ApiPaths {');
  for (const p of pathKeys) {
    lines.push(`  '${p}': {`);
    const methods = Object.keys(paths[p]).sort();
    for (const method of methods) {
      const op = paths[p][method];
      const params = Array.isArray(op.parameters) ? op.parameters : [];
      const pathParams = params.filter((pr) => pr.in === 'path');
      const queryParams = params.filter((pr) => pr.in === 'query');
      const reqSchema = op.requestBody?.content?.['application/json']?.schema;
      const responses = op.responses ?? {};
      const statusCodes = Object.keys(responses).sort();

      lines.push(`    ${method}: {`);
      if (pathParams.length > 0) {
        const fields = pathParams.map((pr) => `${pr.name}: ${schemaToTs(pr.schema, '        ')}`).join('; ');
        lines.push(`      pathParams: { ${fields} };`);
      }
      if (queryParams.length > 0) {
        const fields = queryParams.map((pr) => `${pr.name}?: ${schemaToTs(pr.schema, '        ')}`).join('; ');
        lines.push(`      queryParams?: { ${fields} };`);
      }
      if (reqSchema) {
        lines.push(`      requestBody: ${schemaToTs(reqSchema, '      ')};`);
      }
      lines.push('      responses: {');
      for (const code of statusCodes) {
        const resp = responses[code];
        const jsonSchema =
          resp?.content?.['application/json']?.schema ??
          resp?.content?.['application/problem+json']?.schema;
        const tsType = jsonSchema ? schemaToTs(jsonSchema, '          ') : code === '204' ? 'undefined' : 'unknown';
        lines.push(`        ${code}: ${tsType};`);
      }
      lines.push('      };');
      lines.push('    };');
    }
    lines.push('  };');
  }
  lines.push('}');
  lines.push('');
  lines.push('export type ApiPath = keyof ApiPaths;');
  lines.push('');

  return lines.join('\n');
}

const spec = JSON.parse(readFileSync(specPath, 'utf8'));
const generated = generate(spec);

if (checkOnly) {
  let existing = '';
  try {
    existing = readFileSync(outPath, 'utf8');
  } catch {
    console.error(`Missing generated OpenAPI types at ${outPath}. Run: npm run gen:api-types`);
    process.exit(1);
  }
  if (existing !== generated) {
    console.error('Generated OpenAPI TypeScript types are out of sync with openapi/platform-openapi.json.');
    console.error('Run: npm run gen:api-types');
    process.exit(1);
  }
  console.log('OpenAPI TypeScript types are in sync with openapi/platform-openapi.json.');
  process.exit(0);
}

mkdirSync(dirname(outPath), { recursive: true });
writeFileSync(outPath, generated, 'utf8');
console.log(`Generated ${outPath} from ${specPath} (${Object.keys(spec.components?.schemas ?? {}).length} schemas)`);
