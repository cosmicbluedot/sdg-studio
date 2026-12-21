#!/usr/bin/env bash
set -euo pipefail

# Executable documentation verification script.
# Ensures documented CLI commands and every committed example project validate
# cleanly and generate reproducible output using the built sdg-cli.jar.

CLI_JAR="${1:-sdg-cli/target/sdg-cli.jar}"
if [[ ! -f "$CLI_JAR" ]]; then
  echo "ERROR: CLI jar not found at $CLI_JAR (run mvn package first)" >&2
  exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

echo "=== 1. Verify CLI help & doctor ==="
java -jar "$CLI_JAR" --help >/dev/null
java -jar "$CLI_JAR" doctor --json > "$TMP_DIR/doctor.json"
grep -q '"javaVersion"' "$TMP_DIR/doctor.json"

echo "=== 2. Validate every committed example project (--strict) ==="
EXAMPLES=(
  "examples/ecommerce-postgres"
  "examples/enterprise-invariants"
  "examples/banking-db2-zos"
  "examples/orders-sqlserver"
)
for dir in "${EXAMPLES[@]}"; do
  echo "  -> validating $dir"
  java -jar "$CLI_JAR" validate --strict \
    -p "$dir/sdg-project.yaml" \
    -d "$dir/schema.sql" \
    --json > "$TMP_DIR/validate-$(basename "$dir").json"
done

echo "=== 3. Verify plan --json and deterministic SQL generation on ecommerce-postgres ==="
java -jar "$CLI_JAR" plan \
  -p examples/ecommerce-postgres/sdg-project.yaml \
  -d examples/ecommerce-postgres/schema.sql \
  --json > "$TMP_DIR/plan.json"
grep -q '"insertOrder"' "$TMP_DIR/plan.json"
grep -q '"deleteOrder"' "$TMP_DIR/plan.json"

java -jar "$CLI_JAR" generate \
  -p examples/ecommerce-postgres/sdg-project.yaml \
  -d examples/ecommerce-postgres/schema.sql \
  -f SQL,CSV \
  --seed 2026 \
  -o "$TMP_DIR/run1" \
  --report-md "$TMP_DIR/report.md" >/dev/null

java -jar "$CLI_JAR" generate \
  -p examples/ecommerce-postgres/sdg-project.yaml \
  -d examples/ecommerce-postgres/schema.sql \
  -f SQL,CSV \
  --seed 2026 \
  -o "$TMP_DIR/run2" >/dev/null

diff -u "$TMP_DIR/run1/sql/seed.sql" "$TMP_DIR/run2/sql/seed.sql"
test -s "$TMP_DIR/report.md"

echo "=== 4. Verify SQL Server example generates valid N'...' Unicode SQL ==="
java -jar "$CLI_JAR" generate \
  -p examples/orders-sqlserver/sdg-project.yaml \
  -d examples/orders-sqlserver/schema.sql \
  -f SQL \
  --seed 2026 \
  -o "$TMP_DIR/mssql" >/dev/null
grep -q "BEGIN TRANSACTION;" "$TMP_DIR/mssql/sql/seed.sql"
grep -q "N'" "$TMP_DIR/mssql/sql/seed.sql"

echo "=== 5. Verify no broken local doc links in README.md ==="
if command -v python3 >/dev/null 2>&1; then
python3 - <<'PY'
import os, re, sys
with open("README.md", encoding="utf-8") as f:
    text = f.read()
missing = []
for m in re.finditer(r'\]\((?!https?://|mailto:|#)([^)#]+)', text):
    rel = m.group(1).strip()
    if rel and not os.path.exists(rel):
        missing.append(rel)
if missing:
    print("Broken README.md links:", missing, file=sys.stderr)
    sys.exit(1)
print("All README.md relative links verified.")
PY
fi

echo "All executable documentation checks PASSED."
