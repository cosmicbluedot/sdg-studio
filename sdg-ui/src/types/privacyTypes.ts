export type PrivacyTrustTier =
  'SERVER_ENFORCED_ZCDP' | 'CLIENT_SELF_ATTESTED_ZCDP' | 'UNVERIFIED_CLIENT_IMPORT' | 'NON_DP_SUMMARY';

export interface ZcdpReceipt {
  rhoTotal: number;
  rhoSpent: number;
  delta: number;
  effectiveEpsilon: number;
  queryCount: number;
  mechanism: string;
}

export interface PrivacyProfileEnvelope {
  trustTier: PrivacyTrustTier;
  zcdpReceipt?: ZcdpReceipt | null;
  algorithmVersion: string;
}
