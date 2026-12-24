#!/usr/bin/env bash
set -euo pipefail

# Reproducible Enterprise Chaos Benchmark runner for SDG Studio.
# Exercises up to 3,000+ tables across 12 schemas, 100+ instances of all 20 business rule types,
# cyclic/diamond/composite/self-ref/polymorphic topologies, 700+ streaming invariants, and
# multi-million-row streaming generation inside a strict JVM heap cap.
#
# Runs via the containerized sdg-cli image (zero host Java/Maven required).
# Compatible with macOS Bash 3.2+ and Linux Bash 4/5.
#
# Usage:
#   ./benchmarks/run-enterprise-chaos-benchmark.sh
#   ./benchmarks/run-enterprise-chaos-benchmark.sh --tables 3000 --rules-per-type 100 --rows 5000000 --heap 512m
#   ./benchmarks/run-enterprise-chaos-benchmark.sh --tables 300 --rules-per-type 20 --rows 300000 --formats IN_MEMORY,CSV,SQL,NDJSON,PARQUET
#   ./benchmarks/run-enterprise-chaos-benchmark.sh --tables 150 --rules-per-type 10 --rows 150000 --with-postgres

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUNTIME="${CONTAINER_RUNTIME:-$(command -v podman || command -v docker)}"

TABLES=3000
RULES_PER_TYPE=100
ROWS=5000000
FORMATS="IN_MEMORY,CSV"
DIALECT="POSTGRESQL"
HEAP="1g"
SEED=20260401
WITH_POSTGRES=false
SKIP_BUILD=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --tables) TABLES="$2"; shift 2 ;;
    --rules-per-type) RULES_PER_TYPE="$2"; shift 2 ;;
    --rows) ROWS="$2"; shift 2 ;;
    --formats) FORMATS="$2"; shift 2 ;;
    --dialect) DIALECT="$2"; shift 2 ;;
    --heap) HEAP="$2"; shift 2 ;;
    --seed) SEED="$2"; shift 2 ;;
    --with-postgres) WITH_POSTGRES=true; shift ;;
    --skip-build) SKIP_BUILD=true; shift ;;
    -h|--help)
      sed -n '3,16p' "$0"
      exit 0
      ;;
    *)
      echo "[sdg-chaos] Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

if [[ "$SKIP_BUILD" != "true" ]]; then
  echo "[sdg-chaos] Building CLI container image (sdg-cli:bench)..."
  "$RUNTIME" build --target cli -t sdg-cli:bench -f "${ROOT_DIR}/Containerfile" "${ROOT_DIR}"
fi

ARGS=(
  benchmark
  --profile enterprise
  --tables "$TABLES"
  --rules-per-type "$RULES_PER_TYPE"
  --rows "$ROWS"
  --formats "$FORMATS"
  --dialect "$DIALECT"
  --seed "$SEED"
  --markdown /app/output/ENTERPRISE_CHAOS_BENCHMARK.md
)

EXTRA_RUN_FLAGS=(-e "JAVA_TOOL_OPTIONS=-Xmx${HEAP}")
if [[ "$WITH_POSTGRES" == "true" ]]; then
  NETWORK_NAME="${SDG_COMPOSE_NETWORK:-sdg-synthetic_data_generator_default}"
  PG_DB="${SDG_CHAOS_DB:-sdg_chaos_bench}"
  PG_USER="${SDG_CHAOS_USER:-sdg}"
  PG_PASS="${SDG_CHAOS_PASSWORD:-sdg_dev_password}"
  EXTRA_RUN_FLAGS+=(--network "$NETWORK_NAME" -e "SDG_CHAOS_PASSWORD=${PG_PASS}")
  ARGS+=(
    --jdbc-url "jdbc:postgresql://sdg-postgres:5432/${PG_DB}"
    --user "$PG_USER"
    --password-env "SDG_CHAOS_PASSWORD"
  )
fi

mkdir -p "${ROOT_DIR}/output"
echo "[sdg-chaos] Running Enterprise Chaos Benchmark (${TABLES} tables, ${RULES_PER_TYPE} rules/type, target ${ROWS} rows, -Xmx${HEAP})..."
"$RUNTIME" run --rm "${EXTRA_RUN_FLAGS[@]}" \
  -v "${ROOT_DIR}/output:/app/output:Z" \
  sdg-cli:bench "${ARGS[@]}"

echo "[sdg-chaos] Report written to ${ROOT_DIR}/output/ENTERPRISE_CHAOS_BENCHMARK.md"
