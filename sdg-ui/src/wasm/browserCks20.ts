import type { ZcdpReceipt } from '../types/privacyTypes';

export {
  estimateBoundsDp,
  estimateJointExpQuantiles,
  estimateJointExpQuantilesWithDpBounds,
  isotonicNonDecreasing,
} from './browserJointExp';

export type EntropySource = (dest: Uint8Array<ArrayBuffer>) => void;

const TWO = 2n;
const BIG_LONG_MAX = (1n << 63n) - 1n;
const BIG_LONG_MIN = -(1n << 63n);

export function webCryptoEntropySource(): EntropySource {
  return (dest: Uint8Array<ArrayBuffer>) => {
    if (typeof globalThis.crypto?.getRandomValues !== 'function') {
      throw new Error('WebCrypto crypto.getRandomValues is unavailable.');
    }
    globalThis.crypto.getRandomValues(dest);
  };
}

export function createCyclicEntropySource(seedBytes: Uint8Array): EntropySource {
  if (seedBytes.length === 0) {
    throw new Error('seedBytes must not be empty.');
  }
  const stream = new Uint8Array(seedBytes);
  let cursor = 0;
  return (dest: Uint8Array<ArrayBuffer>) => {
    for (let i = 0; i < dest.length; i++) {
      dest[i] = stream[cursor % stream.length];
      cursor++;
    }
  };
}

/** Deterministic SplitMix64 PRNG byte stream for tests and non-WebCrypto environments. */
export function createSeededEntropySource(seed: number | bigint): EntropySource {
  let state = BigInt.asUintN(64, BigInt(seed));
  return (dest: Uint8Array<ArrayBuffer>) => {
    let i = 0;
    while (i < dest.length) {
      state = BigInt.asUintN(64, state + 0x9e3779b97f4a7c15n);
      let z = state;
      z = BigInt.asUintN(64, (z ^ (z >> 30n)) * 0xbf58476d1ce4e5b9n);
      z = BigInt.asUintN(64, (z ^ (z >> 27n)) * 0x94d049bb133111ebn);
      z = BigInt.asUintN(64, z ^ (z >> 31n));
      for (let b = 0; b < 8 && i < dest.length; b++) {
        dest[i++] = Number((z >> BigInt(b * 8)) & 0xffn);
      }
    }
  };
}

function bigIntAbs(n: bigint): bigint {
  return n < 0n ? -n : n;
}

function bigIntGcd(a: bigint, b: bigint): bigint {
  let x = bigIntAbs(a);
  let y = bigIntAbs(b);
  while (y !== 0n) {
    const t = x % y;
    x = y;
    y = t;
  }
  return x;
}

function bigIntSqrt(n: bigint): bigint {
  if (n < 0n) {
    throw new Error('Square root of negative BigInt.');
  }
  if (n < 2n) return n;
  let x = n;
  let y = (x + 1n) >> 1n;
  while (y < x) {
    x = y;
    y = (x + n / x) >> 1n;
  }
  return x;
}

function bigIntBitLength(n: bigint): number {
  if (n <= 0n) return 0;
  return n.toString(2).length;
}

function clampToLongNumber(value: bigint): number {
  if (value > BIG_LONG_MAX) return Number(BIG_LONG_MAX);
  if (value < BIG_LONG_MIN) return Number(BIG_LONG_MIN);
  return Number(value);
}

/**
 * Converts a positive finite IEEE-754 double into its exact reduced dyadic rational {@code [num, den]}.
 */
export function toPositiveDyadicRational(value: number): [bigint, bigint] {
  if (!Number.isFinite(value) || value <= 0) {
    throw new Error('value must be finite and > 0');
  }
  const view = new DataView(new ArrayBuffer(8));
  view.setFloat64(0, value, false);
  const bits = view.getBigUint64(0, false);
  const rawExp = Number((bits >> 52n) & 0x7ffn);
  const mantissa = bits & 0x000f_ffff_ffff_ffffn;

  let sig: bigint;
  let shift: number;
  if (rawExp === 0) {
    sig = mantissa;
    shift = -1074;
  } else {
    sig = (1n << 52n) | mantissa;
    shift = rawExp - 1075;
  }
  while (sig !== 0n && (sig & 1n) === 0n) {
    sig >>= 1n;
    shift++;
  }
  if (shift >= 0) {
    return [sig << BigInt(shift), 1n];
  }
  return [sig, 1n << BigInt(-shift)];
}

/** Unbiased uniform integer in {@code [0, bound)} via masked rejection sampling. */
export function uniformBigInteger(bound: bigint, entropy: EntropySource): bigint {
  if (bound <= 1n) {
    return 0n;
  }
  const bits = bigIntBitLength(bound - 1n);
  const byteLen = (bits + 7) >>> 3;
  const excessBits = (byteLen << 3) - bits;
  const topMask = 0xff >>> excessBits;
  const buf = new Uint8Array(byteLen);
  while (true) {
    entropy(buf);
    buf[0] = buf[0] & topMask;
    let candidate = 0n;
    for (let i = 0; i < buf.length; i++) {
      candidate = (candidate << 8n) | BigInt(buf[i]);
    }
    if (candidate < bound) {
      return candidate;
    }
  }
}

function nextBit(entropy: EntropySource): boolean {
  const b = new Uint8Array(1);
  entropy(b);
  return (b[0] & 1) !== 0;
}

function sampleBernoulli(num: bigint, den: bigint, entropy: EntropySource): boolean {
  if (num <= 0n) return false;
  if (num >= den) return true;
  return uniformBigInteger(den, entropy) < num;
}

function sampleBernoulliExpUnit(num: bigint, den: bigint, entropy: EntropySource): boolean {
  if (num === 0n) return true;
  let k = 1n;
  while (sampleBernoulli(num, den * k, entropy)) {
    k += 1n;
  }
  return (k & 1n) === 1n;
}

function sampleBernoulliExpOne(entropy: EntropySource): boolean {
  let k = 1;
  while (sampleBernoulli(1n, BigInt(k), entropy)) {
    k++;
  }
  return (k & 1) === 1;
}

/**
 * Exact CKS20 Algorithm 1: returns {@code true} with exact probability {@code exp(-num / den)}
 * for non-negative rational {@code num / den}.
 */
export function sampleBernoulliExp(num: bigint, den: bigint, entropy: EntropySource): boolean {
  if (num < 0n || den <= 0n) {
    throw new Error('num must be >= 0 and den must be > 0');
  }
  if (num === 0n) return true;
  if (num <= den) {
    return sampleBernoulliExpUnit(num, den, entropy);
  }
  const whole = num / den;
  const rem = num % den;
  for (let i = 0n; i < whole; i += 1n) {
    if (!sampleBernoulliExpOne(entropy)) {
      return false;
    }
  }
  return rem === 0n || sampleBernoulliExpUnit(rem, den, entropy);
}

/** Exact CKS20 Algorithm 2: samples {@code Y ~ Lap_Z(t)} for positive integer scale {@code t >= 1}. */
export function sampleDiscreteLaplace(t: bigint, entropy: EntropySource): bigint {
  if (t <= 0n) {
    throw new Error('t must be > 0');
  }
  while (true) {
    const u = uniformBigInteger(t, entropy);
    if (!sampleBernoulliExpUnit(u, t, entropy)) {
      continue;
    }
    let v = 0n;
    while (sampleBernoulliExpOne(entropy)) {
      v += 1n;
    }
    const x = u + t * v;
    const negative = nextBit(entropy);
    if (negative && x === 0n) {
      continue;
    }
    return negative ? -x : x;
  }
}

/** Exact CKS20 Algorithm 3: samples {@code X ~ N_Z(0, sigmaSqNum / sigmaSqDen)}. */
export function sampleDiscreteGaussianBigInt(
  sigmaSqNum: bigint,
  sigmaSqDen: bigint,
  entropy: EntropySource = webCryptoEntropySource()
): bigint {
  if (sigmaSqNum <= 0n || sigmaSqDen <= 0n) {
    throw new Error('sigma^2 rational numerator and denominator must be > 0');
  }
  const gcd = bigIntGcd(sigmaSqNum, sigmaSqDen);
  const sNum = sigmaSqNum / gcd;
  const sDen = sigmaSqDen / gcd;

  const t = bigIntSqrt(sNum / sDen) + 1n;
  const tTimesSDen = t * sDen;
  const acceptDen = TWO * sNum * sDen * t * t;

  while (true) {
    const y = sampleDiscreteLaplace(t, entropy);
    const absY = bigIntAbs(y);
    const diff = absY * tTimesSDen - sNum;
    const acceptNum = diff * diff;
    if (sampleBernoulliExp(acceptNum, acceptDen, entropy)) {
      return y;
    }
  }
}

export function sampleDiscreteGaussian(sigma: number, entropy: EntropySource = webCryptoEntropySource()): number {
  if (!Number.isFinite(sigma) || sigma < 0) {
    throw new Error('sigma must be finite and >= 0');
  }
  if (sigma === 0) return 0;
  const [num, den] = toPositiveDyadicRational(sigma);
  return clampToLongNumber(sampleDiscreteGaussianBigInt(num * num, den * den, entropy));
}

export function sampleDiscreteGaussianForRho(
  sensitivity: number,
  rho: number,
  entropy: EntropySource = webCryptoEntropySource()
): number {
  if (!Number.isFinite(sensitivity) || sensitivity < 0) {
    throw new Error('sensitivity must be finite and >= 0');
  }
  if (!Number.isFinite(rho) || rho <= 0) {
    throw new Error('rho must be finite and > 0');
  }
  if (sensitivity === 0) return 0;
  const [sNum, sDen] = toPositiveDyadicRational(sensitivity);
  const [rNum, rDen] = toPositiveDyadicRational(rho);
  const num = sNum * sNum * rDen;
  const den = TWO * sDen * sDen * rNum;
  const gcd = bigIntGcd(num, den);
  return clampToLongNumber(sampleDiscreteGaussianBigInt(num / gcd, den / gcd, entropy));
}

// -----------------------------------------------------------------------------
// ZcdpBudgetLedger (Bun & Steinke, 2016)
// -----------------------------------------------------------------------------

export class ZcdpBudgetLedger {
  static readonly DEFAULT_DELTA = 1e-6;
  static readonly BUDGET_TOLERANCE = 1e-12;
  static readonly DEFAULT_MECHANISM = 'CKS20_DISCRETE_GAUSSIAN+JOINT_EXP_QUANTILES';

  readonly rhoTotal: number;
  readonly delta: number;
  readonly mechanism: string;
  private spent = 0;
  private queries = 0;

  private constructor(rhoTotal: number, delta: number, mechanism: string) {
    if (!Number.isFinite(rhoTotal) || rhoTotal <= 0) {
      throw new Error('rhoTotal must be finite and > 0');
    }
    if (!Number.isFinite(delta) || delta <= 0 || delta >= 1) {
      throw new Error('delta must be finite and in (0, 1)');
    }
    this.rhoTotal = rhoTotal;
    this.delta = delta;
    this.mechanism = mechanism.trim() ? mechanism : ZcdpBudgetLedger.DEFAULT_MECHANISM;
  }

  static fromEpsilon(targetEpsilon: number): ZcdpBudgetLedger {
    return ZcdpBudgetLedger.fromEpsilonDelta(targetEpsilon, ZcdpBudgetLedger.DEFAULT_DELTA);
  }

  static fromEpsilonDelta(targetEpsilon: number, delta: number): ZcdpBudgetLedger {
    return new ZcdpBudgetLedger(
      ZcdpBudgetLedger.rhoFromEpsilonDelta(targetEpsilon, delta),
      delta,
      ZcdpBudgetLedger.DEFAULT_MECHANISM
    );
  }

  static ofRho(
    rhoTotal: number,
    delta = ZcdpBudgetLedger.DEFAULT_DELTA,
    mechanism = ZcdpBudgetLedger.DEFAULT_MECHANISM
  ): ZcdpBudgetLedger {
    return new ZcdpBudgetLedger(rhoTotal, delta, mechanism);
  }

  static rhoFromEpsilonDelta(epsilon: number, delta: number): number {
    if (!Number.isFinite(epsilon) || epsilon <= 0) {
      throw new Error('epsilon must be finite and > 0');
    }
    if (!Number.isFinite(delta) || delta <= 0 || delta >= 1) {
      throw new Error('delta must be finite and in (0, 1)');
    }
    const logInvDelta = Math.log(1.0 / delta);
    const rootDiff = Math.sqrt(epsilon + logInvDelta) - Math.sqrt(logInvDelta);
    return rootDiff * rootDiff;
  }

  static epsilonFromRhoDelta(rho: number, delta: number): number {
    if (!Number.isFinite(rho) || rho < 0) {
      throw new Error('rho must be finite and >= 0');
    }
    if (!Number.isFinite(delta) || delta <= 0 || delta >= 1) {
      throw new Error('delta must be finite and in (0, 1)');
    }
    if (rho === 0) return 0;
    return rho + 2.0 * Math.sqrt(rho * Math.log(1.0 / delta));
  }

  allocate(rhoWeight: number): number {
    if (!Number.isFinite(rhoWeight) || rhoWeight <= 0) {
      throw new Error('rhoWeight must be finite and > 0');
    }
    return this.spend(`alloc#${this.queries + 1}`, this.rhoTotal * rhoWeight);
  }

  spend(label: string, rho: number): number {
    if (!label || !label.trim()) {
      throw new Error('label must not be blank');
    }
    if (!Number.isFinite(rho) || rho <= 0) {
      throw new Error('rho must be finite and > 0');
    }
    const next = this.spent + rho;
    if (next > this.rhoTotal + ZcdpBudgetLedger.BUDGET_TOLERANCE) {
      throw new Error(
        `zCDP budget exceeded on query '${label}': attempted ${this.spent} + ${rho} = ${next} > rhoTotal ${this.rhoTotal}`
      );
    }
    this.spent = next;
    this.queries++;
    return rho;
  }

  get rhoSpent(): number {
    return this.spent;
  }

  get remaining(): number {
    return Math.max(0, this.rhoTotal - this.spent);
  }

  get queryCount(): number {
    return this.queries;
  }

  receipt(): ZcdpReceipt {
    const cappedSpent = Math.min(this.spent, this.rhoTotal);
    return {
      rhoTotal: this.rhoTotal,
      rhoSpent: cappedSpent,
      delta: this.delta,
      effectiveEpsilon: ZcdpBudgetLedger.epsilonFromRhoDelta(cappedSpent, this.delta),
      queryCount: this.queries,
      mechanism: this.mechanism,
    };
  }
}
