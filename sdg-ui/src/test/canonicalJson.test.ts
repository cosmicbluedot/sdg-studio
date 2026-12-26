import { describe, expect, it } from 'vitest';
import { canonicalizeAttestationBody, canonicalizeJson } from '../utils/canonicalJson';

describe('canonicalJson', () => {
  it('preserves exact numeric token representations like 1000.0, -0.0, and 1e5 while sorting nested keys', () => {
    const raw = `{
  "z": 1000.0,
  "a": {
    "beta": -0.0,
    "alpha": 1000,
    "gamma": 1e5
  },
  "m": [true, false, null, "hello \\"world\\""]
}`;
    expect(canonicalizeJson(raw)).toBe(
      '{"a":{"alpha":1000,"beta":-0.0,"gamma":1e5},"m":[true,false,null,"hello \\"world\\""],"z":1000.0}'
    );
  });

  it('strips top-level integrity block and preserves nested floats in canonicalizeAttestationBody', () => {
    const rawAttestation = `{
  "runId": "run-42",
  "privacy": {
    "epsilon": 1.0,
    "kAnonymityThreshold": 5
  },
  "integrity": {
    "algorithm": "EdDSA",
    "kid": "key-1",
    "canonicalSha256": "deadbeef"
  },
  "rowsEmitted": 500,
  "confidence": 1000.0
}`;
    expect(canonicalizeAttestationBody(rawAttestation)).toBe(
      '{"confidence":1000.0,"privacy":{"epsilon":1.0,"kAnonymityThreshold":5},"rowsEmitted":500,"runId":"run-42"}'
    );
  });

  it('throws on malformed or non-object attestation JSON', () => {
    expect(() => canonicalizeJson('{bad')).toThrow();
    expect(() => canonicalizeAttestationBody('[1, 2, 3]')).toThrow(/must be a JSON object/i);
    expect(() => canonicalizeJson('{"a":1} trailing')).toThrow(/Trailing JSON content/i);
  });
});
