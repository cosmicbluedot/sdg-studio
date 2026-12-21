# ADR-0002: Durable Multi-Replica Webhook Outbox

- **Status:** Accepted
- **Date:** 2026-12-20

## Context
Early webhook dispatch used fire-and-forget virtual threads with `Thread.sleep` backoff. Pod restarts dropped in-flight retries, and multi-replica Kubernetes deployments risked double-delivering pending rows if two replicas polled the same outbox table concurrently.

## Decision
Persist all webhook deliveries in `sdg_webhook_deliveries` (Liquibase changelog `007-webhook-deliveries.yaml`) with Compare-And-Swap (CAS) visibility leases (`JdbcWebhookStore.claimDueDeliveries` & `FilesystemWebhookStore`), set an initial `30s` visibility lease (`INITIAL_DISPATCH_LEASE_MS`) during immediate initial dispatch so sibling replicas cannot claim an in-flight first attempt, encrypt webhook `signing_secret` values at rest with AES-256-GCM (`SDG_ENCRYPTION_KEY`), and enforce `HttpClient.Redirect.NEVER` on outbound requests.

## Consequences
- **Pros:** Restart-safe exponential backoff retries, at-least-once durability with exact-once concurrency control across replicas, full delivery history via `GET /api/v1/projects/{project}/webhooks/{webhookId}/deliveries`, and verified in `MultiReplicaOutboxIT` against real PostgreSQL.
- **Cons:** Adds one metadata table (`sdg_webhook_deliveries`) and periodic DB polling (`processPendingDeliveries`).
