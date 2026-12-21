# SDG Studio Documentation

**SDG Studio** is an open-source (Apache 2.0), container-first synthetic data generator, Copy & Mask engine, and test-data vending platform for enterprise relational databases — built on Java 25, Spring Boot 4, and React 19 / TypeScript.

## Where to Start

- **[User Guide](USER_GUIDE.md)** — Complete walkthrough of the Web UI, 15 column generators, 12 cross-table business rules, zero-PII statistical profiler, Copy & Mask, data vending, webhooks, and CLI.
- **[Tutorials](tutorials/README.md)** — Step-by-step guides:
  - [Mask a Production PostgreSQL Database into Staging in 10 Minutes](tutorials/mask-postgres-to-staging.md)
  - [Generate 10 Million Rows for Load Testing Within a 512 MB Heap](tutorials/generate-10m-rows-load-test.md)
  - [Add a Deterministic Schema & Data Quality Gate in GitHub Actions](tutorials/ci-schema-gate-github-action.md)
- **[Setup & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md)** — Runtime modes, OIDC SSO, OpenTelemetry tracing, secret references, S3 storage, and Kubernetes Helm deployment.
- **[Benchmarks](BENCHMARKS.md)** — Reproducible throughput harness and results.
- **[Threat Model (STRIDE)](THREAT_MODEL.md)** — Security boundaries, trust model, and mitigations.
- **[Architecture Decision Records](adr/0001-format-preserving-cipher.md)** — Key design trade-offs (FF1 FPE, durable webhook outbox, secure defaults, storage modes).
