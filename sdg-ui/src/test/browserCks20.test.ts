import { describe, expect, it } from 'vitest';
import {
  createCyclicEntropySource,
  estimateBoundsDp,
  estimateJointExpQuantiles,
  estimateJointExpQuantilesWithDpBounds,
  isotonicNonDecreasing,
  sampleBernoulliExp,
  sampleDiscreteGaussian,
  sampleDiscreteGaussianBigInt,
  sampleDiscreteGaussianForRho,
  sampleDiscreteLaplace,
  toPositiveDyadicRational,
  uniformBigInteger,
  ZcdpBudgetLedger,
} from '../wasm/browserCks20';

// Exact golden entropy stream from Java ZcdpAndDiscreteGaussianTest.java
const GOLDEN_VECTOR_BYTES = new Uint8Array([
  0x13, 0x57, 0x9b, 0xdf, 0x24, 0x68, 0xac, 0xf0, 0x05, 0x39, 0x7d, 0xc1, 0x42, 0x86, 0xca, 0x0e, 0x71, 0xb5, 0xf9,
  0x2d, 0x61, 0xa5, 0xe9, 0x1d,
]);

describe('browserCks20 WebCrypto / BigInt CKS20 parity', () => {
  it('produces bit-identical DiscreteGaussianSampler draws matching Java golden vectors', () => {
    const rngA = createCyclicEntropySource(GOLDEN_VECTOR_BYTES);
    const rngB = createCyclicEntropySource(GOLDEN_VECTOR_BYTES);

    const drawsA: number[] = [];
    const drawsB: number[] = [];
    for (let i = 0; i < 32; i++) {
      drawsA.push(sampleDiscreteGaussian(3.25, rngA));
      drawsB.push(sampleDiscreteGaussian(3.25, rngB));
    }
    expect(drawsA).toEqual(drawsB);
    expect(drawsA.slice(0, 8)).toEqual([-3, -1, -3, -1, -3, -1, -3, -1]);

    const ratA = createCyclicEntropySource(GOLDEN_VECTOR_BYTES);
    const ratB = createCyclicEntropySource(GOLDEN_VECTOR_BYTES);
    const x1 = sampleDiscreteGaussianBigInt(25n, 4n, ratA);
    const x2 = sampleDiscreteGaussianBigInt(25n, 4n, ratB);
    expect(x1).toBe(-3n);
    expect(x2).toBe(-3n);

    expect(sampleBernoulliExp(0n, 1n, ratA)).toBe(true);
    expect(sampleBernoulliExp(7n, 3n, createCyclicEntropySource(GOLDEN_VECTOR_BYTES))).toBe(
      sampleBernoulliExp(7n, 3n, createCyclicEntropySource(GOLDEN_VECTOR_BYTES))
    );

    const subnormal = toPositiveDyadicRational(Number.MIN_VALUE);
    expect(subnormal).toEqual([1n, 1n << 1074n]);

    const exactTwoHalf = toPositiveDyadicRational(2.5);
    expect(exactTwoHalf).toEqual([5n, 2n]);
  });

  it('handles zero sensitivity/sigma, sampleForRho, and validates invalid inputs', () => {
    const rng = createCyclicEntropySource(GOLDEN_VECTOR_BYTES);
    expect(sampleDiscreteGaussian(0, rng)).toBe(0);
    expect(sampleDiscreteGaussianForRho(0, 0.5, rng)).toBe(0);
    expect(Number.isInteger(sampleDiscreteGaussianForRho(1.0, 0.25, rng))).toBe(true);
    expect(uniformBigInteger(1n, rng)).toBe(0n);

    expect(() => createCyclicEntropySource(new Uint8Array(0))).toThrow();
    expect(() => sampleDiscreteGaussian(-1, rng)).toThrow();
    expect(() => sampleDiscreteGaussian(Number.NaN, rng)).toThrow();
    expect(() => sampleDiscreteGaussianForRho(-1, 0.5, rng)).toThrow();
    expect(() => sampleDiscreteGaussianForRho(1, 0, rng)).toThrow();
    expect(() => sampleDiscreteGaussianBigInt(0n, 1n, rng)).toThrow();
    expect(() => sampleDiscreteLaplace(0n, rng)).toThrow();
    expect(() => sampleBernoulliExp(-1n, 1n, rng)).toThrow();
    expect(() => toPositiveDyadicRational(0)).toThrow();
  });

  it('matches Java ZcdpBudgetLedger golden conversions and enforces budget ceiling', () => {
    expect(ZcdpBudgetLedger.rhoFromEpsilonDelta(2.0, 1e-6)).toBeCloseTo(0.06757388167314415, 14);
    expect(ZcdpBudgetLedger.epsilonFromRhoDelta(0.05, 1e-6)).toBeCloseTo(1.71225813626911, 13);

    for (const eps of [0.5, 1.0, 2.0, 5.0, 10.0]) {
      const rho = ZcdpBudgetLedger.rhoFromEpsilonDelta(eps, ZcdpBudgetLedger.DEFAULT_DELTA);
      const back = ZcdpBudgetLedger.epsilonFromRhoDelta(rho, ZcdpBudgetLedger.DEFAULT_DELTA);
      expect(back).toBeCloseTo(eps, 9);
    }

    const ledger = ZcdpBudgetLedger.fromEpsilon(2.0);
    const rhoTotal = ledger.rhoTotal;
    expect(ledger.delta).toBe(1e-6);
    expect(ledger.remaining).toBe(rhoTotal);

    const a1 = ledger.allocate(0.4);
    const a2 = ledger.spend('query_two', rhoTotal * 0.6);
    expect(a1 + a2).toBeCloseTo(rhoTotal, 12);
    expect(ledger.queryCount).toBe(2);

    expect(() => ledger.spend('overrun', 1e-9)).toThrow(/zCDP budget exceeded/);
    expect(() => ledger.allocate(0.01)).toThrow();
    expect(ledger.queryCount).toBe(2);

    const receipt = ledger.receipt();
    expect(receipt.rhoSpent).toBeLessThanOrEqual(receipt.rhoTotal);
    expect(receipt.effectiveEpsilon).toBeCloseTo(2.0, 6);
    expect(receipt.mechanism).toBe(ZcdpBudgetLedger.DEFAULT_MECHANISM);

    const direct = ZcdpBudgetLedger.ofRho(0.5);
    expect(direct.receipt().effectiveEpsilon).toBe(0);
    expect(() => ZcdpBudgetLedger.ofRho(0)).toThrow();
    expect(() => ZcdpBudgetLedger.ofRho(1, 1)).toThrow();
    expect(() => direct.spend('  ', 0.1)).toThrow();
    expect(() => direct.spend('q', -0.1)).toThrow();
    expect(() => direct.allocate(0)).toThrow();
  });

  it('computes PAVA L2-optimal isotonic projection and DP JointExpQuantiles', () => {
    expect(isotonicNonDecreasing([])).toEqual([]);
    expect(isotonicNonDecreasing([5])).toEqual([5]);
    const projected = isotonicNonDecreasing([4, 2, 1, 5, 3]);
    expect(projected[0]).toBeCloseTo(7 / 3, 12);
    expect(projected[1]).toBeCloseTo(7 / 3, 12);
    expect(projected[2]).toBeCloseTo(7 / 3, 12);
    expect(projected[3]).toBeCloseTo(4, 12);
    expect(projected[4]).toBeCloseTo(4, 12);

    const rng = createCyclicEntropySource(GOLDEN_VECTOR_BYTES);
    const uniform = Array.from({ length: 200 }, (_, i) => i * 0.5);
    const est = estimateJointExpQuantiles(uniform, [0.1, 0.5, 0.9], 0, 100, 0.25, rng);
    expect(est).toHaveLength(3);
    expect(est[0]).toBeLessThanOrEqual(est[1]);
    expect(est[1]).toBeLessThanOrEqual(est[2]);

    const contaminated = Array.from({ length: 500 }, (_, i) => (i === 499 ? 999_999_999 : 10 + (i % 90))).sort(
      (a, b) => a - b
    );
    const dpEst = estimateJointExpQuantilesWithDpBounds(
      contaminated,
      [0.0, 0.25, 0.5, 0.75, 1.0],
      false,
      5,
      0.1,
      createCyclicEntropySource(GOLDEN_VECTOR_BYTES)
    );
    expect(dpEst).toHaveLength(5);
    expect(dpEst[4]).toBeLessThan(1000);
    for (let i = 1; i < dpEst.length; i++) {
      expect(dpEst[i]).toBeGreaterThanOrEqual(dpEst[i - 1]);
    }

    const tinyBounds = estimateBoundsDp([1, 2], true, 5, 0.05, createCyclicEntropySource(GOLDEN_VECTOR_BYTES));
    expect(tinyBounds[0]).toBeLessThanOrEqual(tinyBounds[1]);

    expect(estimateJointExpQuantiles(uniform, [], 0, 100, 0.1, rng)).toEqual([]);
    expect(estimateJointExpQuantiles(uniform, [0.5], 5, 5, 0.1, rng)).toEqual([5]);
    expect(() => estimateJointExpQuantiles(uniform, [0.5, 0.2], 0, 100, 0.1, rng)).toThrow();
    expect(() => estimateJointExpQuantiles(uniform, [1.2], 0, 100, 0.1, rng)).toThrow();
    expect(() => estimateJointExpQuantiles(uniform, [0.5], 0, 100, 0, rng)).toThrow();
    expect(() => estimateJointExpQuantiles(uniform, [0.5], Number.NaN, 100, 0.1, rng)).toThrow();
    expect(() => estimateJointExpQuantilesWithDpBounds(uniform, [0.5], false, 5, 0, rng)).toThrow();
    expect(() => estimateBoundsDp(uniform, false, 5, 0, rng)).toThrow();
  });
});
