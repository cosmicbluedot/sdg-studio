import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { TrustSummaryStrip } from '../components/runs/TrustSummaryStrip';
import { canonicalizeAttestationBody } from '../utils/canonicalJson';

async function sha256Hex(text: string): Promise<string> {
  const bytes = new TextEncoder().encode(text);
  const digest = await globalThis.crypto.subtle.digest('SHA-256', bytes);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

describe('TrustSummaryStrip', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it('renders overall fidelity SVG ring, FK/assertion pass counts, and zCDP badge', () => {
    render(
      <MantineProvider env="test">
        <TrustSummaryStrip
          runId="run-trust-1"
          overallScorePct={94.2}
          allForeignKeysVerified
          assertions={[
            { name: 'Min rows', table: 'ORDERS', passed: true, details: 'ok' },
            { name: 'Zero nulls', table: 'ORDERS', passed: false, details: '1 null' },
          ]}
          protectionClassification="ANONYMIZED_ZCDP_PROFILE"
          zcdpReceipt="rho=0.05"
        />
      </MantineProvider>
    );

    expect(screen.getByRole('img', { name: /Overall statistical fidelity 94\.2 percent/i })).toBeInTheDocument();
    expect(screen.getByText('FK: Verified')).toBeVisible();
    expect(screen.getByText('Assertions: 1/2 Pass')).toBeVisible();
    expect(screen.getByText('zCDP Receipt')).toBeVisible();
    expect(screen.getByText('ANONYMIZED_ZCDP_PROFILE')).toBeVisible();
  });

  it('verifies raw JSON canonical SHA-256 (preserving 1000.0) and JWKS key match with WebCrypto fallback', async () => {
    const rawUnsignedTemplate = `{
  "zFloat": 1000.0,
  "runId": "run-trust-2",
  "privacy": { "trustTier": "SERVER_ENFORCED_ZCDP", "zcdpReceipt": "rho=0.1" },
  "protectionClassification": "ANONYMIZED_ZCDP_PROFILE",
  "integrity": {
    "algorithm": "EdDSA",
    "kid": "k-ed-1",
    "canonicalSha256": "__SHA__",
    "signature": "AAAA"
  }
}`;
    const canonicalBody = canonicalizeAttestationBody(rawUnsignedTemplate);
    expect(canonicalBody).toContain('1000.0');
    const actualSha = await sha256Hex(canonicalBody);
    const rawAttestation = rawUnsignedTemplate.replace('__SHA__', actualSha);

    vi.stubGlobal(
      'fetch',
      vi.fn((url: string) => {
        if (url.includes('/attestation')) {
          return Promise.resolve(new Response(rawAttestation, { status: 200 }));
        }
        return Promise.resolve(
          new Response(
            JSON.stringify({
              keys: [{ kid: 'k-ed-1', kty: 'OKP', crv: 'Ed25519', alg: 'EdDSA', x: 'AAAA' }],
            }),
            { status: 200 }
          )
        );
      })
    );

    // Case 1: WebCrypto importKey throws (e.g. browser without Ed25519 WebCrypto) -> Digest & JWKS Key Matched
    vi.spyOn(globalThis.crypto.subtle, 'importKey').mockRejectedValueOnce(
      new DOMException('Unsupported', 'NotSupportedError')
    );

    render(
      <MantineProvider env="test">
        <TrustSummaryStrip runId="run-trust-2" overallScorePct={98.0} allForeignKeysVerified assertions={[]} />
      </MantineProvider>
    );

    fireEvent.click(screen.getByRole('button', { name: /Verify JWKS Signature/i }));
    expect(
      await screen.findByText(/Digest & JWKS Key Matched \(EdDSA WebCrypto unavailable in this browser\)/i)
    ).toBeVisible();

    // Case 2: WebCrypto verifies true
    vi.spyOn(globalThis.crypto.subtle, 'importKey').mockResolvedValueOnce({} as CryptoKey);
    vi.spyOn(globalThis.crypto.subtle, 'verify').mockResolvedValueOnce(true);

    fireEvent.click(screen.getByRole('button', { name: /Verify JWKS Signature/i }));
    await waitFor(() => {
      expect(screen.getByText(/Verified \(EdDSA · kid k-ed-1\)/i)).toBeVisible();
    });
  });

  it('detects canonical SHA-256 digest mismatch when payload is altered', async () => {
    const rawAttestation = JSON.stringify({
      runId: 'run-tampered',
      protectionClassification: 'SYNTHETIC_GENERATED',
      integrity: {
        algorithm: 'EdDSA',
        kid: 'k-1',
        canonicalSha256: '0'.repeat(64),
        signature: 'AAAA',
      },
    });

    vi.stubGlobal(
      'fetch',
      vi.fn((url: string) => {
        if (url.includes('/attestation')) {
          return Promise.resolve(new Response(rawAttestation, { status: 200 }));
        }
        return Promise.resolve(new Response(JSON.stringify({ keys: [] }), { status: 200 }));
      })
    );

    render(
      <MantineProvider env="test">
        <TrustSummaryStrip runId="run-tampered" overallScorePct={85.0} />
      </MantineProvider>
    );

    fireEvent.click(screen.getByRole('button', { name: /Verify JWKS Signature/i }));
    expect(await screen.findByText('Canonical SHA-256 digest mismatch.')).toBeVisible();
  });
});
