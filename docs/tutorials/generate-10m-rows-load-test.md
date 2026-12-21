# Generate 10 Million Rows for Load Testing Within a 512 MB Heap

SDG Studio streams synthetic rows wave-by-wave across the foreign-key DAG and evicts parent key pools as soon as all dependent child tables finish. That means you can generate tens of millions of constraint-valid rows on a modest laptop or CI runner without running out of memory.

## How Bounded-Heap Streaming Works

1. **Wave Planning (`DagWavePlanner`)**: Tables are topologically sorted into dependency waves.
2. **Selective Parent Projection**: Only columns referenced by downstream foreign keys or cross-table invariants are retained in `ColumnarRowPool`. Non-referenced payload columns are streamed directly to the exporter and immediately eligible for GC.
3. **Pool Eviction**: As soon as the final child referencing a parent table completes, the parent's `ColumnarRowPool` is released before later waves begin.

## Step 1: Validate your schema and configuration

```bash
java -Xmx512m -jar sdg-cli.jar validate --strict \
  -p examples/ecommerce-postgres/sdg-project.yaml \
  -d examples/ecommerce-postgres/schema.sql
```

## Step 2: Inspect the execution plan and memory footprint

```bash
java -Xmx512m -jar sdg-cli.jar plan \
  -p examples/ecommerce-postgres/sdg-project.yaml \
  -d examples/ecommerce-postgres/schema.sql \
  --json
```

## Step 3: Stream 10M rows to CSV + native PostgreSQL `COPY` scripts

For high-volume load tests, prefer CSV + `--bulk-scripts` (or Direct JDBC with `--bulk-mode AUTO`, which streams through PostgreSQL `COPY FROM STDIN`, MySQL `LOAD DATA LOCAL INFILE`, or SQL Server `SQLServerBulkCopy`):

```bash
java -Xmx512m -XX:+UseCompactObjectHeaders -jar sdg-cli.jar generate \
  -p my-10m-project.yaml \
  -d schema.sql \
  -f CSV \
  --bulk-scripts \
  -o ./out-10m \
  --seed 2026 \
  --report-md ./out-10m/quality-report.md
```

Or stream directly into PostgreSQL without intermediate disk files:

```bash
export SDG_TARGET_PASSWORD='your-loadtest-db-password'

java -Xmx512m -XX:+UseCompactObjectHeaders -jar sdg-cli.jar generate \
  -p my-10m-project.yaml \
  -d schema.sql \
  -f JDBC \
  --jdbc-url "jdbc:postgresql://loadtest-pg:5432/bench" \
  --user bench_writer \
  --password "env:SDG_TARGET_PASSWORD" \
  --load-mode CLEAN_AND_LOAD \
  --bulk-mode AUTO \
  --seed 2026
```

## Step 4: Verify reproducibility and benchmark your hardware

Run the built-in reproducible benchmark harness or the 10M-row bounded-heap integration check:

```bash
# Built-in CLI throughput harness
java -Xmx512m -jar sdg-cli.jar benchmark --rows 1000000 --seed 2026

# Run the Maven bounded-heap 10M-row streaming verification
MAVEN_OPTS="-Xmx512m" ./mvnw -B -pl sdg-core test \
  -Dtest=StreamingScaleAndMemoryTest \
  -Dsdg.scale.rows=10000000
```
