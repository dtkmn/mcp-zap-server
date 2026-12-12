---
title: "Scan History Ledger"
editUrl: false
description: "Queryable scan, queue, and report evidence for release handoff and operations."
---

# Scan History Ledger

The scan history ledger is the shared evidence trail for the gateway. It answers
the operator question: what scan or report evidence exists, when was it created,
what target did it relate to, and which backend reference can be used to trace it?

## What Is Recorded

The shared core records three evidence shapes:

| Evidence type | Source | Notes |
| --- | --- | --- |
| `scan_job` | Durable queue state from `scan_jobs` | Includes queued, running, succeeded, failed, and cancelled queue jobs. |
| `scan_run` | Retained direct-start history | Historical active scan, traditional Spider, AJAX Spider, and Client Spider start records remain readable. New scan requests use the queue. |
| `report_artifact` | Generated report artifacts | Captures report path, media type, target scope, client, and workspace. |

This does not change the normal MCP client setup. Clients call `/mcp` and
the scan and report tools. These query tools expose the ledger:

- `zap_scan_history_list`
- `zap_scan_history_get`
- `zap_scan_history_export`
- `zap_scan_history_release_evidence`
- `zap_scan_history_customer_handoff`

All five use the existing `zap:scan:read` scope.

[Client Spider](../../scanning/client-spider/) entries use operation kind `client_spider` and record whether a ZAP user was supplied. That authentication flag describes the requested configuration; it does not prove successful login. A retained `scan_run` records the start, not completion. For queued Client Spider jobs, `SUCCEEDED` with `crawlOutcome: unknown` means ZAP reported the crawl stopped, not that every page was reached. Verify discovered traffic and protected responses separately.

## Storage Backends

The ledger uses the same database as the job queue. On a local
SQLite installation, `scan-jobs.sqlite` stores jobs in `scan_jobs` and report
metadata in `scan_history_entries`. Both survive an MCP restart. Report files
stay at their recorded locations.

Activate the `postgres` Spring profile to use PostgreSQL. Jobs and history share
one connection. The database user needs permission to read and write both tables.

```yaml
spring:
  profiles:
    active: postgres
zap:
  scan:
    jobs:
      store:
        postgres:
          url: jdbc:postgresql://postgres:5432/mcp_zap
          username: mcp
          password: ${POSTGRES_PASSWORD}
    history:
      retention-days: 180
      max-list-entries: 50
      max-export-entries: 500
      postgres:
        table-name: scan_history_entries
```

Environment variables:

```bash
ZAP_SCAN_HISTORY_RETENTION_DAYS=180
ZAP_SCAN_HISTORY_MAX_LIST_ENTRIES=50
ZAP_SCAN_HISTORY_MAX_EXPORT_ENTRIES=500
ZAP_SCAN_HISTORY_POSTGRES_TABLE_NAME=scan_history_entries
```

### Upgrading from a separate history database

If you used `ZAP_SCAN_HISTORY_BACKEND` or a dedicated PostgreSQL history
connection, remove those settings during the upgrade. If the old ledger lived
in a different database, preserve it and copy the entries you want to keep
into the job database before switching. Preserve their ledger IDs, workspace
IDs and recorded times so existing history lookups still work. Verify a known
entry with `zap_scan_history_get` after the switch.

MCP reports an error if it cannot save a history entry. A generated report
file can already exist even if saving its ledger entry fails.

## Retention And Export

`retention-days` controls how long dedicated ledger entries are kept. A value of
`0` disables automatic pruning. Queue-backed `scan_job` entries are projected
from the durable queue table, so queue retention is controlled by the queue state
policy and database maintenance around `scan_jobs`.

Use `zap_scan_history_export` to produce a bounded JSON evidence snapshot for:

- release sign-off
- pilot handoff
- incident review
- upgrade and rollback comparison

Use `zap_scan_history_release_evidence` when the reviewer needs a handoff-ready
internal bundle rather than a raw ledger slice. It includes the bounded entries
plus:

- release or pilot label
- summary counts by evidence type and status
- target coverage
- first/last recorded timestamps
- warnings when scan evidence, report artifacts, non-terminal included queue
  jobs, or export-limit headroom need reviewer attention

Use `zap_scan_history_customer_handoff` for the external package. It generates a
customer-safe Markdown summary that omits raw ledger IDs, backend references,
workspace/client IDs, artifact paths, idempotency keys, and raw metadata. Attach
reviewed report files separately; do not hand raw ledger JSON to a customer
unless it has been explicitly reviewed and redacted.

The customer handoff includes an acceptance checklist for the evidence window:
scan evidence present, report evidence present, at least one target with both
scan and report evidence, terminal queued scan evidence, no direct-only scan
targets, no unfinished queued scans, non-empty selection, and no export-limit
truncation risk. It also prints the customer-safe redaction contract so the
reviewer can confirm that internal selectors and raw ledger fields are not part
of the external package.

Do not treat the export as a full compliance data warehouse. It is a compact
gateway evidence snapshot. Extensions can add longer retention, tenant-specific
exports, reporting overlays, and review workflows on top of the same shared
ledger contracts.

## Access Boundary

The shared core exposes `ScanHistoryAccessBoundary` for extensions that need to
filter history visibility. Queue-job history also respects the existing
`ScanJobAccessBoundary`. This lets overlays add tenant-aware visibility without
forking the shared ledger implementation.

## Operator Checks

Before relying on the ledger for release evidence:

1. Verify that `scan_history_entries` exists in the job database. MCP migrates
   it at startup by default. If you manage PostgreSQL migrations externally,
   apply them before starting MCP.
2. Confirm `zap_scan_history_list` returns queue jobs after a scan.
3. When upgrading, confirm retained `scan_run` history remains readable without treating it as completion evidence.
4. Generate a report and confirm a `report_artifact` entry appears.
5. Export `zap_scan_history_release_evidence` and attach it to the release or
   pilot handoff record.
6. Generate `zap_scan_history_customer_handoff` for the external package when a
   customer, design partner, or pilot reviewer needs a readable summary.

For the exact handoff sequence and sign-off template, use
[Release Evidence Handoff Runbook](../release-evidence-handoff-runbook/).
