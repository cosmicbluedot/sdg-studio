# Add a Deterministic Schema & Data Quality Gate in GitHub Actions

Use SDG Studio's composite GitHub Action to catch broken DDL changes, invalid column rules, and schema drift on every pull request — and generate deterministic SQL/CSV/Parquet test fixtures automatically.

## What this workflow verifies on every PR

1. **`sdg validate --strict`**: Fails the PR if any column rule, SpEL expression, foreign-key distribution, or business invariant conflicts with the latest `schema.sql`.
2. **`sdg generate`**: Produces deterministic SQL and CSV fixtures using a pinned seed (`--seed 2026`) and emits a Markdown Quality Report into the GitHub Actions job summary.
3. **Optional live database load check**: Loads the generated `seed.sql` into a PostgreSQL service container to prove 100% of `PK`, `FK`, `UNIQUE`, and `CHECK` constraints pass on the real database engine.

## Workflow example (`.github/workflows/sdg-data-gate.yml`)

```yaml
name: SDG Schema & Seed Gate

on:
  pull_request:
    paths:
      - "db/schema.sql"
      - "db/sdg-project.yaml"

permissions:
  contents: read

jobs:
  validate-and-seed:
    runs-on: ubuntu-latest
    services:
      postgres:
        image: postgres:17-alpine
        env:
          POSTGRES_DB: ci_test
          POSTGRES_USER: ci
          POSTGRES_PASSWORD: ci_password
        ports:
          - 5432:5432
        options: >-
          --health-cmd pg_isready
          --health-interval 5s
          --health-timeout 3s
          --health-retries 10

    steps:
      - uses: actions/checkout@v4

      - name: Validate SDG project against latest DDL
        uses: cosmicbluedot/sdg-studio@v0.10.0
        with:
          command: validate
          project: db/sdg-project.yaml
          ddl: db/schema.sql
          strict: "true"

      - name: Generate deterministic SQL seed fixture
        uses: cosmicbluedot/sdg-studio@v0.10.0
        with:
          command: generate
          project: db/sdg-project.yaml
          ddl: db/schema.sql
          formats: SQL
          seed: "2026"
          output-dir: out/seed
          report-md: out/quality-report.md

      - name: Load generated schema & seed into PostgreSQL 17
        env:
          PGPASSWORD: ci_password
        run: |
          psql -h 127.0.0.1 -U ci -d ci_test -v ON_ERROR_STOP=1 -f db/schema.sql
          psql -h 127.0.0.1 -U ci -d ci_test -v ON_ERROR_STOP=1 -f out/seed/sql/seed.sql

      - name: Publish Quality Report to Job Summary
        run: cat out/quality-report.md >> "$GITHUB_STEP_SUMMARY"
```

## Security notes for CI usage

- Pin the GitHub Action by release tag or full 40-character commit SHA.
- Use `env:SDG_*` secret references for any live database connection rather than passing passwords on the CLI.
- All SDG Action inputs are passed through environment variables and validated against an allowlisted command table (`validate`, `plan`, `diff`, `doctor`, `generate`, `inspect`, `copy-mask`, `rollback`, `benchmark`).
