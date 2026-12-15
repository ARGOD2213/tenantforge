# TenantForge: interview notes

Short answers to the questions this project usually draws, each pointing at the code and the test that backs it.

## How is one tenant kept out of another tenant's data?

- Postgres Row-Level Security on every tenant table: `ENABLE` + `FORCE`, one policy comparing `tenant_id` with the
  session setting `app.tenant_id`, with both `USING` (reads, updates, deletes) and `WITH CHECK` (inserts, updates)
  (`db/tenant/V1__invoices_and_exports.sql`).
- The API connects as `tf_app`: not the table owner, `NOSUPERUSER NOBYPASSRLS`. Migrations run as a separate owner role.
- `TenantAwareDataSource` sets `app.tenant_id` on every connection checkout from `TenantContext` and clears it on
  return. Unbound means the setting is empty, `nullif(...)` is null, and the policy matches no rows.
- Repositories have no tenant filter on purpose, so the tests show the database doing the work.

Tests: `TenantIsolationIT` (reads, forged inserts, `set row_security = off` refused, pool hygiene, silo placement) and
`CrossTenantAccessIT` (unfiltered `UPDATE`/`DELETE` touch 0 foreign rows, moving a row to another tenant is refused,
pooled vs silo, export jobs, a forged queue message, tenant in body/header ignored over HTTP, `ThreadLocal` cleared
after requests, 300 concurrent mixed-tenant queries on the shared pool, and a schema guard that fails if any table in
`app` lacks forced RLS and a tenant policy, in both the pooled and silo databases).

## Where does the tenant come from?

Only the verified JWT. `TenantResolutionFilter` requires exactly one `tenant_id` claim (403 `no_tenant` otherwise),
looks the tenant up in the catalog, and refuses unknown or suspended tenants (403). No header or body field is read.
No token is a 401 (`ApiIT`).

## Why 404 and not 403 for another tenant's invoice?

RLS hides the row, so from the caller's tenant it does not exist. Returning 403 would confirm the id is real.

## What are the weak spots?

- The database trusts the application to set `app.tenant_id`; the runtime role can call `set_config`. SQL injection
  could change the tenant, so all SQL is JPA or parameterised `JdbcTemplate`.
- `TenantContext` is a `ThreadLocal`. Work on another thread must be wrapped in `TenantContext.runAs(...)`; the SQS
  worker does this per message. An unwrapped async call sees no rows rather than the wrong rows.

## Pool and silo

Small tenants share one database; an enterprise tenant can be marked `SILO` in the catalog with its own database.
`TenantRoutingDataSource` picks the pool, `SiloDataSources` creates one small Hikari pool per silo on first use and
migrates it first. The same migrations and RLS policies run in every database (`MigrationsIT`).

## Rate limiting

Per-tenant token bucket in Redis (`scripts/token_bucket.lua`): refill and take in one Lua script, using Redis `TIME`
so every API instance shares one clock. Bucket size and refill rate come from the tenant's plan. Over the limit is
`429` with `Retry-After` (at least 1 second). Redis unreachable: the limiter fails open and logs
(`TokenBucketRateLimiterTest`): a Redis outage should not take the API down, at the cost of no per-tenant limit
until it is back. One tenant flooding does not affect another (`RateLimitIT`).

## Stripe webhooks

`StripeSignatureVerifier` checks the HMAC-SHA256 signature in constant time and rejects timestamps outside the
tolerance window. `StripeWebhookService` inserts the event id into `catalog.processed_stripe_events` with
`on conflict do nothing` in the same transaction as the plan change, so a redelivered event is acknowledged and
skipped. The tenant config cache is evicted after commit so the next request sees the new limits (`StripeWebhookIT`).
Stripe doesn't guarantee order, so the `UPDATE` only applies an event whose `created` time is not older than
`catalog.tenants.billing_event_at`; a late, older event answers `stale` and changes nothing.

## Why `set_config(..., false)` and not a transaction-local setting?

`false` keeps `app.tenant_id` for the whole database session. With auto-commit every statement is its own
transaction, so a transaction-local value would be gone right after the `select set_config(...)`. Because it lives
for the session, `TenantAwareDataSource` resets it when the connection goes back to the pool and overwrites it on
every checkout, so a pooled connection can't carry tenant A into tenant B's request
(`TenantIsolationIT.connectionsAreUnboundWhenTheyGoBackToThePool`).

## Exports and the worker

`POST /api/exports` records the job and sends the SQS message after commit (202). The message carries the tenant id
(body and message attribute). The worker binds it with `TenantContext.runAs(...)` and runs the same unfiltered
queries under RLS; the CSV goes to `tenants/{tenantId}/exports/...` in S3 and is downloaded by presigned URL
(`ExportWorkerIT`, `ExportQueueIT`).

## What if the same export message arrives twice?

- Later (a worker crashed after uploading, before deleting the message): the job is `done`, the copy is a no-op
  (`ExportRedeliveryIT`).
- At the same time on two workers: `ExportRepository.lockById` is `SELECT ... FOR UPDATE`, so the second copy waits for
  the first to commit, then sees `done`. The file is uploaded once (`ExportConcurrencyIT`).
- The S3 key comes from the export id, so even a repeated upload overwrites the same file.

## Two requests create the same invoice number at the same moment?

The unique constraint `(tenant_id, number)` decides inside Postgres: the second `INSERT` waits for the first, then
fails, and the API turns that into 409. One 201, one 409, no Java lock
(`ApiIT.twoRequestsRacingForTheSameInvoiceNumberGiveOne201AndOne409`).

## What happens when a dependency is down?

- Redis: requests are allowed (limiter fails open) and the catalog reads Postgres.
- Postgres: 503 `store_unavailable` with `Retry-After`, not a 500 (`StoreUnavailableTest`).
- SQS on `POST /api/exports`: 503 and the job is marked `failed`, never left `queued` forever (`ExportQueueIT`).
- Worker crash: SQS redelivers after the visibility timeout; after 3 receives the job is `failed`, after 5 the
  message goes to the DLQ with an alarm.

## What has not been done

- The AWS infrastructure (Terraform, EKS manifests, Argo CD) is written and validated in CI but has not been applied
  to a live account.
- No tenant admin API, no invoice update/delete, no paging, no `Idempotency-Key` header. The full list is in section 8 of the README.
