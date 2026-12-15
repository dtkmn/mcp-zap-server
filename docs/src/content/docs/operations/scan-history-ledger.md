---
title: "Scan History Ledger"
editUrl: false
description: "Queryable scan, queue, and report evidence for release handoff and operations."
---

# Scan History Ledger

In v0.19.0, scan jobs and report history use the same database. The ledger
shows when each entry was recorded, its target and the reference you can use
to trace it. Read the [upgrade guide](../../releases/0.19.0/) before changing
storage.

## What Is Recorded

The ledger records three types of evidence.

| Evidence type | Source | Notes |
| --- | --- | --- |
| `scan_job` | Durable queue state from `scan_jobs` | Includes pending, running, held and terminal jobs. |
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

Activate the `postgres` Spring profile to use PostgreSQL. Jobs and history
share a connection pool. The database user needs permission to read and write
both tables. Flyway applies the V11 history indexes on both databases by
default. If you run PostgreSQL migrations separately, apply them through V11
before starting MCP.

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

Pass these environment variables to the MCP server process. With the supplied
Docker Compose file, add them to the `mcp-server` service's `environment` in
an override file. Setting them in `.env` alone has no effect.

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

## Page through history

The `from`, `to` and `cursor` arguments require v0.19.0 or later.

Call `zap_scan_history_list` with no arguments for the newest entries you can
access. The default page size and maximum are 50 unless the operator changes
`max-list-entries`. Use a smaller positive `limit` for a shorter page.

For example, to list completed jobs with status `succeeded` recorded during May
in UTC, pass these arguments to `zap_scan_history_list`.

```json
{
  "evidenceType": "scan_job",
  "status": "succeeded",
  "from": "2026-05-01T00:00:00Z",
  "to": "2026-06-01T00:00:00Z",
  "limit": 50
}
```

If the response includes **Next cursor**, copy its value into the `cursor`
argument on the next call. Keep the same workspace, `evidenceType`, `status`,
`target` and time filters. You can change `limit` between calls. When the
response has no cursor, you have reached the end. Omit `cursor` to start over.

Both time bounds are optional. Use ISO 8601 timestamps with `Z` or a UTC offset.
The range includes `from` and excludes `to`. For jobs, the recorded time is the
completion time if available, otherwise the start time or queue creation time.
Entries with the same recorded time are ordered by descending entry ID.
Each call reads current history. A job that starts or finishes while you page
can move to a newer position. Restart from the first page to see those updates.

## Retention And Export

SQLite and PostgreSQL keep completed jobs in `scan_jobs` indefinitely. There
is no automatic age or row limit. List and export limits only cap the number
of entries returned per call.

Keep job rows intact. When the same client retries a request with the same
`idempotencyKey`, job type and parameters, MCP returns the original job even
after completion. Changing the type or parameters with that key triggers an
error. Deleting the row removes this protection and can turn a retry into a
new job.

`retention-days` applies only to `scan_history_entries` across all workspaces.
By default, MCP removes report metadata and legacy `scan_run` entries older
than 180 days when it lists or exports history, records a report or checks
target visibility. Set `0` to disable pruning. Report files stay on disk.
Monitor database growth and back up the database and report files separately.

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

1. Verify that `scan_history_entries` and `scan_jobs` exist in the job database.
2. Confirm `zap_scan_history_list` returns queue jobs after a scan.
3. When upgrading, confirm retained `scan_run` history remains readable without treating it as completion evidence.
4. Generate a report and confirm a `report_artifact` entry appears.
5. Export `zap_scan_history_release_evidence` and attach it to the release or
   pilot handoff record.
6. Generate `zap_scan_history_customer_handoff` for the external package when a
   customer, design partner, or pilot reviewer needs a readable summary.

For the exact handoff sequence and sign-off template, use
[Release Evidence Handoff Runbook](../release-evidence-handoff-runbook/).
