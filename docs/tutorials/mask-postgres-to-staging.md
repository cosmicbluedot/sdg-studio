# Mask a Production PostgreSQL Database into Staging in 10 Minutes

This tutorial walks through copying a referentially consistent slice of a PostgreSQL production database into an isolated staging database while deterministically masking all PII with NIST SP 800-38G FF1 format-preserving encryption and synthetic generators — without writing production credentials into configuration files.

## Prerequisites

- SDG CLI (`sdg-cli.jar` or `ghcr.io/cosmicbluedot/sdg-cli:v0.11.0`)
- Read-only JDBC credentials for the source (production/replica) PostgreSQL database
- Write JDBC credentials for the target (staging) PostgreSQL database with target tables already provisioned

## Step 1: Export credentials via allowlisted environment variables

Never put database passwords in YAML files or shell history. SDG's `SecretReferenceResolver` resolves `env:SDG_*` references at runtime:

```bash
export SDG_SRC_DB_PASSWORD='readonly-replica-password'
export SDG_DST_DB_PASSWORD='staging-writer-password'
```

## Step 2: Inspect the source schema and auto-detect PII candidates

```bash
java -jar sdg-cli.jar inspect \
  --jdbc-url "jdbc:postgresql://prod-replica.internal:5432/orders?sslmode=require" \
  --user sdg_ro \
  --password "env:SDG_SRC_DB_PASSWORD" \
  --schema shop \
  --json > shop-schema.json
```

## Step 3: Write a Copy & Mask policy (`copy-mask-staging.yaml`)

Configure:
- **Referential subsetting** (`subsetRootTable: shop.customers`, `subsetLimit: 5000`) so child tables (`orders`, `order_items`) automatically carry only rows tied to the selected customers.
- **Deterministic NIST SP 800-38G FF1** on keys/identifiers (SSN, account numbers, payment tokens) so joins remain intact across tables and repeated refreshes.
- **Faker/redaction masking** on free-text PII (`email`, `full_name`, `phone`).

```yaml
sourceUrl: "jdbc:postgresql://prod-replica.internal:5432/orders?sslmode=require"
sourceUser: "sdg_ro"
sourcePassword: "env:SDG_SRC_DB_PASSWORD"
targetUrl: "jdbc:postgresql://staging-db.internal:5432/orders_staging?sslmode=require"
targetUser: "sdg_writer"
targetPassword: "env:SDG_DST_DB_PASSWORD"
schemas:
  - shop
seed: 20260401
loadMode: CLEAN_AND_LOAD
bulkMode: AUTO
subsetRootTable: "shop.customers"
subsetLimit: 5000
columnPolicies:
  shop.customers:
    email:
      strategy: FAKER
      fakerProvider: "internet.emailAddress"
    full_name:
      strategy: FAKER
      fakerProvider: "name.fullName"
    ssn:
      strategy: FPE
      fpeAlgorithm: FF1
      preserveSuffix: 4
```

## Step 4: Dry-run, execute, and verify

Run with `--dry-run` first to inspect the exact table execution DAG, row counts, and masking plan without touching staging:

```bash
java -jar sdg-cli.jar copy-mask \
  --config copy-mask-staging.yaml \
  --dry-run \
  --json
```

Execute the live masked transfer using PostgreSQL `COPY` streaming (`--bulk-mode AUTO`):

```bash
java -jar sdg-cli.jar copy-mask \
  --config copy-mask-staging.yaml \
  --report-md staging-mask-report.md \
  --report-json staging-mask-report.json
```

Review `staging-mask-report.md` to confirm:
1. Every target table satisfied all PK, FK, `UNIQUE`, and `CHECK` constraints.
2. Zero unmasked PII columns were copied outside the approved policy.
3. A rollback manifest was written so you can cleanly undo the load with `sdg rollback` if needed.
