import { type EntropySource, sampleDiscreteGaussianForRho, webCryptoEntropySource } from './browserCks20';

const BOUNDS_BUDGET_SHARE = 0.35;
const FALSE_POSITIVE_ALPHA = 0.001;
const UNIT_DOUBLE_SCALE = 2 ** -53;

function buildSignedBinEdges(): number[] {
  const maxExp = 34;
  const edges: number[] = [];
  for (let e = maxExp; e >= 0; e--) {
    edges.push(-(2 ** e));
  }
  edges.push(-0.0625);
  edges.push(0.0625);
  for (let e = 0; e <= maxExp; e++) {
    edges.push(2 ** e);
  }
  return edges;
}

function buildNonNegativeBinEdges(): number[] {
  const maxExp = 20;
  const edges: number[] = [0.0];
  for (let e = 0; e <= maxExp; e++) {
    edges.push(2 ** e);
  }
  return edges;
}

const SIGNED_BIN_EDGES = buildSignedBinEdges();
const SIGNED_ZERO_BIN_IDX = Math.max(
  0,
  SIGNED_BIN_EDGES.findIndex(
    (_, i) => i < SIGNED_BIN_EDGES.length - 1 && SIGNED_BIN_EDGES[i] <= 0 && SIGNED_BIN_EDGES[i + 1] >= 0
  )
);
const NON_NEGATIVE_BIN_EDGES = buildNonNegativeBinEdges();

function clampNum(v: number, lo: number, hi: number): number {
  return Math.min(hi, Math.max(lo, v));
}

function nextUnitDouble(entropy: EntropySource): number {
  const buf = new Uint8Array(8);
  entropy(buf);
  let v = 0n;
  for (let i = 0; i < 8; i++) {
    v = (v << 8n) | BigInt(buf[i]);
  }
  return Number(v >> 11n) * UNIT_DOUBLE_SCALE;
}

function sampleStandardGumbel(entropy: EntropySource): number {
  const u = clampNum(nextUnitDouble(entropy), 1e-15, 1.0 - 1e-15);
  return -Math.log(-Math.log(u));
}

function findBin(edges: number[], v: number): number {
  const bins = edges.length - 1;
  if (v <= edges[0]) return 0;
  if (v >= edges[bins]) return bins - 1;
  let lo = 0;
  let hi = bins - 1;
  while (lo < hi) {
    const mid = (lo + hi + 1) >>> 1;
    if (edges[mid] <= v) {
      lo = mid;
    } else {
      hi = mid - 1;
    }
  }
  return lo;
}

function upperBound(arr: number[], from: number, to: number, key: number): number {
  let lo = from;
  let hi = to;
  while (lo < hi) {
    const mid = (lo + hi) >>> 1;
    if (arr[mid] <= key) {
      lo = mid + 1;
    } else {
      hi = mid;
    }
  }
  return lo;
}

function treeDepth(m: number): number {
  let d = 0;
  let rem = m;
  while (rem > 0) {
    d++;
    rem >>>= 1;
  }
  return d;
}

function sampleSingleQuantile(
  clamped: number[],
  startIdx: number,
  endIdx: number,
  subLo: number,
  subHi: number,
  localQ: number,
  beta: number,
  entropy: EntropySource
): number {
  if (subHi <= subLo) return subLo;
  const n = endIdx - startIdx;
  if (n === 0) {
    return subLo + nextUnitDouble(entropy) * (subHi - subLo);
  }
  const targetRank = localQ * n;
  let bestScore = Number.NEGATIVE_INFINITY;
  let bestA = subLo;
  let bestB = subHi;

  for (let i = 0; i <= n; i++) {
    const a = i === 0 ? subLo : clamped[startIdx + i - 1];
    const b = i === n ? subHi : clamped[startIdx + i];
    const width = b - a;
    if (width <= 0) continue;
    const logWeight = Math.log(width) - beta * Math.abs(i - targetRank);
    const score = logWeight + sampleStandardGumbel(entropy);
    if (score > bestScore) {
      bestScore = score;
      bestA = a;
      bestB = b;
    }
  }
  return bestA + nextUnitDouble(entropy) * (bestB - bestA);
}

function fillRecursive(
  clamped: number[],
  startIdx: number,
  endIdx: number,
  subLo: number,
  subHi: number,
  quantiles: readonly number[],
  qLo: number,
  qHi: number,
  qRangeLo: number,
  qRangeHi: number,
  beta: number,
  entropy: EntropySource,
  out: number[]
): void {
  if (qLo > qHi) return;
  const mid = (qLo + qHi) >>> 1;
  const qMid = quantiles[mid];
  const localQ = qRangeHi > qRangeLo ? clampNum((qMid - qRangeLo) / (qRangeHi - qRangeLo), 0.0, 1.0) : 0.5;
  const est = sampleSingleQuantile(clamped, startIdx, endIdx, subLo, subHi, localQ, beta, entropy);
  out[mid] = est;

  if (qLo < mid || mid < qHi) {
    const splitIdx = upperBound(clamped, startIdx, endIdx, est);
    if (qLo < mid) {
      fillRecursive(
        clamped,
        startIdx,
        splitIdx,
        subLo,
        est,
        quantiles,
        qLo,
        mid - 1,
        qRangeLo,
        qMid,
        beta,
        entropy,
        out
      );
    }
    if (mid < qHi) {
      fillRecursive(clamped, splitIdx, endIdx, est, subHi, quantiles, mid + 1, qHi, qMid, qRangeHi, beta, entropy, out);
    }
  }
}

/** O(m) Pool-Adjacent-Violators Algorithm (PAVA) for L2-optimal non-decreasing projection. */
export function isotonicNonDecreasing(y: readonly number[]): number[] {
  const n = y.length;
  if (n === 0) return [];
  const vals = new Array<number>(n);
  const weights = new Array<number>(n);
  let top = 0;
  for (const v of y) {
    vals[top] = v;
    weights[top] = 1;
    top++;
    while (top >= 2 && vals[top - 2] > vals[top - 1]) {
      const w = weights[top - 2] + weights[top - 1];
      vals[top - 2] = (vals[top - 2] * weights[top - 2] + vals[top - 1] * weights[top - 1]) / w;
      weights[top - 2] = w;
      top--;
    }
  }
  const out = new Array<number>(n);
  let idx = 0;
  for (let b = 0; b < top; b++) {
    for (let c = 0; c < weights[b]; c++) {
      out[idx++] = vals[b];
    }
  }
  return out;
}

export function estimateBoundsDp(
  values: readonly number[],
  nonNegativeDomain: boolean,
  kThreshold: number,
  rhoBounds: number,
  entropy: EntropySource = webCryptoEntropySource()
): [number, number] {
  if (!Number.isFinite(rhoBounds) || rhoBounds <= 0) {
    throw new Error('rhoBounds must be finite and > 0');
  }
  const edges = nonNegativeDomain ? NON_NEGATIVE_BIN_EDGES : SIGNED_BIN_EDGES;
  const bins = edges.length - 1;
  const counts = new Array<number>(bins).fill(0);
  for (const v of values) {
    if (Number.isFinite(v)) {
      counts[findBin(edges, v)]++;
    }
  }

  const sigma = Math.sqrt(1.0 / rhoBounds);
  const threshold = Math.max(Math.max(1, kThreshold), sigma * Math.sqrt(2.0 * Math.log(bins / FALSE_POSITIVE_ALPHA)));

  const noisy = new Array<number>(bins);
  let loIdx = -1;
  let hiIdx = -1;
  for (let b = 0; b < bins; b++) {
    const nVal = counts[b] + sampleDiscreteGaussianForRho(1.0, rhoBounds * 0.5, entropy);
    noisy[b] = nVal;
    if (nVal >= threshold) {
      if (loIdx < 0) loIdx = b;
      hiIdx = b;
    }
  }
  if (loIdx >= 0) {
    return [edges[loIdx], edges[hiIdx + 1]];
  }
  const anchorIdx = nonNegativeDomain ? 0 : SIGNED_ZERO_BIN_IDX;
  let bestIdx = anchorIdx;
  let bestScore = Number.NEGATIVE_INFINITY;
  for (let b = 0; b < bins; b++) {
    const score = noisy[b] - 0.5 * sigma * Math.abs(b - anchorIdx);
    if (score > bestScore) {
      bestScore = score;
      bestIdx = b;
    }
  }
  return [edges[bestIdx], edges[bestIdx + 1]];
}

export function estimateJointExpQuantiles(
  sortedValues: readonly number[],
  quantiles: readonly number[],
  lowerBound: number,
  upperBound: number,
  rhoBudget: number,
  entropy: EntropySource = webCryptoEntropySource()
): number[] {
  if (!Number.isFinite(lowerBound) || !Number.isFinite(upperBound)) {
    throw new Error('bounds must be finite');
  }
  if (!Number.isFinite(rhoBudget) || rhoBudget <= 0) {
    throw new Error('rhoBudget must be finite and > 0');
  }
  const m = quantiles.length;
  if (m === 0) return [];
  for (let i = 0; i < m; i++) {
    const q = quantiles[i];
    if (!Number.isFinite(q) || q < 0 || q > 1) {
      throw new Error('quantiles must be finite and in [0, 1]');
    }
    if (i > 0 && q < quantiles[i - 1]) {
      throw new Error('quantiles must be non-decreasing');
    }
  }

  const lo = Math.min(lowerBound, upperBound);
  const hi = Math.max(lowerBound, upperBound);
  if (hi <= lo) {
    return new Array<number>(m).fill(lo);
  }

  const clamped = sortedValues.map((v) => clampNum(v, lo, hi)).sort((a, b) => a - b);
  const depth = treeDepth(m);
  const rhoPerCall = rhoBudget / (2.0 * depth - 1.0);
  const beta = Math.sqrt(2.0 * rhoPerCall);

  const rawOut = new Array<number>(m);
  fillRecursive(clamped, 0, clamped.length, lo, hi, quantiles, 0, m - 1, 0.0, 1.0, beta, entropy, rawOut);
  return isotonicNonDecreasing(rawOut).map((v) => clampNum(v, lo, hi));
}

export function estimateJointExpQuantilesWithDpBounds(
  sortedValues: readonly number[],
  quantiles: readonly number[],
  nonNegativeDomain: boolean,
  kThreshold: number,
  rhoBudget: number,
  entropy: EntropySource = webCryptoEntropySource()
): number[] {
  if (!Number.isFinite(rhoBudget) || rhoBudget <= 0) {
    throw new Error('rhoBudget must be finite and > 0');
  }
  if (quantiles.length === 0) return [];
  const rhoBounds = rhoBudget * BOUNDS_BUDGET_SHARE;
  const rhoQuantiles = rhoBudget - rhoBounds;
  const [lo, hi] = estimateBoundsDp(sortedValues, nonNegativeDomain, kThreshold, rhoBounds, entropy);
  return estimateJointExpQuantiles(sortedValues, quantiles, lo, hi, rhoQuantiles, entropy);
}
