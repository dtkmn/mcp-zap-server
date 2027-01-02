# v0.20.0 Release and Upgrade Guide

**PostgreSQL 16 or later is required, even for one server.** v0.20.0
retires legacy DIRECT Operation IDs and replaces four status and stop tools.
Plan a maintenance window. If you still need a direct operation's final
status, retrieve it on your existing installation **before** upgrading.

You can reconnect to another MCP replica with your original queued Operation
ID to check progress or read a report saved in PostgreSQL. Helm supports
multiple MCP replicas with one managed ZAP. Compose runs one MCP server
and one ZAP.

## What happens to existing IDs and reports?

| What you have | What to do |
| --- | --- |
| DIRECT ID issued before v0.18.0 | Finish or stop the work on the older server and save the outcome. v0.20.0 rejects status and stop requests for these IDs even with the original signing key. There is no conversion to a queued job. |
| Queued ID in PostgreSQL | Keep the original job, signing key, client identity and workspace. Use the same ID to retrieve status. Older jobs may lack the companion identity required to stop a running job. |
| Job in SQLite or memory | Save the results you need on the old installation. A fresh PostgreSQL database cannot resolve the old ID. |
| Report file saved by v0.19.0 | Keep the report volume. Retrieve the file on the old server if switching from SQLite. An in-place PostgreSQL upgrade can retain the history entry and file path. |

The [DIRECT retirement notice](https://github.com/dtkmn/mcp-zap-server/discussions/455)
supersedes the earlier compatibility promise for users upgrading to v0.20.0.
Retained direct-start history records a launch only. It cannot establish
how the operation ended.

**To retrieve a v0.19.0 report**, use `zap_scan_history_list` with
`evidenceType="report_artifact"` while the history entry is retained. Pass
the **Artifact path** as `reportPath` to `zap_report_read` or
`zap_report_read_chunk`. The original file must be mounted on the serving
replica. Generating a new report for the same URL can return different findings.

## Prepare the cutover

1. Pause submissions. Let queued work finish, verify any stops and save
   results while the old server is available. A queued job without a
   verifiable destination can fail before launch after the upgrade.
2. Stop all old MCP workers sharing the database or engine. Prevent automatic
   restarts and stop the old ZAP process. Back up the database, private
   configuration, signing material, ZAP home and report files together.
   Preserve the previous images and deployment settings for rollback.
3. Match the server, companion add-on, clients and CI helpers to v0.20.0.
   Do not mix MCP versions on the same endpoint. Keep older readers offline
   when enabling the new companion writer. They cannot verify the new JSON.
   For upgrades from v0.18.0 or earlier, also review the
   [v0.19.0 storage changes](https://danieltse.org/mcp-zap-server/releases/0.19.0/).

**Custom builds.** The server bundles MCP Gateway Core and its WebFlux
adapter at [`0.12.0`](https://github.com/dtkmn/mcp-gateway-core/releases/tag/v0.12.0).
If you override Spring dependencies, keep `spring-core` and `spring-webflux`
on the same Spring Framework version, 7.1 or later. A 7.0.x override can
cause request processing to fail even if the server compiles.

## Choose your database path

### SQLite or an in-memory queue

The standard v0.19.0 Compose installation used SQLite. **There is no
automatic import.** Preserve the old installation, including its private
`.env`, data volume and workspace. Start a separate PostgreSQL installation
in a new directory with its own project name and volumes. Copying the old
signing key alone cannot restore missing jobs, receipts or history.

Remove the `sqlite` profile and obsolete `ZAP_SCAN_JOBS_STORE_BACKEND`,
`ZAP_SCAN_QUEUE_STORE_BACKEND` and `ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY`
settings from custom configurations. See
[Moving to PostgreSQL](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#moving-to-postgresql).

### Existing PostgreSQL database

1. Keep the same database, schema, job and history tables, credentials
   and file mounts. Keep the `postgres` profile. If you use external
   PostgreSQL, keep its connection settings. Switching to the bundled
   Compose database selects a different queue.
2. Use separate non-superuser logins without `BYPASSRLS` for migrations,
   the MCP runtime and the companion writer. If the old runtime login
   owns the schema or objects, have the DBA
   [transfer ownership to the migrator](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#database-migrations-and-upgrade-commands)
   before migration. Preserve the Flyway history.
3. Apply the bundled [PostgreSQL migrations](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#upgrading-postgresql-in-place)
   from v0.19.0's V11 through **V21**, including `beforeMigrate.sql`.
   For custom job tables, apply the V15 and V17 column changes too.
   If another process manages the migrations, set
   `SPRING_FLYWAY_ENABLED=false` on MCP. The Helm migration job sets this
   for you when enabled.
4. Install the matching companion. Register MCP as a reader and bind the
   dedicated writer to the instance UUID in the private ZAP home.
   [Apply the grants](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#grant-access-and-bind-the-writer)
   for observations, prepared authentication, imports, reports and the V20 writer
   check before starting MCP. Report function privileges are required
   even with automatic saving disabled.

### Docker Compose and Helm

- **Bundled Compose** provisions PostgreSQL, roles and the companion.
  For a fresh installation using published images, use the matching v0.20.0
  checkout and `IMAGE_TAG=v0.20.0` once the image is available. Run
  `./bin/bootstrap-local.sh --start`. For a
  [source build](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#source-development),
  use `./dev.sh` in a separate checkout. For an existing bundled PostgreSQL
  installation, keep its project name, database volume, workspace, private
  settings and passwords. Never regenerate them to fix a failed login.
- **Helm** requires Kubernetes 1.36+ and Helm 4.3.3+. The HA and GCP
  profiles now use private MCP Services. Applying them can remove your
  existing Ingress. [Migrate the retired ingress-nginx preset](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#migrate-from-ingress-nginx)
  before upgrading. The chart rejects that preset and its annotations.
  Generic TLS Ingress remains available with an explicit IngressClass.
  Verify TLS and session affinity on the new route. A gateway that sends
  traffic directly to pod IPs bypasses Service affinity.
- For managed ZAP, use a private `ClusterIP` Service, an enforcing network
  policy plugin and namespace permissions that restrict who can assign
  the MCP pod labels. Only MCP pods should reach ZAP.
  Preserve the private ZAP home or provision one if absent. Stage the
  [home and companion installation](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#initialize-the-managed-zap-home)
  with `mcp.enabled=false`. For an existing release, use `helm upgrade`
  with the original storage and Secret references. Verify the schema
  and writer binding before enabling MCP.

## Migrate clients and policies together

There are no aliases for the removed tools. Send the original queued
`operationId` to the replacement.

| Removed tools | Replacement | Required scope |
| --- | --- | --- |
| `zap_crawl_status`, `zap_attack_status` | `zap_operation_status` | `zap:scan:read` |
| `zap_crawl_stop`, `zap_attack_stop` | `zap_operation_stop` | `zap:scan:stop` |

Update explicit allow and deny lists. A runtime policy bundle containing
removed names is invalid and blocks calls in enforcement mode. Each new tool
covers both crawls and active scans. If a client could previously stop only
crawls, granting the unified stop tool also allows it to stop its own active
scans. [Review permissions before switching](https://danieltse.org/mcp-zap-server/getting-started/tool-migration/#review-permissions-before-switching).

- Preserve `MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET` across replicas.
  If you relied on `JWT_SECRET`, keep its value and leave the dedicated
  setting **unset**. A blank value disables fallback. Helm refuses startup
  without a persistent signing key.
- With authentication enabled, give every API key a nonblank `clientId`.
  Multiple keys may share a client ID only within the same workspace.
  For JWT refresh, exchange the API key at `/auth/token` once after all
  replicas are upgraded. Older refresh tokens return HTTP 401. New tokens
  require the same client, workspace and scopes on refresh.
- Prepare new authentication sessions for any process-local references.
  New `authSessionId` values are shared through PostgreSQL and expire
  30 minutes after preparation by default. Browser verification requires
  a non-sensitive URL path without query parameters or fragments.

## Verify before reopening submissions

1. Reconnect through MCP, refresh `tools/list` and check
   `zap_passive_scan_status`. On an in-place upgrade, use the original
   client and workspace to check a known queued ID with `zap_operation_status`.
   Verify access to a known saved report too.
2. Check the [companion writer](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#companion-progress-observations).
   MCP refuses new crawls and active scans if the companion cannot write
   to the same database and schema. Existing status and saved reports
   remain readable while MCP can reach their storage.
3. Check the report policy. Fresh schemas enable
   [automatic PostgreSQL reports](https://danieltse.org/mcp-zap-server/scanning/findings-and-reports/#automatic-postgresql-reports).
   Existing schemas and those of uncertain origin start with saving off.
   To opt in, set `ZAP_REPORT_AUTO_SAVE=true` on the server or
   `mcp.reports.autoSave=true` in Helm. Keep all replicas consistent.
   The defaults are seven days, 1 GiB shared across the installation, a
   warning at 80% and a 50 MiB limit per report.

**Rollback.** Keep submissions paused if verification fails. A Helm rollback
alone cannot revert V21 to V11. Account for work accepted since the backup,
then restore the pre-upgrade database, files, configuration and images
together before restarting older workers.

## Changes to everyday use

- **Reports.** Check **Report status** separately from scan success. Retry
  `PENDING_VERIFICATION`. Saving can be disabled or fail, and reports can expire.
  For `AVAILABLE`, pass the original `operationId` to `zap_report_read` or
  `zap_report_read_chunk` with `zap:report:read`. A committed JSON report
  survives a ZAP restart and contains only active findings attributed to
  that operation. The live findings tools show target results from the
  shared session, including
  passive alerts. An empty saved report does not establish full coverage.
- **API imports.** `zap_target_import` returns an Operation ID for a
  [read-only receipt](https://danieltse.org/mcp-zap-server/scanning/api-schema-imports/#import-receipts).
  Submission requires `zap:api:import`. Use `zap_operation_status` with
  `zap:scan:read` to retrieve it. Imports cannot be stopped. Review imported
  endpoints separately, especially if the receipt reports warnings.
- **Crawls.** The HTTP Spider default increases from 10 to 1,000 children per
  node. Depth stays at 10. This can increase traffic. Set
  `ZAP_SPIDER_MAX_CHILDREN=10` or Helm's `mcp.scan.limits.spiderMaxChildren=10`
  to retain the earlier limit.
  [AJAX Spider is deprecated](https://danieltse.org/mcp-zap-server/scanning/ajax-to-client-spider-migration/).
  `strategy=browser` still selects AJAX. Use `strategy=client` for Client
  Spider. The default remains HTTP.
- **Stopping work.** An authorized replica can request a stop for a verified
  run after the original worker goes offline. Older jobs without a companion
  run ID remain readable but cannot be stopped by scan number alone. Check
  the same ID for the final outcome. `STOPPED` can mean the cause is unknown.
- **Recovery.** Missing progress or 100% alone cannot prove completion.
  After a [verified ZAP restart in the same pod](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#zap-container-restart-in-the-same-pod),
  MCP can release a matching slot and report `INTERRUPTED` with
  `Outcome: UNCONFIRMED`. It does not restart the work. A replacement pod
  or session change alone is insufficient. For a held job, follow
  [operator reconciliation](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#operator-reconciliation)
  before resubmitting.
