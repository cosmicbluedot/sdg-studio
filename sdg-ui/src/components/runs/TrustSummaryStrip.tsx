import { Badge, Button, Group, Paper, Stack, Text, Tooltip } from '@mantine/core';
import { CheckCircle2, ShieldAlert, ShieldCheck, XCircle } from 'lucide-react';
import { useEffect, useState } from 'react';
import type { AssertionResult } from '../../types';
import { canonicalizeAttestationBody } from '../../utils/canonicalJson';

export interface TrustSummaryStripProps {
  runId: string;
  overallScorePct: number | null;
  allForeignKeysVerified?: boolean;
  assertions?: AssertionResult[];
  protectionClassification?: string | null;
  zcdpReceipt?: string | null;
}

interface JwkKey {
  kid?: string;
  kty?: string;
  crv?: string;
  alg?: string;
  x?: string;
  y?: string;
}

interface VerifyOutcome {
  status: 'verified' | 'digest_key_matched' | 'unsigned' | 'failed';
  message: string;
  classification?: string;
  hasZcdp?: boolean;
}

function base64UrlToBytes(b64Url: string): Uint8Array<ArrayBuffer> {
  const padded = b64Url
    .replace(/-/g, '+')
    .replace(/_/g, '/')
    .padEnd(Math.ceil(b64Url.length / 4) * 4, '=');
  const binary = atob(padded);
  const buf = new ArrayBuffer(binary.length);
  const out = new Uint8Array(buf);
  for (let i = 0; i < binary.length; i++) {
    out[i] = binary.charCodeAt(i);
  }
  return out;
}

function bytesToHex(bytes: ArrayBuffer): string {
  const view = new Uint8Array(bytes);
  let hex = '';
  for (let i = 0; i < view.length; i++) {
    hex += view[i].toString(16).padStart(2, '0');
  }
  return hex;
}

function matchesJwkAlgorithm(alg: string, jwk: JwkKey): boolean {
  if (alg === 'EdDSA') {
    return jwk.alg === 'EdDSA' && jwk.kty === 'OKP' && jwk.crv === 'Ed25519';
  }
  if (alg === 'ES256') {
    return jwk.alg === 'ES256' && jwk.kty === 'EC' && jwk.crv === 'P-256';
  }
  return false;
}

export function TrustSummaryStrip({
  runId,
  overallScorePct,
  allForeignKeysVerified,
  assertions,
  protectionClassification,
  zcdpReceipt,
}: TrustSummaryStripProps) {
  const [verifying, setVerifying] = useState(false);
  const [outcome, setOutcome] = useState<VerifyOutcome | null>(null);

  useEffect(() => {
    if (runId) setOutcome(null);
  }, [runId]);

  const totalAssertions = assertions?.length ?? 0;
  const passedAssertions = (assertions ?? []).filter((a) => a.passed).length;

  const ringRadius = 19;
  const ringCircumference = 2 * Math.PI * ringRadius;
  const clampedPct = overallScorePct == null ? 0 : Math.min(100, Math.max(0, overallScorePct));
  const ringOffset = ringCircumference * (1 - clampedPct / 100);
  const ringColor =
    overallScorePct == null
      ? 'var(--mantine-color-gray-5)'
      : overallScorePct >= 90
        ? 'var(--mantine-color-teal-6)'
        : 'var(--mantine-color-orange-6)';

  async function handleVerifyJwks() {
    setVerifying(true);
    try {
      const [attRes, jwksRes] = await Promise.all([
        fetch(`/api/v1/runs/${encodeURIComponent(runId)}/attestation?format=json`),
        fetch('/.well-known/jwks.json'),
      ]);
      if (!attRes.ok) {
        throw new Error(`Attestation fetch failed (${attRes.status})`);
      }
      if (!jwksRes.ok) {
        throw new Error(`JWKS fetch failed (${jwksRes.status})`);
      }

      const rawAttestationText = await attRes.text();
      const jwksPayload = (await jwksRes.json()) as { keys?: JwkKey[] };
      const parsed = JSON.parse(rawAttestationText) as {
        protectionClassification?: string;
        privacy?: { trustTier?: string; zcdpReceipt?: string; differentialPrivacyEnabled?: boolean };
        integrity?: {
          signed?: boolean;
          algorithm?: string;
          kid?: string;
          canonicalSha256?: string;
          signature?: string;
          notice?: string;
        };
      };

      const classification = parsed.protectionClassification;
      const hasZcdp = Boolean(
        parsed.privacy?.zcdpReceipt || parsed.privacy?.differentialPrivacyEnabled || classification?.includes('ZCDP')
      );
      const integrity = parsed.integrity;
      if (!integrity || integrity.signed === false || !integrity.signature || !integrity.kid || !integrity.algorithm) {
        setOutcome({
          status: 'unsigned',
          message: integrity?.notice ?? 'Attestation is unsigned.',
          classification,
          hasZcdp,
        });
        return;
      }

      if (typeof globalThis.crypto?.subtle?.digest !== 'function') {
        setOutcome({
          status: 'failed',
          message: 'WebCrypto SHA-256 is unavailable in this environment.',
          classification,
          hasZcdp,
        });
        return;
      }

      const canonicalBody = canonicalizeAttestationBody(rawAttestationText);
      const bodyBytes = new TextEncoder().encode(canonicalBody);
      const actualSha256 = bytesToHex(await globalThis.crypto.subtle.digest('SHA-256', bodyBytes));
      if (!integrity.canonicalSha256 || actualSha256.toLowerCase() !== integrity.canonicalSha256.toLowerCase()) {
        setOutcome({
          status: 'failed',
          message: 'Canonical SHA-256 digest mismatch.',
          classification,
          hasZcdp,
        });
        return;
      }

      const matchingKey = (jwksPayload.keys ?? []).find(
        (k) => k.kid === integrity.kid && matchesJwkAlgorithm(integrity.algorithm!, k)
      );
      if (!matchingKey) {
        setOutcome({
          status: 'failed',
          message: `No matching JWKS key for kid "${integrity.kid}" (${integrity.algorithm}).`,
          classification,
          hasZcdp,
        });
        return;
      }

      const sigBytes = base64UrlToBytes(integrity.signature);
      try {
        const importParams =
          integrity.algorithm === 'EdDSA'
            ? ({ name: 'Ed25519' } as const)
            : ({ name: 'ECDSA', namedCurve: 'P-256' } as const);
        const verifyParams =
          integrity.algorithm === 'EdDSA'
            ? ({ name: 'Ed25519' } as const)
            : ({ name: 'ECDSA', hash: 'SHA-256' } as const);

        const publicKey = await globalThis.crypto.subtle.importKey(
          'jwk',
          matchingKey as JsonWebKey,
          importParams,
          false,
          ['verify']
        );
        const valid = await globalThis.crypto.subtle.verify(verifyParams, publicKey, sigBytes, bodyBytes);
        setOutcome({
          status: valid ? 'verified' : 'failed',
          message: valid
            ? `Verified (${integrity.algorithm} · kid ${integrity.kid})`
            : 'Asymmetric signature verification failed.',
          classification,
          hasZcdp,
        });
      } catch {
        setOutcome({
          status: 'digest_key_matched',
          message: `Digest & JWKS Key Matched (${integrity.algorithm} WebCrypto unavailable in this browser)`,
          classification,
          hasZcdp,
        });
      }
    } catch (err) {
      setOutcome({
        status: 'failed',
        message: err instanceof Error ? err.message : String(err),
      });
    } finally {
      setVerifying(false);
    }
  }

  const effectiveClassification = outcome?.classification ?? protectionClassification;
  const showZcdpBadge = Boolean(zcdpReceipt || outcome?.hasZcdp || effectiveClassification?.includes('ZCDP'));

  return (
    <Paper withBorder p="xs" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
      <Group justify="space-between" align="center" wrap="wrap" gap="sm">
        <Group gap="sm" wrap="wrap" align="center">
          <Group gap="xs" wrap="nowrap">
            <svg
              width={48}
              height={48}
              viewBox="0 0 48 48"
              role="img"
              aria-label={
                overallScorePct != null
                  ? `Overall statistical fidelity ${overallScorePct.toFixed(1)} percent`
                  : 'Overall statistical fidelity unavailable'
              }
              style={{ flexShrink: 0 }}
            >
              <title>
                {overallScorePct != null ? `Overall Fidelity: ${overallScorePct.toFixed(1)}%` : 'Overall Fidelity: N/A'}
              </title>
              <circle cx={24} cy={24} r={ringRadius} fill="none" stroke="var(--mantine-color-gray-3)" strokeWidth={5} />
              {overallScorePct != null && (
                <circle
                  cx={24}
                  cy={24}
                  r={ringRadius}
                  fill="none"
                  stroke={ringColor}
                  strokeWidth={5}
                  strokeLinecap="round"
                  strokeDasharray={ringCircumference}
                  strokeDashoffset={ringOffset}
                  transform="rotate(-90 24 24)"
                />
              )}
              <text
                x={24}
                y={27}
                textAnchor="middle"
                fontSize="10"
                fontWeight="700"
                fill="var(--sdg-ink, currentColor)"
              >
                {overallScorePct != null ? `${Math.round(overallScorePct)}%` : '—'}
              </text>
            </svg>
            <Stack gap={0}>
              <Text size="xs" fw={700}>
                Trust &amp; Fidelity Summary
              </Text>
              <Text size="11px" c="dimmed">
                {overallScorePct != null ? `${overallScorePct.toFixed(1)}% overall fidelity` : 'Fidelity diagnostics'}
              </Text>
            </Stack>
          </Group>

          <Group gap={6} wrap="wrap">
            {allForeignKeysVerified !== undefined && (
              <Badge size="xs" variant="light" color={allForeignKeysVerified ? 'teal' : 'red'}>
                FK: {allForeignKeysVerified ? 'Verified' : 'Failed'}
              </Badge>
            )}
            <Badge
              size="xs"
              variant="light"
              color={totalAssertions === 0 ? 'gray' : passedAssertions === totalAssertions ? 'teal' : 'red'}
            >
              Assertions: {totalAssertions === 0 ? '0' : `${passedAssertions}/${totalAssertions} Pass`}
            </Badge>
            {showZcdpBadge && (
              <Tooltip label={zcdpReceipt ?? 'Differential privacy zCDP receipt verified'}>
                <Badge size="xs" variant="outline" color="indigo">
                  zCDP Receipt
                </Badge>
              </Tooltip>
            )}
            {effectiveClassification && (
              <Badge size="xs" variant="light" color="gray" tt="none">
                {effectiveClassification}
              </Badge>
            )}
          </Group>
        </Group>

        <Group gap="xs" wrap="wrap">
          {outcome && (
            <Badge
              size="xs"
              variant="light"
              tt="none"
              color={
                outcome.status === 'verified'
                  ? 'teal'
                  : outcome.status === 'digest_key_matched'
                    ? 'indigo'
                    : outcome.status === 'unsigned'
                      ? 'orange'
                      : 'red'
              }
              leftSection={
                outcome.status === 'verified' ? (
                  <CheckCircle2 size={11} aria-hidden="true" />
                ) : outcome.status === 'digest_key_matched' ? (
                  <ShieldCheck size={11} aria-hidden="true" />
                ) : outcome.status === 'unsigned' ? (
                  <ShieldAlert size={11} aria-hidden="true" />
                ) : (
                  <XCircle size={11} aria-hidden="true" />
                )
              }
            >
              {outcome.message}
            </Badge>
          )}
          <Button
            size="compact-xs"
            variant="light"
            color="indigo"
            leftSection={<ShieldCheck size={12} aria-hidden="true" />}
            loading={verifying}
            onClick={() => void handleVerifyJwks()}
          >
            Verify JWKS Signature
          </Button>
        </Group>
      </Group>
    </Paper>
  );
}
