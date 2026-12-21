# SDG Studio Tutorials

Hands-on, reproducible guides for common enterprise workflows:

1. **[Mask a Production PostgreSQL Database into Staging in 10 Minutes](mask-postgres-to-staging.md)** — Referential subsetting, NIST SP 800-38G FF1 masking, `env:SDG_*` secret references, dry-run validation, and `COPY` bulk streaming.
2. **[Generate 10 Million Rows for Load Testing Within a 512 MB Heap](generate-10m-rows-load-test.md)** — Bounded-heap DAG streaming, parent-pool eviction, native bulk-load scripts, and reproducible benchmarking.
3. **[Add a Deterministic Schema & Data Quality Gate in GitHub Actions](ci-schema-gate-github-action.md)** — CI `sdg validate --strict`, deterministic `seed.sql` generation, live PostgreSQL constraint verification, and Job Summary quality reports.
