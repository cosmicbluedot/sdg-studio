#!/usr/bin/env bash
set -euo pipefail

# Reproducible multi-scale SDG Studio benchmark runner.
# Runs via the containerized sdg-cli image (zero host Java/Maven required).
#
# Usage:
#   ./benchmarks/run-scale-benchmark.sh
#   ./benchmarks/run-scale-benchmark.sh --with-postgres

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUNTIME="${CONTAINER_RUNTIME:-$(command -v podman || command -v docker)}"
OUT_MD="${ROOT_DIR}/docs/BENCHMARKS.md"

echo "[sdg-bench] Building CLI container image (sdg-cli:bench)..."
"$RUNTIME" build --target cli -t sdg-cli:bench -f "${ROOT_DIR}/Containerfile" "${ROOT_DIR}"

ARGS=(
  benchmark
  --rows "100000,500000"
  --formats "IN_MEMORY,CSV,SQL,NDJSON,PARQUET"
  --warmup 1
  --iterations 3
  --fpe-ops 200000
  --markdown /app/output/BENCHMARKS.md
)

EXTRA_RUN_FLAGS=()
if [[ "${1:-}" == "--with-postgres" ]]; then
  NETWORK_NAME="${SDG_COMPOSE_NETWORK:-sdg-synthetic_data_generator_default}"
  EXTRA_RUN_FLAGS+=(--network "$NETWORK_NAME")
  ARGS+=(
    --jdbc-url "jdbc:postgresql://sdg-postgres:5432/sdg_demo"
    --user "sdg"
    --password "sdg_dev_password"
    --jdbc-rows 100000
  )
fi

mkdir -p "${ROOT_DIR}/output"
echo "[sdg-bench] Running reproducible benchmark suite..."
"$RUNTIME" run --rm "${EXTRA_RUN_FLAGS[@]}" \
  -v "${ROOT_DIR}/output:/app/output:Z" \
  sdg-cli:bench "${ARGS[@]}"

cp "${ROOT_DIR}/output/BENCHMARKS.md" "${OUT_MD}"
echo "[sdg-bench] Updated ${OUT_MD}"
