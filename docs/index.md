# SDG Studio Documentation

**SDG Studio** (`v0.5.0`, Apache License 2.0) is an open-source, container-first synthetic data generator, Copy & Mask engine, and test-data vending platform for enterprise relational databases — built on **Java 25**, **Spring Boot 4**, and **React 19 / TypeScript**.

## Where to Start

- **[User Guide](USER_GUIDE.md)** — Complete field-by-field walkthrough of the Web UI, 15 column generators, 12 cross-table business rules, live 25-row preview, SQL view-driven synthesis, target DDL provisioning, zero-PII statistical profiler, Copy & Mask with NIST SP 800-38G FF1, data vending, durable webhooks, and CLI.
- **[Tutorials](tutorials/README.md)** — Step-by-step guides:
  - [Mask a Production PostgreSQL Database into Staging in 10 Minutes](tutorials/mask-postgres-to-staging.md)
  - [Generate 10 Million Rows for Load Testing Within a 512 MB Heap](tutorials/generate-10m-rows-load-test.md)
  - [Add a Deterministic Schema & Data Quality Gate in GitHub Actions](tutorials/ci-schema-gate-github-action.md)
- **[Setup & Operations Guide](SETUP_AND_OPERATIONS_GUIDE.md)** — Runtime modes, OIDC SSO, OpenTelemetry tracing, 18-panel Grafana dashboard, secret references, S3 storage, Cosign verification, and Kubernetes Helm deployment.
- **[Benchmarks](BENCHMARKS.md)** — Reproducible throughput harness (`sdg benchmark`), 10K-table / 100M-row `-Xmx512m` bounded-heap proofs, horizontal sharding numbers, and JMH hot-path micro-benchmarks.
- **[Threat Model (STRIDE)](THREAT_MODEL.md)** · **[Security Policy](https://github.com/cosmicbluedot/sdg-studio/blob/main/SECURITY.md)** · **[Changelog](https://github.com/cosmicbluedot/sdg-studio/blob/main/CHANGELOG.md)**
- **[Architecture Decision Records](adr/0001-format-preserving-cipher.md)** — Key design trade-offs (NIST FF1 FPE, durable webhook outbox, secure defaults, storage & DBA migration modes).
