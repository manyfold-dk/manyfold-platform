# accounting-mcp

Quarkus service that fronts two accounting APIs for one organisation and exposes them to
Cowork/Claude as an OAuth 2.1 MCP connector: [Dinero](https://dinero.dk), for reads and named
writes, and e-conomic, for reads only. See ADR-0043 (not yet published).

## Table of Contents

- [Architecture](#architecture)
- [Endpoints](#endpoints)
- [MCP tools](#mcp-tools)
- [Purchase role](#purchase-role)
- [Receipt ingestion](#receipt-ingestion)
- [Counts](#counts)
- [Configuration](#configuration)
- [Local development](#local-development)
- [Guardrails](#guardrails)
- [Live verification](#live-verification)

## Architecture

Four front doors over one in-process integration layer:

- **MCP connector** `/mcp` (Streamable HTTP) -- the agent front door for Cowork/Claude.
- **REST passthrough** `/api/integrations/<vendor>/**` -- GET/HEAD only, kept internal for now.
- **Receipt upload** `/api/integrations/dinero/files` -- named multipart write resource, exposed
  publicly but bearer- and writer-gated.
- **Counts** `/api/counts` -- two numbers for a status screen, behind a role of its own. It reads
  through `DineroProxyClient` directly, not through the gateway.

The MCP read tool and REST passthrough delegate to `IntegrationGateway`, which owns the generic
read guardrails (role gate, vendor allowlist, read-only method policy, audit). The upload resource
does not relax that read-only gateway: like MCP writes, it goes directly through
`IntegrationWriteExecutor` (atomic idempotency ledger + audit) to a named `DineroWriter` operation.
Per-vendor credential injection and host pinning live in one `VendorProxy` bean per vendor:
`DineroProxyClient` (vendor key `dinero`) and `EconomicProxyClient` (vendor key `economic`).
e-conomic has no writer and no write tool.

## Endpoints

| Path | Purpose | Auth |
|------|---------|------|
| `/mcp`, `/mcp/*` | MCP Streamable HTTP transport | Bearer (OIDC `mcp` tenant, `aud=accounting-mcp`) |
| `/.well-known/oauth-protected-resource/mcp` | RFC 9728 protected-resource metadata | Public |
| `/api/integrations/<vendor>/**` | REST read passthrough (GET/HEAD); `<vendor>` is `dinero` or `economic` | Bearer (default OIDC tenant) |
| `POST /api/integrations/dinero/files` | Multipart receipt upload (`file` part) | Bearer (`aud=accounting-mcp`) + `integration-writer` |
| `GET /api/counts` | [Two numbers](#counts) for a status screen | Bearer (default OIDC tenant, `aud=accounting-mcp`) + `accounting-counts-reader` |
| `/q/health/live`, `/q/health/ready` | Health probes | Public |
| `/q/metrics` | Prometheus metrics | Public |

## MCP tools

- `integration_get(service, path, query)` -- read-only passthrough to either vendor (gated on
  `integration-reader`; the [purchase role](#purchase-role) opens a few reads); `service` is
  `dinero` or `economic`. For Dinero, the `{organizationId}` placeholder in `path` is substituted
  with the configured FirmaId server-side. For e-conomic, nothing is substituted, and the query
  pages with `skippages` and `pagesize`. JSON and other text come back as text. A file comes back
  whole, as base64 with its content type: a PNG, JPEG, GIF or WebP as image content, any other file
  as an embedded resource. `v1/{organizationId}/files/<FileGuid>` reads one file of Dinero's archive.
- Named write tools (gated on `integration-writer`) -- `dinero_upsert_contact`,
  `dinero_create_invoice_draft`, `dinero_book_invoice`, `dinero_create_purchase_voucher`,
  `dinero_create_manual_voucher`, `dinero_book_purchase_voucher`, and
  `dinero_register_purchase_payment`. The [purchase role](#purchase-role) opens two of them.

The purchase lifecycle is:

1. Upload each receipt with `./scripts/dinero-upload.sh`; retain the printed `FileGuid`.
2. Call `dinero_create_purchase_voucher` and put that guid in the body's `FileGuid` field.
   `PurchaseType` is required. Foreign-currency purchases must be `credit`; do not set `CurrencyKey`
   for `cash` purchases, and use `RegionKey` only for `cash` purchases.
3. Call `dinero_book_purchase_voucher` with the draft guid and its own-currency
   `VoucherTotals[Type=Total].Total`. Booking is irreversible; correction uses a credit note.
4. For a credit purchase, call `dinero_register_purchase_payment` with Dinero's documented payment
   body. `Amount` and `expected_amount` are DKK; foreign-currency payments also carry
   `AmountInForeignCurrency` so Dinero can calculate the rate difference.

A receipt can only be attached while the voucher is a draft. Dinero's API changes no booked purchase
voucher, so a receipt that is missing there is attached by hand in Dinero.

## Purchase role

The realm role `accounting-purchase-booker` is for a program that books receipts by itself. The
service enforces its limits, so a fault in the program cannot go past them.

| The role may | Limits |
|---|---|
| Read the file list, the ledger (`entries`, `entries/changes`) and purchase vouchers with `integration_get` | Dinero only, with the `{organizationId}` placeholder in `path` and filters in `query`. It reads no file's content |
| Create a purchase draft with `dinero_create_purchase_voucher` | A `credit` purchase with its receipt (`FileGuid`) and every line above zero, with a total of at most the highest amount for its currency |
| Book a purchase draft with `dinero_book_purchase_voucher` | Only a draft that the same subject created through this service. The limits above are checked again on the live draft |

Everything else answers 403: sales invoices, manual vouchers, payments, contacts, uploads and every
other read. The service deletes a new draft that turns out to be outside the limits.

- `PURCHASE_BOOKER_MAX_TOTALS` sets the highest amounts. The role can draft and book nothing in a
  currency without one.
- The limit is for one purchase. There is no limit on the number of purchases, and the service does
  not check which account a line is booked on.
- `integration-writer` lifts the limits. Never give both roles to the program.

## Receipt ingestion

The uploader is an operator script of the instance repository -- the private repository that
holds an installation's configuration and credentials -- because it reads that installation's
agent credentials. Run it from that repository's root with one or more PDF, PNG, or JPEG
receipts:

```bash
./scripts/dinero-upload.sh ~/path/to/receipt.pdf [more-receipts ...]
```

The script reads the agent credentials through the installation's credential helper (see the
[runbooks README](../../docs/runbooks/README.md#prerequisites)), performs the Keycloak
password-grant token exchange as `claude-agent`, and uploads each file as multipart form part
`file`. It derives a stable
idempotency key from the file's SHA-256 digest, so retrying the same bytes does not create a second
vendor upload. `ACCOUNTING_MCP_URL` overrides the script's default service URL.

Successful output contains no receipt bytes or credentials -- one line per file only:

```text
receipt.pdf 00000000-0000-0000-0000-000000000000
```

The receipt byte path is disk -> uploader -> accounting-mcp -> Dinero. The agent only consumes the
returned `FileGuid`, which it can bind with `dinero_create_purchase_voucher`.

## Counts

`GET /api/counts` answers two numbers from Dinero, and no name, amount or id:

```json
{
  "unpaidInvoices": { "count": 3, "asOf": "2026-01-31T10:00:00Z", "reason": null },
  "receiptsWithoutVoucher": {
    "count": null, "asOf": "2026-01-31T10:00:00Z", "reason": "vendor-unavailable", "windowDays": 90
  }
}
```

- `unpaidInvoices` counts the sales invoices with the status Booked or Overdue.
- `receiptsWithoutVoucher` counts the files uploaded in the last `windowDays` days that no voucher
  uses. It is not the number of vouchers to book: Dinero has no call that lists draft vouchers. A
  second copy of a receipt counts, also when the voucher has the first one.
- `count` is `null` when the number could not be read, never 0, and `reason` says why:
  `not-configured`, `rate-limited` or `vendor-unavailable`. The status stays 200.
- `asOf` is when the read ended, or was given up. The service keeps a count for 15 minutes and a
  failure for one minute, so a caller may poll.
- A call waits at most 6 seconds for Dinero and then answers without the missing number. The read
  goes on, and a later call gets its result.

The realm role `accounting-counts-reader` opens this call and no other, and no other role opens it.

## Configuration

Credentials come from the environment (12-factor); blank keeps the service inert (503):

| Env var | Purpose |
|---------|---------|
| `DINERO_CLIENT_ID` / `DINERO_CLIENT_SECRET` | Personal-integration client credentials (Basic auth) |
| `DINERO_API_KEY` | Organization API key (password grant username + password) |
| `DINERO_ORGANIZATION_ID` | OrganizationId / FirmaId of the organisation |
| `DINERO_BASE_URL` / `DINERO_AUTH_URL` | Overridable API base + token endpoint |
| `ECONOMIC_APP_SECRET_TOKEN` / `ECONOMIC_AGREEMENT_GRANT_TOKEN` | e-conomic app secret token and agreement grant token, sent as `X-AppSecretToken` / `X-AgreementGrantToken`. In the Deployment both are optional references to the Secret `economic-credentials`: without it the pod starts and e-conomic stays inert |
| `ECONOMIC_BASE_URL` | Overridable e-conomic API base (default `https://restapi.e-conomic.com`) |
| `COUNTS_RECEIPT_WINDOW_DAYS` | How many days back `/api/counts` counts receipts without a voucher (default 90) |
| `PURCHASE_BOOKER_MAX_TOTALS` | The highest total of one purchase per currency for the [purchase role](#purchase-role), such as `DKK=1000,EUR=100` (default blank: none allowed). A malformed value stops the start |
| `DB_URL`, or in production `DB_HOST` / `DB_NAME` / `DB_PORT` (5432); `DB_USERNAME` / `DB_PASSWORD` | Postgres for the write ledger. Dev mode reads `DB_URL` only; unset, Dev Services start a database |
| `OIDC_AUTH_SERVER_URL` / `MCP_TOKEN_AUDIENCE` | Keycloak realm + MCP audience |

## Local development

```bash
cd apps/accounting-mcp
mvn quarkus:dev          # OIDC disabled in %dev; a config identity holds both integration roles, neither the counts role nor the purchase role
mvn verify               # tests, Checkstyle and the format check (google-java-format)
mvn spotless:apply       # format; verify only checks
```

The service reads the Dinero credentials (`DINERO_*`) and the e-conomic tokens (`ECONOMIC_*`)
from its environment, as the [Configuration](#configuration) table lists. Start
`mvn quarkus:dev` with them in its environment; the installation's credential helper or a local
env file can provide them. The write ledger needs a Postgres (Quarkus Dev Services starts one
automatically when Docker is available).

## Guardrails

Read-only reads (GET/HEAD), named write allowlist (no generic write), idempotency key on every
write, `expectedTotal` guard on voucher creation and before booking (creation reads the draft back
and deletes it + 409s on mismatch, so a silent-wrong-value draft is never stranded), durable audit
ledger, host-pinned upstream, response size cap, a rate limit per vendor (below Dinero's 60
req/min; 30 req/min for e-conomic, our own conservative cap), and server-side credential injection
(tokens never reach the client).

A write whose outcome at the vendor is unknown -- a 5xx, a 2xx whose answer cannot be read, a
connection lost after sending, a created draft that cannot be read back or removed -- is never
marked failed: its ledger row stays PENDING, so a retry with the same key answers 409 instead of
posting a second financial document. The caller is told to reconcile with the vendor. Only a
vendor 4xx, a local refusal or a connection that never opened counts as a clean failure a retry
may repeat. An upload's idempotency key binds its bytes and its claimed name and type.

### Single replica is a correctness constraint, not a capacity choice

`DineroRateLimiter` is one shared in-JVM sliding-window limit (55 calls in any 60 seconds) covering **both** the
read proxy and the writer, sized against Dinero's 60 req/min personal-integration cap. It holds no
shared state, so the cap is **per replica**: running two pods means 110 req/min and Dinero starts
returning 429 under load. Nothing detects this at deploy time. The e-conomic read proxy has its
own in-JVM limit (30 calls in any 60 seconds), which doubles the same way.

So `replicas` stays **1** and there is **no HPA**. Scaling out requires moving both limiters to
shared state (Redis, or the existing in-namespace Postgres) first. For reference, the busiest
Dinero session to date (2026-08-02, a full expense backlog) peaked at ~18 tool calls -- roughly
25-30 vendor requests, since creation and booking each make two -- in a 60s window, about half the
cap.
Headroom is not the constraint; correctness of the cap is.

## Live verification

Unit tests mock Dinero and therefore cannot catch "the vendor silently ignores this field"
(see BEST-PRACTICES.md, Vendor Integrations). After any change to the write path, run the live
end-to-end harness, an operator script in the instance repository, before handing back:

```bash
./scripts/verify-dinero-mcp.sh   # from the instance repository's root
```

It runs the whole receipt->voucher lifecycle against the production org using a pre-verified real
invoice fixture, asserts read-back semantics (exact byte count, own-currency totals, guard 409s,
no stranded drafts, exact MCP tool surface), stops at the first failure, and books the fixture
invoice only after the read-back proves the draft total. Requires the Dinero credentials
(`DINERO_*`) and the agent Keycloak login from the installation's credential helper. The payment
leg needs an optional second fixture.

The authoritative Dinero request models come from the machine-readable spec at
`https://api.dinero.dk/openapi/v1/swagger.json` -- never guess field names from the rendered docs;
the create-line amount field is `Amount` (read-model names are silently discarded).
