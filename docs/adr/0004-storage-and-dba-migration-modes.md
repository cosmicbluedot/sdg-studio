# ADR-0004: Dual Metadata Storage and DBA-Governed Migration Modes

- **Status:** Accepted
- **Date:** 2026-12-20

## Context
Solo engineers evaluating SDG Studio locally want zero database setup, while regulated enterprises run multi-replica Kubernetes deployments where DBAs prohibit application pods from executing DDL (`CREATE TABLE` / `ALTER TABLE`) at runtime.

## Decision
Decouple storage (`SDG_STORAGE_MODE=filesystem|database|auto`), metadata DDL governance (`SDG_META_DB_MIGRATION_MODE=auto|validate|none`), and run artifact storage (`SDG_ARTIFACTS_BACKEND=filesystem|s3`). In `validate` mode, `sdg-server` executes **zero DDL** and verifies all 16 required metadata tables (`001`–`007`, including `sdg_webhook_deliveries`) via lightweight `SELECT 1 FROM <table> WHERE 1 = 0` checks, paired with offline Liquibase SQL export (`MetaSchemaDdlExporter`) for DBA change tickets.

## Consequences
- **Pros:** Same container image supports solo laptops, shared Compose stacks, and strict bank/healthcare Kubernetes clusters with DML-only database service accounts.
- **Cons:** Two storage backends (`Filesystem*Store` and `Jdbc*Store`) must remain behaviorally identical, verified by parity test suites and real-PostgreSQL integration tests.
