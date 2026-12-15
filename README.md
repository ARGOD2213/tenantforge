# TenantForge

**A multi-tenant B2B SaaS backend.** Many customer companies ("tenants") share one platform. Each tenant only ever
sees its own invoices and exports, because the database itself filters every row. One busy tenant cannot slow the
others down, enterprise customers can log in with their own SSO, and the plan each tenant pays for comes from Stripe.

[![ci](https://github.com/ARGOD2213/tenantforge/actions/workflows/ci.yml/badge.svg)](https://github.com/ARGOD2213/tenantforge/actions/workflows/ci.yml)

This README is written as a knowledge-transfer guide: read it top to bottom and you should be able to explain every
endpoint, every table and every failure case, and point at the code and the test that proves it.

**Contents**

1. [What it does and the stack](#1-what-it-does-and-the-stack)
2. [Architecture](#2-architecture)
3. [Project structure](#3-project-structure)
4. [Database](#4-database)
5. [Endpoints, one by one](#5-endpoints-one-by-one)
6. [Cross-cutting concerns](#6-cross-cutting-concerns): tenant isolation, duplicates, rate limiting, caching, errors
7. [Run it and test it](#7-run-it-and-test-it)
8. [Not implemented and known limits](#8-not-implemented-and-known-limits)
9. [Deploy to AWS](#9-deploy-to-aws)

---

## 1. What it does and the stack

A tenant user logs in, sees their company's invoices, creates new ones, and (on paid plans) asks for a CSV export of
all invoices, which a background worker builds and drops in S3. Billing events from Stripe move a tenant between the
free, pro and enterprise plans, which changes its request limits and whether exports are allowed.

The four promises the code is built around:

| Promise | In one sentence |
|---|---|
| Tenants can't see each other's data | Postgres Row-Level Security filters every query by the tenant bound to the connection, even a query that forgot `WHERE tenant_id = ?`. |
| A noisy tenant can't hurt the others | Each tenant has its own token bucket in Redis, sized by its plan; over the limit is `429` for that tenant only. |
| Big customers can get their own database | A tenant marked `SILO` in the catalog is routed to a dedicated database with the same schema and the same RLS. |
| Billing is driven by Stripe | Signed Stripe webhooks change the tenant's plan, and each event is applied exactly once. |

| Layer | Technology | Used for |
|---|---|---|
| API and worker | Java 21, Spring Boot 3.4 (Web, Security, Data JPA, Validation, Actuator) | REST API; the same image runs the SQS worker with the `worker` profile |
| Auth | Keycloak 26 (OIDC, SAML brokering), Spring OAuth2 Resource Server | JWTs carrying `tenant_id` and `roles` |
| Database | PostgreSQL 16 (Aurora in AWS), Flyway, HikariCP | tenant data under RLS, the tenant catalog, per-database migrations |
| Cache and limits | Redis 7 (ElastiCache) | per-tenant token buckets (Lua script), shared tenant-config cache |
| Async work | Amazon SQS + dead-letter queue, KEDA | export jobs; workers scale 0 to 20 on queue depth |
| Files | Amazon S3 + KMS | export CSVs under `tenants/{tenantId}/`, downloaded by presigned URL |
| Billing | Stripe webhooks | plan changes |
| Frontend | Next.js 16 + NextAuth | tenant dashboard (`web/`) |
| Observability | Micrometer + Prometheus, OpenTelemetry tracing, Grafana | per-tenant metrics, logs and traces |
| Platform | Docker Compose (local), EKS + Kustomize + Argo CD, Terraform | running it |
| Tests | JUnit 5, Testcontainers (Postgres, Redis, LocalStack, Keycloak), Mockito, AssertJ, MockMvc | 14 unit + 47 integration tests |

## 2. Architecture

```mermaid
flowchart LR
  users["Tenant users"] --> alb["ALB + AWS WAF"]
  stripe["Stripe"] -- "signed webhooks" --> alb
  alb --> web["Next.js dashboard"]
  alb --> api["API pods · Spring Boot"]
  alb --> kc["Keycloak · SSO"]
  web -- "user's access token" --> api
  api -- "verify JWT (JWKS)" --> kc
  api -- "token buckets · tenant config cache" --> redis[("Redis")]
  api -- "catalog + pooled tenants (RLS)" --> pooled[("Postgres · pooled")]
  api -- "SILO tenants (RLS)" --> silo[("Postgres · one per enterprise tenant")]
  api -- "export job (after commit)" --> sqs[["SQS + DLQ"]]
  sqs --> workers["Workers · same image · KEDA 0-20"]
  workers --> pooled
  workers --> silo
  workers --> s3[("S3 tenants/ID/ · KMS")]
```

**Components, in plain words**

- **ALB + WAF**: the front door. The WAF blocks obviously bad traffic and IP floods before it reaches the app; it is
  also the only protection left for the API if Redis (and so the per-tenant limiter) is down.
- **Next.js dashboard** (`web/`): server-side pages that log the user in through Keycloak (NextAuth) and call the
  API with the user's access token. It holds no data of its own.
- **Keycloak**: issues the JWTs. Every user is in exactly one group under `/tenants`, named after the tenant id, and a
  mapper puts that into the `tenant_id` claim; realm roles `tenant_admin` / `tenant_member` go into `roles`.
  An enterprise tenant can bring its own OIDC or SAML identity provider, whose users are mapped into that group.
- **API pods**: Spring Boot. Every `/api/**` request goes through three steps before a controller runs: verify the
  JWT, bind the tenant from the JWT, spend one token from that tenant's bucket.
- **Redis**: two jobs, both optional for correctness. Token buckets (`tf:{tenantId}:ratelimit`) and a shared copy
  of each tenant's catalog row (`tf:{tenantId}:config`). If Redis is down the limiter lets requests through and the
  catalog reads Postgres.
- **Postgres, pooled database**: the `catalog` schema (tenants, plans, processed Stripe events) and the `app` schema
  (invoices, exports) for all pooled tenants, isolated by RLS.
- **Postgres, silo databases**: one per `SILO` tenant, same `app` schema and the same RLS policies. The API opens a
  small connection pool to it the first time that tenant is served.
- **SQS + worker**: `POST /api/exports` only records the job and queues a message. The worker (same Docker image,
  `worker` profile, no HTTP server) reads the message, binds the tenant named in it, builds the CSV and uploads it.
  KEDA scales workers on queue depth, down to zero.
- **S3**: export files, keyed `tenants/{tenantId}/exports/{exportId}.csv`, encrypted with a dedicated KMS key. The
  API hands out 15-minute presigned download links.
- **Stripe**: the source of truth for what each tenant pays for. It calls `POST /webhooks/stripe`.

**One request, end to end** (a user opens their invoices):

1. The dashboard calls `GET /api/invoices` with the user's Keycloak access token.
2. Spring Security verifies the signature and issuer against Keycloak's published keys (401 if it fails).
3. `TenantResolutionFilter` reads exactly one `tenant_id` from the token, checks the tenant exists and is active in
   the catalog, and puts it in `TenantContext` (a `ThreadLocal`) for the rest of the request.
4. `TenantRateLimitFilter` spends one token from that tenant's Redis bucket, or answers `429`.
5. `InvoiceController.list()` opens a read-only transaction. Getting a connection goes through
   `TenantAwareDataSource` → `TenantRoutingDataSource`: pick the pooled or silo database, then run
   `select set_config('app.tenant_id', '<tenant>', false)` on that connection.
6. `InvoiceRepository.findTop100ByOrderByCreatedAtDesc()` runs `select … from app.invoices order by created_at desc`
   with **no tenant filter**. The RLS policy adds `tenant_id = app.tenant_id` inside Postgres.
7. The connection goes back to the pool with `app.tenant_id` reset to empty; `TenantContext` is cleared.

## 3. Project structure

The API keeps a simple controller → repository layout (there is little business logic, so most controllers talk to a
Spring Data repository directly; the slow or tricky parts live in their own classes such as `ExportProcessor`,
`StripeWebhookService` and `TenantCatalog`).

```
api/                                   Spring Boot API and worker (one image, two profiles)
  src/main/java/dev/mahindra/tenantforge/
    TenantForgeApplication.java        entry point
    TenantForgeProperties.java         all tenantforge.* settings (db, security, aws, stripe, worker, cache)
    web/       TenantResolutionFilter  JWT → tenant, 403 for no/unknown/suspended tenant
               TenantRateLimitFilter   per-tenant token bucket, 429 + Retry-After
               MeController            GET /api/me
               ApiErrors, Problems     {"error","detail"} JSON errors (controllers / filters)
               TenantObservationConvention  "tenant" tag on request metrics
    security/  SecurityConfig          filter chain, JWT decoders, roles → authorities
               TenantClaims            reads tenant_id and roles claims
               DevTokenController      POST /dev/token (dev profile only)
    tenancy/   TenantCatalog           catalog lookups with memory → Redis → Postgres caching
               TenantContext           the tenant bound to the current thread
               Tenant, Plan            catalog rows
    db/        DataSourceConfig        wires the data sources and transaction managers
               TenantAwareDataSource   sets app.tenant_id on every connection checkout, resets on close
               TenantRoutingDataSource pooled vs silo database per tenant
               SiloDataSources         one small Hikari pool per silo tenant, created on first use
               TenantMigrations        Flyway per database (catalog once, tenant schema everywhere)
    invoice/   InvoiceController, InvoiceRepository, Invoice
    export/    ExportController        POST/GET /api/exports
               ExportQueue             sends the SQS message after commit
               SqsExportWorker         long-polls SQS (worker profile), binds the tenant from the message
               ExportProcessor         builds the CSV under RLS and uploads it
               ExportRepository, ExportJob
    billing/   StripeWebhookController POST /webhooks/stripe
               StripeSignatureVerifier HMAC check + replay window
               StripeWebhookService    idempotent plan changes
    ratelimit/ TokenBucketRateLimiter  runs scripts/token_bucket.lua, fails open
    aws/       AwsConfig, TenantFileStorage   SQS/S3 clients; tenant-prefixed keys, presigned URLs
    demo/      DemoData                demo tenants and invoices (dev profile)
  src/main/resources/
    application.yml, application-dev.yml, application-worker.yml
    db/catalog/V1, V2                  plans, tenants, processed_stripe_events; billing_event_at
    db/tenant/V1..V3                   invoices, exports, RLS policies, expand/contract example
    scripts/token_bucket.lua           the rate-limit algorithm
  src/test/java/…                      unit tests (*Test) and Testcontainers integration tests (*IT)
web/                                   Next.js dashboard (NextAuth + Keycloak)
deploy/                                docker-compose, Keycloak realm, LocalStack init, Postgres roles, observability
k8s/                                   Kustomize base + prod overlay (API, KEDA worker, web, Keycloak, Ingress)
argocd/                                Argo CD application
infra/terraform/                       AWS infrastructure;  infra/scripts/ database bootstrap
scripts/                               demo.sh (walks through every guarantee), send-test-webhook.sh
docs/                                  ADRs, migration playbook, interview notes
```

## 4. Database

Two schemas, two database roles.

- **Roles.** Migrations run as `tf_owner`, which owns the tables. The API and worker connect as `tf_app`:
  `NOSUPERUSER NOBYPASSRLS` and not the owner, so Row-Level Security always applies to it
  (`deploy/postgres/init.sql`, `infra/scripts/bootstrap-db.sh`).
- **`catalog` schema** (pooled database only): platform data, not tenant data, so no RLS.
- **`app` schema** (pooled database **and** every silo database): tenant data, every table under RLS.

### catalog.plans

| Column | Type | Notes |
|---|---|---|
| `code` | text, **PK** | `free`, `pro`, `enterprise` |
| `rate_per_second` | integer > 0 | token bucket refill rate |
| `burst` | integer > 0 | bucket size (requests allowed in a burst) |
| `exports_enabled` | boolean | entitlement checked by `POST /api/exports` |

Seeded by the migration: free 5/s burst 10 no exports; pro 50/s burst 100; enterprise 200/s burst 400.

### catalog.tenants

| Column | Type | Notes |
|---|---|---|
| `id` | uuid, **PK** | the value carried in the JWT `tenant_id` claim |
| `slug` | text, **UNIQUE** | `acme`, `zenith`, … used in logs, metrics and `/dev/token` |
| `name` | text | display name |
| `plan` | text, **FK** → `plans.code` | changed by Stripe webhooks |
| `tier` | `POOLED` or `SILO` | where the tenant's data lives |
| `db_host`, `db_port`, `db_name` | silo only | `CHECK (tier = 'POOLED' or db_name is not null)`; null host = same server as the pooled DB |
| `stripe_customer_id` | text, **UNIQUE** | one Stripe customer maps to at most one tenant |
| `status` | `active` or `suspended` | suspended tenants get 403 |
| `billing_event_at` | timestamptz | `created` time of the last Stripe event applied (V2); an older event arriving later is skipped |
| `created_at`, `updated_at` | timestamptz | |

### catalog.processed_stripe_events

| Column | Type | Notes |
|---|---|---|
| `event_id` | text, **PK** | Stripe's event id. The primary key **is** the idempotency check: a second insert of the same id does nothing. |
| `type`, `received_at` | | for auditing |

### app.invoices

| Column | Type | Notes |
|---|---|---|
| `id` | uuid **PK**, `gen_random_uuid()` | |
| `tenant_id` | uuid not null, default `app.tenant_id` | set by `Invoice.bindTenant()` from `TenantContext`; RLS `WITH CHECK` rejects any other value |
| `number` | text | **UNIQUE (tenant_id, number)**: unique per tenant, so two tenants can both have `INV-001` |
| `customer`, `amount_cents` (≥ 0), `currency` (3 letters, default INR) | | money in integer cents, never floats |
| `status` | `draft`/`sent`/`paid`/`void` | |
| `issued_on`, `due_on`, `created_at` | | `due_on` added by V2 (expand step); defaults to issued + 30 days in code |

Indexes: `invoices_tenant_created_idx (tenant_id, created_at desc)` serves the "latest 100" list (RLS adds the
`tenant_id` condition, and the index starts with it); `invoices_tenant_due_idx (tenant_id, due_on)` from V3, built
`CONCURRENTLY` so writes keep flowing on a big table.

### app.exports

| Column | Type | Notes |
|---|---|---|
| `id` | uuid **PK** | also the S3 file name and the id in the SQS message |
| `tenant_id` | uuid not null, default `app.tenant_id` | set by `ExportJob.bindTenant()` |
| `kind` | `invoices_csv` | |
| `status` | `queued`/`running`/`done`/`failed` | `done` makes a repeated message a no-op |
| `s3_key`, `rows_written`, `error`, `requested_by`, `created_at`, `completed_at` | | |

Index: `exports_tenant_created_idx (tenant_id, created_at desc)` for the "latest 20" list.

### The RLS policy (same on both app tables)

```sql
alter table app.invoices enable row level security;
alter table app.invoices force row level security;      -- even the owner is filtered

create policy tenant_isolation on app.invoices
    using      (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)   -- reads, updates, deletes
    with check (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);  -- inserts, updates
```

Read it like this: "a row exists for you only if its `tenant_id` equals the tenant on your connection". If no tenant is
set, `current_setting(..., true)` returns empty, `nullif` turns that into `NULL`, and `tenant_id = NULL` is never
true, so the safe default is **no rows**, not all rows.

**Migrations.** `TenantMigrations` runs Flyway itself (Boot's Flyway is off): `db/catalog` once on the pooled
database, `db/tenant` on the pooled database and on every silo database at startup, and on a new silo the first time
it is used. `CrossTenantAccessIT.everyTenantTableForcesRowLevelSecurityInPooledAndSiloDatabases` fails the build if
anyone adds a table to `app` without forced RLS and a tenant policy. See [docs/migrations.md](docs/migrations.md) for
the expand/contract playbook.

## 5. Endpoints, one by one

| Method and path | Who | What |
|---|---|---|
| `GET /api/me` | any tenant user | who am I, my tenant, plan, limits |
| `GET /api/invoices` | any tenant user | latest 100 invoices of my tenant |
| `GET /api/invoices/{id}` | any tenant user | one invoice (404 if it belongs to another tenant) |
| `POST /api/invoices` | any tenant user | create an invoice |
| `POST /api/exports` | `tenant_admin`, plan with exports | queue a CSV export (202) |
| `GET /api/exports` | any tenant user | latest 20 export jobs |
| `GET /api/exports/{id}` | any tenant user | one export job, with a download link when done |
| `POST /webhooks/stripe` | Stripe (signed) | apply subscription changes |
| `POST /dev/token` | anyone, **dev profile only** | mint a test token for a demo tenant |
| `GET /actuator/health/**`, `/actuator/info`, `/actuator/prometheus` | public (internal network) | probes and metrics |

Anything else is denied (`anyRequest().denyAll()` in `SecurityConfig.api()`).

### 5.0 What every `/api/**` request goes through first

`SecurityConfig.api()` builds this chain; the order matters.

1. **`BearerTokenAuthenticationFilter`** verifies the JWT. `SecurityConfig.jwtDecoder()` checks it against Keycloak's
   JWKS and issuer (RS256). Only when `tenantforge.security.dev-hmac-secret` is set (the `dev` profile) are HS256
   tokens from `/dev/token` also accepted. Missing or bad token → **401**.
2. **`TenantResolutionFilter.doFilterInternal()`**:
   1. `TenantClaims.tenantId(jwt)` reads `tenant_id`. Keycloak sends a one-element list, dev tokens a string. Zero
      entries, two entries or a non-UUID → **403 `no_tenant`**. A user in two tenant groups is refused rather than
      guessed.
   2. `TenantCatalog.find(id)`: unknown or `suspended` → **403 `tenant_unavailable`**. Postgres down and the tenant in
      neither cache → **503 `store_unavailable`** + `Retry-After: 2`.
   3. `TenantContext.set(id)`, tenant slug into the log MDC, the trace span and a request attribute (for the
      `tenant` metric tag).
   4. `finally`: `TenantContext.clear()` and MDC cleanup, because servlet threads are reused.
3. **`TenantRateLimitFilter.doFilterInternal()`**: `TenantCatalog.plan()` → `TokenBucketRateLimiter.tryAcquire()`.
   Always sets `X-RateLimit-Limit` (the burst) and `X-RateLimit-Remaining`. Empty bucket → **429 `rate_limited`** +
   `Retry-After` (whole seconds, at least 1).
4. **Authorization**: `/api/**` must be authenticated; `@PreAuthorize("hasRole('tenant_admin')")` on admin-only
   methods. `SecurityConfig.authenticationConverter()` turns the `roles` claim `["tenant_admin"]` into the authority
   `ROLE_tenant_admin`.

The tenant is **never** read from a header, path or body (`CrossTenantAccessIT.tenantNamedInTheBodyOrAHeaderIsIgnoredOnlyTheTokenCounts`).

**401 vs 403 vs 404.** 401: we don't know who you are (no or invalid token). 403: we know who you are, but your token
names no usable tenant, your tenant is suspended, you lack the role, or your plan lacks the feature. 404 for another
tenant's invoice or export: RLS hides the row, so from your tenant it doesn't exist, and a 403 would leak that the id
is real.

---

### 5.1 `GET /api/me`

- **Role:** any authenticated tenant user.
- **Response 200:**

  ```json
  {
    "user": "zara",
    "roles": ["tenant_admin"],
    "tenant": { "id": "22222222-…", "slug": "zenith", "name": "Zenith Labs", "plan": "pro", "tier": "POOLED" },
    "limits": { "requestsPerSecond": 50, "burst": 100 },
    "entitlements": { "exports": true }
  }
  ```

- **Flow:** `MeController.me()` → `TenantCatalog.find()` + `TenantCatalog.plan()` → memory / Redis / `catalog.tenants`, `catalog.plans`
- **Steps:**
  1. Read the bound tenant with `TenantContext.require()` and load it from the catalog (usually a memory hit: the
     filter just loaded it).
  2. Load its plan (cached, reloaded at most once a minute).
  3. User name is `preferred_username`, falling back to the token subject.
  4. Only roles starting with `tenant_` are returned; Keycloak's default roles are dropped.
- **Interview angles:** no database transaction at all (catalog reads go through `catalogJdbc` on the pooled database
  and are cached). The dashboard uses `entitlements.exports` to show or hide the export button, but the server still
  checks it on `POST /api/exports`: the UI is never the security boundary.
- **Tests:** `ApiIT.meReportsTenantPlanAndLimits`, `StripeWebhookIT.anUpgradeChangesThePlanLimitsAndEntitlements`.

### 5.2 `GET /api/invoices`

- **Role:** any tenant user.
- **Response 200:** up to 100 invoices, newest first.

  ```json
  [ { "id": "6f1c…", "number": "ZEN-001", "customer": "Harbor Analytics", "amountCents": 42000, "currency": "USD",
      "status": "draft", "issuedOn": "2026-12-15", "dueOn": "2027-01-14", "createdAt": "2026-12-15T06:00:00Z" } ]
  ```

- **Flow:** `InvoiceController.list()` → `InvoiceRepository.findTop100ByOrderByCreatedAtDesc()` → `app.invoices`
- **Steps:**
  1. `@Transactional(readOnly = true)` starts a JPA transaction; that checks out a connection, which is routed to the
     tenant's database and bound with `set_config('app.tenant_id', …)`.
  2. Spring Data runs `select … from app.invoices order by created_at desc limit 100`. No tenant filter in Java.
  3. RLS returns only this tenant's rows; the `(tenant_id, created_at desc)` index serves it.
  4. Each row is mapped to `InvoiceView`.
- **Interview angles:**
  - *What if a developer forgets the tenant filter?* There is none to forget. `InvoiceRepository` has no `tenantId`
    parameter anywhere, on purpose, so the tests show the database doing the isolation.
  - *Pool safety:* a pooled connection last used by tenant A is re-bound on checkout and was reset on return, so B
    can't inherit A (`TenantIsolationIT.connectionsAreUnboundWhenTheyGoBackToThePool`). 300 interleaved queries from
    different tenants on the shared pool never mix rows
    (`CrossTenantAccessIT.concurrentWorkForDifferentTenantsOnTheSharedPoolNeverMixesRows`).
  - *Caching:* none for tenant data; only the catalog is cached.
- **Tests:** `ApiIT.usersOnlySeeTheirTenantsInvoices`, `TenantIsolationIT.queriesWithNoTenantFilterStillOnlySeeTheirOwnTenant`.

### 5.3 `GET /api/invoices/{id}`

- **Role:** any tenant user.
- **Response:** 200 with one `InvoiceView`; **404** `{"error":"not_found","detail":"Invoice not found"}` when the id
  doesn't exist **or belongs to another tenant**.
- **Flow:** `InvoiceController.get()` → `InvoiceRepository.findById()` → `app.invoices`
- **Steps:**
  1. Read-only transaction, tenant-bound connection (as above).
  2. `select … where id = ?`. For another tenant's id, RLS filters the row out, so the result is empty.
  3. Empty → `ResponseStatusException(404)`, rendered by `ApiErrors.status()`.
- **Interview angles:** ownership is enforced by the database, not by an `if (invoice.tenantId != current)` check in
  Java. Why 404 not 403: see 5.0.
- **Tests:** `ApiIT.anotherTenantsInvoiceIdIsA404`, `TenantIsolationIT.anotherTenantsRowIsInvisibleNotForbidden`.

### 5.4 `POST /api/invoices`

- **Role:** any tenant user.
- **Request:**

  ```json
  { "number": "INV-1001", "customer": "Sunrise Bakery", "amountCents": 125000, "currency": "INR", "dueOn": "2027-01-31" }
  ```

  `number` required (≤ 40 chars), `customer` required (≤ 120), `amountCents` ≥ 0, `currency` three capital letters
  (default `INR`), `dueOn` optional (default issued date + 30 days).
- **Response:** **201** with `Location: /api/invoices/{id}` and the `InvoiceView`; **400** `validation_failed` with
  the field errors; **409** `conflict` "Invoice number already used".
- **Flow:** `InvoiceController.create()` → `InvoiceRepository.saveAndFlush()` → `INSERT INTO app.invoices`
- **Steps:**
  1. Bean Validation on `NewInvoice` (`@NotBlank`, `@Size`, `@Min`, `@Pattern`); failures → `ApiErrors.invalid()` → 400.
  2. `@Transactional` starts; a tenant-bound connection is checked out.
  3. `new Invoice(...)`; on persist, `Invoice.bindTenant()` copies the tenant from `TenantContext` into `tenant_id`.
  4. `saveAndFlush` runs the `INSERT` now (not at commit), so a constraint error surfaces inside the `try`.
  5. RLS `WITH CHECK` verifies `tenant_id` equals the connection's tenant; a forged row is rejected by Postgres
     (`TenantIsolationIT.theDatabaseRejectsARowForgedForAnotherTenant`).
  6. Unique `(tenant_id, number)` violated → `DataIntegrityViolationException` → **409**.
  7. Commit, return 201.
- **Interview angles:**
  - *Duplicates / idempotency:* the invoice number is the natural key. Sending the same number twice gives 409, not
    a second invoice. There is no `Idempotency-Key` header: a client retrying after a timeout gets 409 and can `GET`
    the list to find the invoice.
  - *Two requests at the same time with the same number:* both `INSERT`s reach Postgres. The second waits on the
    first's uncommitted unique-index entry, then fails when the first commits → exactly one 201 and one 409
    (`ApiIT.twoRequestsRacingForTheSameInvoiceNumberGiveOne201AndOne409`). No Java lock needed.
  - *Same number in two tenants* is fine (`ApiIT.duplicateInvoiceNumbersConflictOnlyWithinATenant`).
  - *Money:* integer cents.
- **Tests:** `ApiIT.duplicateInvoiceNumbersConflictOnlyWithinATenant`, `ApiIT.invoicesGetDefaultPaymentTermsUnlessADueDateIsGiven`,
  `ApiIT.twoRequestsRacingForTheSameInvoiceNumberGiveOne201AndOne409`.

### 5.5 `POST /api/exports`

- **Role:** `tenant_admin`, and the tenant's plan must have `exports_enabled` (pro, enterprise).
- **Request:** no body.
- **Response:** **202 Accepted**, `Location: /api/exports/{id}`:

  ```json
  { "id": "9b2e…", "kind": "invoices_csv", "status": "queued", "rows": null, "error": null,
    "createdAt": "2026-12-15T06:10:00Z", "completedAt": null, "downloadUrl": null }
  ```

  **403** for a member (`@PreAuthorize`) or for a plan without exports
  (`{"error":"forbidden","detail":"Exports are not included in the 'free' plan"}`); **503** if SQS refuses the message.
- **Flow (request):** `ExportController.request()` → `TenantCatalog.find()/plan()` → `ExportRepository.save()` →
  `INSERT INTO app.exports` → (after commit) `ExportQueue.sendAfterCommit()` → SQS
- **Flow (worker):** `SqsExportWorker.handle()` → `TenantContext.runAs(tenantId)` → `ExportProcessor.run()` →
  `ExportRepository.lockById()` (`SELECT … FOR UPDATE`) → `InvoiceRepository.streamAllByOrderByIssuedOnAscNumberAsc()`
  → `TenantFileStorage.put()` (S3) → `UPDATE app.exports` → delete the SQS message
- **Steps, request side:**
  1. `@PreAuthorize("hasRole('tenant_admin')")` → 403 for members.
  2. `@Transactional` starts. Load the tenant and plan; `exports_enabled` false → 403.
  3. `exports.save(new ExportJob("invoices_csv", jwt.getSubject()))`; `ExportJob.bindTenant()` sets `tenant_id`
     from `TenantContext`, RLS `WITH CHECK` verifies it. Status `queued`.
  4. `queue.sendAfterCommit(message, onFailure)` registers a transaction callback. The message is
     `{"exportId": …, "tenantId": …, "kind": "invoices_csv"}` plus an SQS message attribute `tenant_id`.
  5. The method returns 202; the transaction commits; **then** the message is sent. Sending after commit means a
     worker can never receive an id whose row isn't committed yet (it would be invisible and look like a bad id).
  6. If SQS throws: the job row is already committed but no worker will ever see it, so the callback runs
     `ExportProcessor.markFailed()` in its own transaction (`REQUIRES_NEW`) and the caller gets **503** instead of 202.
     The job shows `failed` with "Could not queue the export; request it again".
- **Steps, worker side** (`worker` profile, no HTTP server, no JWT):
  1. `SqsExportWorker.loop()` long-polls (up to 5 messages, 10 s wait) and reads `ApproximateReceiveCount`.
  2. `handle()` parses the body; a malformed message is logged and deleted (it would never succeed).
  3. `TenantContext.runAs(body.tenantId(), …)`: from here every connection is bound to the tenant **named in the
     message**, exactly as a request would be. The worker's queries also have no tenant filter.
  4. `ExportProcessor.run()` (`@Transactional`): `lockById` runs `select … from app.exports where id = ? for update`.
     Under RLS another tenant's export id is simply not found → exception → retried, then marked failed (a forged or
     misrouted message can't run another tenant's export: `CrossTenantAccessIT.aQueueMessageNamingAnotherTenantsJobCannotRunIt`).
  5. Status already `done` → return (duplicate message, see below).
  6. Stream the tenant's invoices (not load them all), build the CSV (cells starting with `=`, `+`, `-`, `@`, a tab or a carriage return get a
     leading `'` so Excel won't run them as formulas, `ExportProcessor.cell()`), upload to
     `tenants/{tenantId}/exports/{exportId}.csv` with SSE-KMS, set `done`, `s3_key`, `rows_written`; commit.
  7. Delete the SQS message **only after** success. A crash before that line means SQS shows the message again after
     the visibility timeout (300 s in Terraform) and the job is retried.
  8. On an exception: if this was receive number `tenantforge.worker.max-receives` (3) or more, `markFailed()` (own
     transaction, because `run()` rolled back) and delete the message; otherwise leave it for a retry. The queue's
     redrive policy to the DLQ (after 5 receives, with an alarm) is the backstop.
- **Interview angles:**
  - *Duplicate export messages.* SQS standard queues are at-least-once, so the same message can arrive twice:
    - one after the other (worker crashed after the upload, before the delete): the second copy finds `done` and
      does nothing (`ExportRedeliveryIT`);
    - **at the same time on two workers**: the `FOR UPDATE` row lock makes the second copy wait until the first
      commits, then it reads `done` and does nothing. The file is uploaded once (`ExportConcurrencyIT`). Without the
      lock both would build and upload.
    - even if a copy got past that point, the S3 key is derived from the export id, so it overwrites the same file.
  - *Transactions:* the row lock is held for the whole export, which is fine for a single row nobody else updates.
    `markFailed` is `REQUIRES_NEW` so the "failed" status survives the rollback of `run()`.
  - *Queue down:* 503 and a `failed` job, never a job stuck in `queued` (`ExportQueueIT`).
  - *Tenant on the queue:* the message carries `tenantId` in the body and as a message attribute
    (`ExportQueueIT.theQueuedMessageCarriesTheTenantOfTheRequest`). The worker trusts it only as far as RLS lets it:
    a wrong tenant means the export row is invisible.
- **Tests:** `ApiIT.exportsNeedTheAdminRoleAndAPlanThatIncludesThem`, `ExportWorkerIT` (LocalStack SQS + S3, end to
  end), `ExportRedeliveryIT`, `ExportConcurrencyIT`, `ExportQueueIT`, `CrossTenantAccessIT.exportJobsAreIsolatedLikeInvoices`.

### 5.6 `GET /api/exports` and `GET /api/exports/{id}`

- **Role:** any tenant user.
- **Response:** 200 with the latest 20 jobs / one job (same shape as above). When `status` is `done`, `downloadUrl`
  is a presigned S3 GET link valid for 15 minutes (`tenantforge.aws.presign-ttl`). **404** for an unknown id or
  another tenant's id.
- **Flow:** `ExportController.recent()` → `ExportRepository.findTop20ByOrderByCreatedAtDesc()`;
  `ExportController.get()` → `ExportRepository.findById()` → `app.exports`; `TenantFileStorage.downloadUrl()` for done jobs.
- **Steps:** read-only transaction on a tenant-bound connection; RLS filters; map to `ExportView`, presigning the
  link only for finished jobs.
- **Interview angles:** the bucket is never public; the link is short-lived and scoped to one object, and the key
  starts with the tenant id, so IAM policies and lifecycle rules can target one tenant.
- **Tests:** `CrossTenantAccessIT.anotherTenantsExportIsA404OverHttp`, `ExportWorkerIT`.

### 5.7 `POST /webhooks/stripe`

- **Role:** Stripe. Public URL, no JWT; authenticity comes from the `Stripe-Signature` header.
- **Request:** a Stripe event, e.g. `customer.subscription.updated` whose `data.object` has `customer`, `status`,
  `metadata.tenant_id` and `items.data[0].price.lookup_key`.
- **Response:** 200 `{"status":"processed"}`, `"duplicate"`, `"stale"` or `"ignored"`; 400
  `invalid_signature` / `invalid_json`; 503 if Postgres is down (Stripe retries).
- **Flow:** `StripeWebhookController.receive()` → `StripeSignatureVerifier.verify()` → `StripeWebhookService.handle()`
  → `catalog.processed_stripe_events` + `TenantCatalog.updatePlan()` (`UPDATE catalog.tenants`) → `TenantCatalog.evict()`
- **Steps:**
  1. Verify the signature on the **raw** body, before parsing: header `t=<unix seconds>,v1=<hex>`; expected value is
     HMAC-SHA256 of `"<t>.<body>"` with the webhook secret, compared in constant time (`MessageDigest.isEqual`).
     Timestamp more than 300 s away → rejected (replay protection). No secret configured → every call rejected.
  2. Parse JSON. In one catalog transaction (`catalogTx`):
     1. `insert into catalog.processed_stripe_events (event_id, type) values (?, ?) on conflict (event_id) do nothing`.
        0 rows inserted → this event was already applied → `duplicate`, nothing else happens.
     2. `customer.subscription.created/updated/deleted` → `applySubscription()`: find the tenant from
        `metadata.tenant_id`, else by `stripe_customer_id`. Deleted, or a status other than active/trialing/past_due
        → plan `free`; otherwise map the price `lookup_key` through `tenantforge.stripe.price-plans`
        (`pro_monthly` → pro). Unknown lookup key, or a tenant id that is not in the catalog → `ignored`
        (`StripeWebhookIT.anEventForAnUnknownTenantIsIgnored`).
     3. `TenantCatalog.updatePlan()`: `update catalog.tenants set plan = ?, … billing_event_at = <event created>
        where id = ? and (billing_event_at is null or billing_event_at <= <event created>)`. 0 rows → a newer event
        was applied already → `stale`, nothing changes.
     4. Other event types → `ignored` (still recorded, so a resend is a duplicate).
  3. After commit, `TenantCatalog.evict(tenantId)` drops the cached copies so the next request sees the new limits.
- **Interview angles:**
  - *Idempotency:* the event id insert and the plan change commit **together**. If applying fails, the insert rolls
    back too and Stripe's retry is processed normally. If it succeeded, a retry finds the id and is skipped. Two
    copies arriving at the same moment: the primary key makes the second insert wait for the first transaction and
    then insert 0 rows.
  - *Security:* the endpoint is public, so the signature is the authentication. It is checked before the JSON is
    even parsed, and a bad one gets a plain 400. Stripe retries any non-2xx answer, so a wrong secret shows up as
    failing deliveries in the Stripe dashboard rather than silently dropped events.
  - *Ordering:* Stripe doesn't guarantee delivery order. Each event's `created` time is compared with
    `catalog.tenants.billing_event_at` inside the same `UPDATE`, so a late cancellation from before an upgrade can't
    undo the upgrade (`StripeWebhookIT.anOlderEventArrivingAfterANewerOneDoesNotUndoIt`). Events in the same second
    apply in arrival order.
- **Tests:** `StripeWebhookIT.anUpgradeChangesThePlanLimitsAndEntitlements`, `.aRedeliveredEventIsAcknowledgedButAppliedOnce`,
  `.aCancelledSubscriptionDropsTheTenantToFree`, `.anOlderEventArrivingAfterANewerOneDoesNotUndoIt`,
  `.anEventForAnUnknownTenantIsIgnored`,
  `.forgedOrStaleSignaturesAreRejected`; `StripeSignatureVerifierTest`.

### 5.8 `POST /dev/token?tenant=zenith&role=tenant_admin` (dev profile only)

- **Role:** anyone, but the controller only exists with `@Profile("dev")`, and the API only trusts HS256 tokens when
  `dev-hmac-secret` is set (empty by default in `application.yml`).
- **Response:** `{"access_token": "…", "token_type": "Bearer", "expires_in": 3600, "tenant": "zenith"}`; 400 for a
  role other than `tenant_admin` / `tenant_member`; 404 for an unknown slug.
- **Flow:** `DevTokenController.token()` → `TenantCatalog.findBySlug()` → HS256 JWT with issuer
  `tenantforge-dev`, `tenant_id` and `roles` claims.
- **Why it exists:** Keycloak is the heaviest container; this lets the core stack run on a small laptop without it.

### 5.9 Actuator

`/actuator/health/liveness` and `/readiness` (Kubernetes probes), `/actuator/info`, `/actuator/prometheus`.
Request metrics (`http.server.requests`) carry a `tenant` tag (the slug) from `TenantObservationConvention`, and a
counter `tenantforge.ratelimit.rejected{tenant=…}` counts 429s (`ApiIT.requestMetricsAreTaggedWithTheTenant`).

## 6. Cross-cutting concerns

### 6.1 Tenant isolation, explained plainly

Think of it as a chain of five links. Each one hands the tenant id to the next, and the last one, Postgres, is the
one that actually enforces it.

```mermaid
flowchart LR
  jwt["1 · JWT claim tenant_id<br/>(signed by Keycloak)"] --> ctx["2 · TenantContext<br/>(ThreadLocal, per request<br/>or per queue message)"]
  ctx --> route["3 · TenantRoutingDataSource<br/>pooled or silo database"]
  route --> bind["4 · TenantAwareDataSource<br/>set_config('app.tenant_id')<br/>on every checkout"]
  bind --> rls["5 · Postgres RLS policy<br/>tenant_id = app.tenant_id"]
```

1. **Where the tenant id comes from.** Only the verified JWT (`TenantClaims.tenantId()`, called by
   `TenantResolutionFilter`). The client can't choose it: headers, paths and bodies are ignored. The tenant must exist
   in `catalog.tenants` and be `active`.
2. **Where it is kept during a request.** `TenantContext`, a `ThreadLocal<UUID>`. Set by the filter, cleared in a
   `finally` (servlet threads are reused; `CrossTenantAccessIT.theRequestThreadIsUnboundAfterEveryRequestEvenAFailedOne`).
   Background code uses `TenantContext.runAs(tenantId, work)`, which restores the previous value afterwards.
3. **Which database.** `TenantRoutingDataSource.target()` looks the tenant up: `SILO` → `SiloDataSources.forTenant()`
   (a small Hikari pool created once with `computeIfAbsent`, schema migrated first); otherwise the pooled database.
   No tenant bound → pooled database, where RLS then shows nothing.
4. **The connection-pool tenant setting.** `TenantAwareDataSource` wraps every connection handed out:
   - on checkout it runs `select set_config('app.tenant_id', '<uuid or empty>', false)`;
   - `false` means "for this session", not "for this transaction": with auto-commit, a transaction-local setting would
     vanish right after the `select` that set it;
   - on `close()` (the connection going back to Hikari) it resets the setting to empty, outside a transaction only
     (inside one, the reset could be rolled back);
   - checkout overwrites it anyway, so even a missed reset can't leak a tenant into the next request.
5. **Row-Level Security.** Every `app` table has `ENABLE` + `FORCE ROW LEVEL SECURITY` and the `tenant_isolation`
   policy (section 4). `USING` filters reads, updates and deletes; `WITH CHECK` refuses inserts and updates whose
   `tenant_id` isn't the connection's. The runtime role `tf_app` is not the owner and has `NOBYPASSRLS`, and
   `set row_security = off` is refused for it (`TenantIsolationIT.theRuntimeRoleCannotSwitchRowLevelSecurityOff`).

**Outside the HTTP request:**

- **Queue messages carry the tenant.** `ExportQueue.ExportMessage(exportId, tenantId, kind)` in the body, plus a
  `tenant_id` message attribute. The worker binds it with `TenantContext.runAs()` before any database call, so the
  worker's queries go through links 3 to 5 exactly like the API's.
- **S3** keys start with `tenants/{tenantId}/`; `TenantFileStorage.exportKey()` takes the id from `TenantContext`.
- **The catalog** (`catalogJdbc`) uses the raw pooled data source on purpose: it's platform data, read before a
  tenant is known.

**What the database is trusting.** The application is allowed to call `set_config`, so the database trusts it to set
the right tenant. SQL injection could change it; that's why all SQL is JPA or parameterised `JdbcTemplate`.

### 6.2 Duplicates and idempotency at a glance

| What can be duplicated | What stops a double effect | Test |
|---|---|---|
| Invoice with the same number (retry, double-click, two tabs) | `UNIQUE (tenant_id, number)` → 409 | `ApiIT.duplicateInvoiceNumbersConflictOnlyWithinATenant`, `ApiIT.twoRequestsRacingForTheSameInvoiceNumberGiveOne201AndOne409` |
| Export message delivered again later | status `done` → no-op | `ExportRedeliveryIT` |
| Export message delivered twice at the same time | `SELECT … FOR UPDATE` on the job row, then the `done` check | `ExportConcurrencyIT` |
| Stripe event redelivered | `processed_stripe_events` primary key, inserted in the same transaction as the plan change | `StripeWebhookIT.aRedeliveredEventIsAcknowledgedButAppliedOnce` |
| Stripe events out of order | `billing_event_at` compared in the `UPDATE` | `StripeWebhookIT.anOlderEventArrivingAfterANewerOneDoesNotUndoIt` |
| Two requests creating the same silo pool | `ConcurrentHashMap.computeIfAbsent` in `SiloDataSources` | (by construction) |

`POST /api/exports` itself is not idempotent: two clicks make two export jobs (cheap and harmless, each gets its own
file).

### 6.3 Rate limiting, and what happens when Redis is down

- **Algorithm:** a token bucket per tenant in Redis, key `tf:{tenantId}:ratelimit`, a hash `{tokens, ts}`.
  `scripts/token_bucket.lua` does refill and take in one atomic script: read the bucket, add
  `elapsed_ms × rate / 1000` tokens (capped at `burst`), take 1 if available, write back, set an expiry.
- **Why Lua:** Redis runs a script atomically, so 50 parallel requests from one tenant on 10 API pods can't all read
  "1 token left" and all pass.
- **Why Redis `TIME`:** every pod uses Redis' clock, so pods with skewed clocks agree on the refill.
- **Sizing:** from the plan (`free` 5/s burst 10 … `enterprise` 200/s burst 400). Changing plan via Stripe changes the
  limit on the next request.
- **Answer when empty:** 429 `rate_limited`, `Retry-After` = time until one token is back, rounded up to whole
  seconds, never 0 (`TokenBucketRateLimiterTest.retryAfterIsNeverZeroSeconds`). One tenant flooding doesn't touch
  another tenant's bucket (`RateLimitIT`).
- **Fallback, Redis down:** `TokenBucketRateLimiter.tryAcquire()` catches `DataAccessException`, logs a warning and
  **allows** the request, reporting a full bucket (fail open,
  `TokenBucketRateLimiterTest.redisOutageAllowsTheRequestWithAFullBucketReported`). Trade-off: a Redis outage turns
  off per-tenant fairness instead of taking the whole API down for everyone; the WAF's per-IP rule still applies.

### 6.4 Caching

| What | Where | TTL | Invalidation |
|---|---|---|---|
| Tenant row (`catalog.tenants`) | this pod's memory | 30 s (`tenantforge.cache.local-ttl`) | `TenantCatalog.evict()` on this pod |
| Tenant row | Redis `tf:{tenantId}:config` (JSON) | 5 min (`redis-ttl`) | `evict()` deletes it after a Stripe plan change |
| Plans | this pod's memory | reloaded at most once a minute, or on an unknown code | none needed (rarely change) |

Lookup order in `TenantCatalog.find()`: memory → Redis → Postgres (then written back to Redis and memory). Redis
errors are treated as a cache miss. Tenant **data** (invoices, exports) is never cached. After a plan change, other
pods may serve the old plan for up to 30 s (their memory copy).

### 6.5 Transactions

- Tenant data: `JpaTransactionManager` (primary) over the routed, tenant-bound data source. `@Transactional` on the
  controller methods; `readOnly = true` on the GETs.
- Catalog: a separate `DataSourceTransactionManager` and `catalogTx` on the pooled database, used by
  `StripeWebhookService` so the event id and the plan change commit together.
- `ExportProcessor.markFailed()` is `REQUIRES_NEW` so a failure status is saved even when the work rolled back.
- The SQS send happens in an `afterCommit` callback, never inside the transaction.

### 6.6 Failure handling

| What fails | What the client sees | Why / where |
|---|---|---|
| Redis | nothing: requests allowed, catalog read from Postgres | limiter fails open; catalog treats Redis errors as a miss |
| Pooled Postgres | 503 `store_unavailable` + `Retry-After: 2`, after Hikari's connection timeout (30 s by default) | `ApiErrors.storeUnavailable()`; in filters `Problems.storeUnavailable()` (`StoreUnavailableTest`) |
| One silo database | only that tenant gets 503; others unaffected, also when it is already down the first time the tenant is served (nothing is cached, the next request retries) | separate Hikari pool per silo (`SiloDataSourcesTest`) |
| SQS on `POST /api/exports` | 503, job marked `failed` | `ExportController.request()` + `ExportQueue.sendAfterCommit()` (`ExportQueueIT`) |
| SQS while the worker polls | worker logs and retries every 2 s | `SqsExportWorker.loop()` |
| Worker crashes mid-export | nothing lost: message reappears after the visibility timeout | delete only after success |
| Export keeps failing | job `failed` after 3 receives; DLQ after 5 with an alarm | `SqsExportWorker.handle()`, Terraform redrive policy |
| Keycloak | new logins fail; existing tokens keep working until they expire | the API only needs Keycloak's public keys (cached by the JWT decoder) |
| Stripe webhook can't be applied (DB down) | Stripe gets 503 and retries | event id insert rolls back with the change |

### 6.7 Security summary

- Authentication: Keycloak JWTs (RS256, issuer checked); dev HS256 tokens only when a dev secret is configured.
- Authorization: role checks with `@PreAuthorize`; plan entitlements checked in the controller, not only in the UI.
- Ownership: Postgres RLS (404 for other tenants' ids).
- Webhooks: HMAC signature + 5-minute replay window, constant-time compare.
- Files: private bucket, KMS, tenant-prefixed keys, 15-minute presigned links.
- No secrets in the repo: everything comes from environment variables (Secrets Manager + External Secrets in AWS).

### 6.8 Observability

Every log line carries `[tenant=<slug>]` (MDC) and the trace id; spans are tagged `tenant.id` and `tenant.tier`;
request metrics have a `tenant` tag (slugs, so the tag's cardinality stays in the hundreds). Grafana dashboard:
[`deploy/observability/grafana-tenants-dashboard.json`](deploy/observability/grafana-tenants-dashboard.json).

## 7. Run it and test it

Needs Docker. Core mode needs about 1.2 GB of RAM, full mode about 2 GB.

```bash
# core: Postgres, Redis, LocalStack (SQS + S3), API, worker
docker compose -f deploy/docker-compose.yml up --build

# in another terminal: walks through every guarantee against the running stack
scripts/demo.sh
```

Core mode uses development tokens from `POST /dev/token` (only in the `dev` profile), so Keycloak is optional:

```bash
TOKEN=$(curl -s -X POST "localhost:8081/dev/token?tenant=zenith" | jq -r .access_token)
curl -s localhost:8081/api/me -H "Authorization: Bearer $TOKEN" | jq
curl -s localhost:8081/api/invoices -H "Authorization: Bearer $TOKEN" | jq
curl -s -X POST localhost:8081/api/invoices -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
     -d '{"number":"ZEN-002","customer":"Kite Labs","amountCents":99000,"currency":"USD"}' | jq
curl -s -X POST localhost:8081/api/exports -H "Authorization: Bearer $TOKEN" | jq   # pro plan: allowed
```

Demo tenants: **acme** (free, pooled), **zenith** (pro, pooled), **orbit** (enterprise, silo database `silo_orbit`).

**Full mode** adds Keycloak and the dashboard:

```bash
docker compose -f deploy/docker-compose.yml --profile full up --build
# http://localhost:3000 · users alice (acme admin), bob (acme member), zara (zenith admin), omar (orbit admin) · password: demo
```

**Billing:** `scripts/send-test-webhook.sh <tenant-uuid> pro_monthly` sends a correctly signed subscription event.
With a Stripe account, `stripe listen --forward-to localhost:8081/webhooks/stripe` forwards real test events
(set `STRIPE_WEBHOOK_SECRET` to the secret it prints).

**Tests:** `cd api && mvn verify` runs 16 unit tests (`*Test`, Surefire) and 47 integration tests (`*IT`, Failsafe)
against real Postgres 16, Redis 7, LocalStack and Keycloak containers started by Testcontainers. CI also boots the
whole stack with Docker Compose and runs `scripts/demo.sh`, builds the Next.js app, validates the Kubernetes manifests
(kubeconform) and the Terraform (`terraform validate`), and publishes images to GHCR.

**Which test proves which claim**

| Claim | Test |
|---|---|
| A query with no tenant filter only sees its own tenant's rows | `TenantIsolationIT.queriesWithNoTenantFilterStillOnlySeeTheirOwnTenant` |
| With no tenant bound, nothing is visible | `TenantIsolationIT.withNoTenantBoundNothingIsVisible` |
| Postgres rejects a row forged for another tenant | `TenantIsolationIT.theDatabaseRejectsARowForgedForAnotherTenant` |
| The runtime role can't switch RLS off | `TenantIsolationIT.theRuntimeRoleCannotSwitchRowLevelSecurityOff` |
| Pooled connections are unbound when returned | `TenantIsolationIT.connectionsAreUnboundWhenTheyGoBackToThePool` |
| Silo tenants' rows live in their own database | `TenantIsolationIT.siloTenantRowsLiveInTheirOwnDatabase`, `CrossTenantAccessIT.pooledAndSiloTenantsNeverSeeEachOther` |
| Unfiltered `UPDATE`/`DELETE` never reach another tenant; rows can't be moved to another tenant | `CrossTenantAccessIT.updatesAndDeletesWithNoWhereClauseNeverReachAnotherTenant`, `.aRowCannotBeHandedOverToAnotherTenant` |
| Every `app` table has forced RLS and a tenant policy, pooled and silo | `CrossTenantAccessIT.everyTenantTableForcesRowLevelSecurityInPooledAndSiloDatabases` |
| Only the token decides the tenant | `CrossTenantAccessIT.tenantNamedInTheBodyOrAHeaderIsIgnoredOnlyTheTokenCounts` |
| The request thread is unbound after every request | `CrossTenantAccessIT.theRequestThreadIsUnboundAfterEveryRequestEvenAFailedOne` |
| Concurrent mixed-tenant work on one pool never mixes rows | `CrossTenantAccessIT.concurrentWorkForDifferentTenantsOnTheSharedPoolNeverMixesRows` |
| 401 without a token, 403 without exactly one tenant, 403 for suspended/unknown tenants | `ApiIT.requestsWithoutATokenAreUnauthorized`, `.aTokenWithoutExactlyOneTenantIsForbidden`, `.suspendedOrUnknownTenantsAreForbidden` |
| Another tenant's invoice / export is a 404 | `ApiIT.anotherTenantsInvoiceIdIsA404`, `CrossTenantAccessIT.anotherTenantsExportIsA404OverHttp` |
| Duplicate invoice numbers conflict per tenant, also when racing | `ApiIT.duplicateInvoiceNumbersConflictOnlyWithinATenant`, `ApiIT.twoRequestsRacingForTheSameInvoiceNumberGiveOne201AndOne409` |
| Exports need the admin role and a plan with exports | `ApiIT.exportsNeedTheAdminRoleAndAPlanThatIncludesThem`, `KeycloakRealmIT.aMemberTokenCannotUseAdminOnlyEndpoints` |
| An export runs off the request path and contains only that tenant's rows | `ExportWorkerIT` |
| A worker started without `EXPORT_QUEUE_URL` fails at startup instead of polling nothing | `SqsExportWorkerTest` |
| The queue message carries the tenant; SQS down gives 503 and a failed job | `ExportQueueIT` |
| A redelivered or concurrently duplicated export message does the work once | `ExportRedeliveryIT`, `ExportConcurrencyIT` |
| A queue message naming another tenant's job can't run it | `CrossTenantAccessIT.aQueueMessageNamingAnotherTenantsJobCannotRunIt` |
| A flooding tenant gets 429 + Retry-After, others don't | `RateLimitIT` |
| Redis down → limiter fails open; Retry-After never 0; buckets keyed per tenant | `TokenBucketRateLimiterTest` |
| Rate-limit headers on every response | `ApiIT.responsesCarryRateLimitHeaders` |
| Postgres down → 503 + Retry-After, not 500; a silo unreachable on first use is a resource failure too | `StoreUnavailableTest`, `SiloDataSourcesTest` |
| User-typed CSV cells can't run as spreadsheet formulas (a leading `=`, `+`, `-`, `@`, tab or carriage return gets a `'` prefix) | `CsvCellTest` |
| Stripe: upgrade changes limits, redelivery applied once, cancel drops to free, late older events skipped, forged/stale signatures rejected | `StripeWebhookIT`, `StripeSignatureVerifierTest` |
| Real Keycloak tokens carry tenant and roles; tampered tokens rejected; bring-your-own IdP | `KeycloakRealmIT` |
| Pooled and silo databases run the same migrations; the expand step keeps old writers working | `MigrationsIT` |
| Request metrics are tagged with the tenant | `ApiIT.requestMetricsAreTaggedWithTheTenant` |

## 8. Not implemented and known limits

- **Not deployed.** The AWS infrastructure is written and validated in CI (`terraform validate`, kubeconform) but has
  not been applied to a live AWS account, so there is no public deployment.
- **No tenant admin API.** Tenants are created and suspended in `catalog.tenants` directly (or by `DemoData`); plans
  change only through Stripe. A suspension made in SQL is not evicted from the caches, so it takes effect within
  30 s (memory) to 5 min (Redis).
- **Invoices are create-and-read only:** no update, delete or status change endpoints, and the lists are fixed
  "latest 100" / "latest 20" with no paging.
- **No `Idempotency-Key` header.** Invoice creation is protected by the unique number; `POST /api/exports` twice makes
  two jobs.
- **Exports are built in memory** (one `StringBuilder`), fine for thousands of invoices, not for millions; a big
  tenant would need a streamed multipart upload. The `running` status is set in the same transaction as `done`, so readers only see
  `queued` → `done`.
- **Export row lock is held for the whole export**, so the SQS visibility timeout (300 s) must stay longer than the
  slowest export, or a redelivered copy waits on the lock instead of running.
- **Rate limiting has no fallback limiter**: during a Redis outage there is no per-tenant limit at all, only the
  WAF's per-IP rule.
- **Plan changes reach other pods within 30 s** (their in-memory catalog copy); if Redis was down when the change was
  evicted, the stale Redis copy can live up to 5 minutes.
- **Silo pools are only closed at shutdown**, and moving a tenant's data between the pooled and a silo database is a
  manual job (no tooling).
- **The database trusts the application** to set `app.tenant_id` (see 6.1), and `TenantContext` is a `ThreadLocal`:
  new async code must wrap its work in `TenantContext.runAs(...)`, or it sees no rows (never the wrong rows).

## Algorithms used

Every row names the real class and method that runs it (grep the name to jump there). Java is under `api/src/main/java/dev/mahindra/tenantforge`.

| Algorithm / technique | Where (class.method) | Why this one | Alternatives, best to worst for this case | Complexity |
|---|---|---|---|---|
| Token bucket rate limit per tenant, refill + spend in one Redis Lua script; plan decides capacity | `TokenBucketRateLimiter.tryAcquire` running `resources/scripts/token_bucket.lua`, called by `TenantRateLimitFilter` | Bursts allowed up to the plan size, smooth average; atomic across all pods | Token bucket in Lua > sliding window log (exact, more memory per tenant) > fixed window (edge bursts) > per-pod limit (limit x pods) | O(1) per request |
| Fail open when Redis is down | `TokenBucketRateLimiter.tryAcquire` (catch, log, allow) | A cache outage should not take the whole API down | Fail open (availability) > fail closed (safer, full outage) | O(1) |
| Tenant isolation by Postgres Row-Level Security, tenant id set per connection (`set_config('app.tenant_id', ...)`) | `TenantAwareDataSource.bind` / `TenantAwareDataSource.setTenant`, policies in `db/tenant/V1__invoices_and_exports.sql`; tenant from `TenantResolutionFilter` into `TenantContext` (`ThreadLocal`) | The DB itself hides other tenants' rows, so a missing `WHERE tenant_id` cannot leak data | RLS > `WHERE tenant_id = ?` in every query (one forgotten filter = leak) > schema per tenant (many schemas to migrate) | O(1) per connection |
| Routing: pooled DB vs silo DB per tenant (pool created once per silo) | `TenantRoutingDataSource.getConnection`, `SiloDataSources.forTenant` (`ConcurrentHashMap.computeIfAbsent`) | Big tenants get their own database; `computeIfAbsent` makes sure two first requests build one pool | Hybrid pool/silo > all pooled (noisy neighbours) > all silo (costly at many tenants) | O(1) lookup |
| Two-level cache-aside for tenant lookups: pod memory with TTL -> Redis with TTL -> Postgres; explicit evict on change | `TenantCatalog.find`, `TenantCatalog.fromRedis`, `TenantCatalog.fromDatabase`, `TenantCatalog.evict` | Every request needs the tenant; memory hit avoids a network hop, Redis shares across pods | Memory + Redis > Redis only (hop per request) > DB every request (load) | O(1) hit |
| Webhook signature: HMAC-SHA256 over `timestamp.payload`, constant-time compare, timestamp tolerance window | `StripeSignatureVerifier.verify`, `StripeSignatureVerifier.sign` (`MessageDigest.isEqual`, `tolerance`) | Proves Stripe sent it; tolerance blocks replay of an old captured request | HMAC + tolerance (Stripe's scheme) > HMAC only (replayable) > IP allow-list (brittle) | O(payload size) |
| Idempotent webhook: `insert into processed_stripe_events ... on conflict (event_id) do nothing` | `StripeWebhookService.handle` | Stripe retries deliveries; a duplicate inserts 0 rows and is skipped, atomically | Unique event id + ON CONFLICT > select-then-insert (race) > none (plan applied twice) | O(log n) |
| Out-of-order event guard (only apply if event is newer than `billing_event_at`) | `TenantCatalog.updatePlan` from `StripeWebhookService.applySubscription` | Stripe does not guarantee order; an older event cannot overwrite a newer plan | Compare event time in the UPDATE > apply in arrival order (stale wins) | O(1) |
| Upsert / insert-if-absent with ON CONFLICT | `TenantCatalog.upsert`, `TenantCatalog.insertIfAbsent` | One statement, no race between check and insert | ON CONFLICT > check-then-insert (race) | O(log n) |
| Send to queue only after the DB commit | `ExportQueue.sendAfterCommit` (`afterCommit` hook), `ExportQueue.sendOrReport` | The worker never gets a message for a row that rolled back | After-commit send (simple) > transactional outbox (no lost message if the pod dies right after commit) > send inside the transaction (ghost messages) | O(1) |
| SQS worker: at-least-once, delete on success, retry by visibility timeout, give up after `maxReceives` | `SqsExportWorker.loop`, `SqsExportWorker.delete`, `ExportProcessor.markFailed` | Crash-safe, with a hard stop for jobs that keep failing | Receive-count cap > retry forever (poison loops) > delete on receive (lost jobs) | O(1) per message |
| Pessimistic lock on the export row before processing | `ExportRepository.lockById` (`PESSIMISTIC_WRITE`) in `ExportProcessor.run` | A redelivered message cannot build the same export twice at the same time | Row lock > optimistic `@Version` (needs retry) > none (double work) | O(1) |
| Streaming export (JPA `Stream`, CSV row by row) | `InvoiceRepository.streamAllByOrderByIssuedOnAscNumberAsc` in `ExportProcessor.run`, `ExportProcessor.csvLine` | Memory stays flat whatever the invoice count | Stream > load whole list (OOM on big tenants) > offset pages (slower, can skip rows if data changes) | O(n) time, O(1) memory |
| Short-lived presigned S3 URLs | `TenantFileStorage.downloadUrl` (`presignGetObject`, `presignTtl`) | Client downloads straight from S3; link expires | Presigned URL > stream file through the API (load on pods) > public bucket (leak) | O(1) |
| HMAC-signed dev JWTs (HS256); production uses issuer JWKS | `DevTokenController` (`NimbusJwtEncoder`), `SecurityConfig` | Local testing without Keycloak; real tokens verified by public key | JWKS (RS256) in prod > shared HMAC secret (fine for dev only) | O(token size) |
| Top-N lists (`findTop20ByOrderByCreatedAtDesc`, `findTop100...`) | `ExportRepository`, `InvoiceRepository` | Bounded result for dashboards, no paging state | Top-N > offset paging (page numbers) > keyset (best for deep scroll) | O(N) with an index on created_at |

Concepts explained in depth: ARGOD2213/system-design (private), docs/03-rate-limiting.md, docs/05-resilience.md, docs/06-caching.md, docs/12-concurrency-and-locking.md, docs/13-idempotency.md, docs/15-messaging-and-queues.md

## 9. Deploy to AWS

Infrastructure is Terraform in [`infra/terraform`](infra/terraform); workloads are Kustomize in [`k8s`](k8s),
synced by Argo CD.

| Terraform creates | Notes |
|---|---|
| VPC across 3 AZs | public (ALB, NAT), private (EKS), isolated database and cache subnets; S3 gateway endpoint |
| EKS + managed nodes | access entries, IRSA for the API, worker, KEDA, External Secrets, OTel collector, LB controller |
| Aurora PostgreSQL 16 (Serverless v2) | pooled cluster with a reader; one more cluster per entry in `silo_tenants`; TLS forced, KMS, 14-day backups |
| ElastiCache Redis 7 | TLS in transit, AUTH token, KMS at rest, Multi-AZ failover |
| SQS export queue + DLQ | redrive after 5 receives, CloudWatch alarm when the DLQ is not empty |
| S3 tenant bucket + KMS key | public access blocked, TLS-only and KMS-only bucket policy, versioned |
| AWS WAF | managed common + bad-input rules, per-IP flood guard; attached to the ALB by the Ingress |
| Secrets Manager | one secret with generated DB, Redis, NextAuth and Keycloak credentials |
| CloudFront (optional) | caches `/_next/static/*` in front of the web app |

```bash
cd infra/terraform
cp backend.hcl.example backend.hcl && cp example.tfvars prod.tfvars   # edit both
terraform init -backend-config=backend.hcl
terraform apply -var-file=prod.tfvars
$(terraform output -raw configure_kubectl)
```

Then, once per cluster:

1. Helm-install the add-ons with the IRSA roles from `terraform output irsa_role_arns`: AWS Load Balancer
   Controller, KEDA (operator role), External Secrets Operator, Argo CD, and the OpenTelemetry Collector with
   [`deploy/observability/otel-collector-values.yaml`](deploy/observability/otel-collector-values.yaml).
2. `kubectl apply -f deploy/cluster/cluster-secret-store.yaml`
3. `infra/scripts/bootstrap-db.sh` creates the `tf_owner` / `tf_app` / `keycloak` roles and databases (run it again
   with a tenant slug for each silo cluster). The app runs its migrations on startup.
4. Fill the placeholders in `k8s/base` (account id, hosts, certificate) from `terraform output app_config`,
   `irsa_role_arns` and `waf_acl_arn`, then `kubectl apply -f argocd/application.yaml`. Argo CD syncs
   `k8s/overlays/prod` from `main`.
5. Import the realm into Keycloak without the demo users, point the clients at your hosts, and set
   `STRIPE_WEBHOOK_SECRET` in Secrets Manager to the signing secret of a Stripe endpoint for
   `https://api.<your-domain>/webhooks/stripe`.
6. Import [`deploy/observability/grafana-tenants-dashboard.json`](deploy/observability/grafana-tenants-dashboard.json)
   into Grafana (Prometheus data source).

> **Status:** the application, its tests and the local stack run in CI on every push. The AWS infrastructure is
> written and validated (`terraform validate`, kubeconform) but has not been applied to a live AWS account, so there
> is no public deployment.

---

More: [docs/INTERVIEW-NOTES.md](docs/INTERVIEW-NOTES.md) (short Q&A), [docs/migrations.md](docs/migrations.md),
ADRs: [0001 RLS tenant isolation](docs/adr/0001-rls-tenant-isolation.md),
[0002 pool then silo](docs/adr/0002-pool-then-silo.md), [0003 Stripe as source of truth](docs/adr/0003-stripe-source-of-truth.md).

Built by **Chintala Mahindra** · [portfolio](https://main-hub-mu.vercel.app)
