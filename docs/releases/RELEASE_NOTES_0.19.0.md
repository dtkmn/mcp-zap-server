# v0.19.0 Release and Upgrade Guide

Upgrading from v0.18.0 changes how the server stores jobs and report history.
**Finish outstanding work and back up your data before replacing the server.**
If you use PostgreSQL, explicitly select the `postgres` profile. Otherwise MCP
selects SQLite.

Check [GitHub Releases](https://github.com/dtkmn/mcp-zap-server/releases) and
the registry you use for the matching v0.19.0 image. Compose pulls from
[Docker Hub](https://hub.docker.com/r/dtkmn/mcp-zap-server/tags) by default.
Helm uses [GHCR](https://github.com/dtkmn/mcp-zap-server/pkgs/container/mcp-zap-server).
Until the required artifacts are available, use the
[v0.18.0 installation instructions](https://github.com/dtkmn/mcp-zap-server/blob/v0.18.0/docs/getting-started/SELF_SERVE_FIRST_RUN.md#1-start-the-local-stack)
and [v0.18.0 client plugin](https://github.com/dtkmn/mcp-zap-server/blob/v0.18.0/plugins/mcp-zap-connect/README.md).
For a new v0.19.0 installation, follow [Self-Serve First Run](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/).

## 1. Prepare the cutover

1. Pause submissions. Finish or stop outstanding scans and verify their outcomes.
   Save any history or reports that you need from the old installation before
   stopping it. In-memory records disappear when that process stops.
2. Stop **all** old MCP workers sharing the queue or ZAP engine, including workers
   outside this deployment. Prevent automatic restarts during the upgrade.
   For PostgreSQL on Helm, avoid a rolling upgrade across this boundary.
   A v0.18.0 worker cannot read the new `TRACKING_LOST` status.
3. Preserve the old database, launch journal, credentials, configuration, ZAP
   workspace and report files. Back up any separate history database. Keep a
   copy of the previous deployment configuration with its matching images.

## 2. Choose the job database

For either database, Compose users should keep the project name and private
`.env`, use the v0.19.0 Compose file and set `IMAGE_TAG=v0.19.0` once the
image is published. Bootstrap preserves any image tag in an existing `.env`.

Remove `ZAP_SCAN_JOBS_STORE_BACKEND`, `ZAP_SCAN_QUEUE_STORE_BACKEND` and the old
Helm value `mcp.scan.jobs.store.backend` wherever configured. Use one of the
following paths.

### Local installation with SQLite

The old in-memory queue and its launch receipts do not transfer. Start one
controller with a fresh private data directory. Remove
`ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY` and any equivalent journal configuration.

- **Compose** — Keep the new `<project>_mcp-data` volume across restarts.
  It is separate from the old launch journal.
- **Standalone Java** — Set `MCP_DATA_DIRECTORY` to a private directory or
  use the default `~/.mcp-zap/data`.
- **Helm** — Use one controller and a private SQLite volume. Check the
  [chart storage settings](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#scan-launch-safety-storage)
  before replacing an existing claim.

SQLite stores jobs and report metadata in `scan-jobs.sqlite`. Keep the report
files in their own workspace. See [Starting fresh with SQLite](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#starting-fresh-with-sqlite).

### Existing PostgreSQL database

Add `postgres` to `SPRING_PROFILES_ACTIVE` (for example, `prod,postgres`) or
Helm's `mcp.profiles`. Keep the existing job database connection and table
names. A connection URL alone does not select PostgreSQL.

MCP runs Flyway at startup using the job store connection. Apply all pending
migrations through **V11**. V9 added launch receipts. V11 adds history indexes.
PostgreSQL skips V10, which creates the SQLite history table. If the Helm
migration job is enabled, the chart disables in-process Flyway for PostgreSQL.

| Previous configuration | v0.19.0 action |
| --- | --- |
| `DB_MIGRATIONS_ENABLED` | Remove it. Set `SPRING_FLYWAY_ENABLED=false` only if another process applies the migrations. |
| `DB_MIGRATIONS_POSTGRES_URL`, `DB_MIGRATIONS_POSTGRES_USERNAME`, `DB_MIGRATIONS_POSTGRES_PASSWORD` | Remove the overrides to use the job connection, or set `SPRING_FLYWAY_URL`, `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD` for a separate migration account. |
| Custom migration location | Use `classpath:db/postgresql`. Leave already applied migrations intact. |

Review the [configuration changes](https://github.com/dtkmn/mcp-zap-server/blob/main/CHANGELOG.md)
for additional Flyway overrides.

### Report history on either backend

Jobs and history now use the same database. Remove `ZAP_SCAN_HISTORY_BACKEND`
and dedicated history connection settings. If you used a separate database,
[transfer the history you need](https://danieltse.org/mcp-zap-server/operations/scan-history-ledger/#upgrading-from-a-separate-history-database)
before switching. A failed history write now returns an error even if the
report file was created. Check for the file before retrying.

## 3. Check credentials, clients and CI

- **Operation IDs** — Preserve the signing secret across restarts and replicas.
  If a Compose service `env_file` supplied `MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET`,
  move the same value to the private project `.env`. If you already sign with
  `JWT_SECRET`, leave the dedicated setting unset. Otherwise, if you lack a
  persistent signer, set the dedicated secret once with a separate random
  32-byte value encoded as 64 hexadecimal characters. For the macOS preview,
  check the [launcher credentials](https://danieltse.org/mcp-zap-server/getting-started/macos-package/#settings-reports-and-resources).
  Changing the key or client invalidates existing operation handles for that caller.
  See [Operation ID signing](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#operation-id-signing).
- **Client packages** — Match the scanner, Codex or Claude Code plugin and
  Claude Desktop bundle to v0.19.0. Verify the Desktop bundle and setup guide
  against their two checksums. The optional Apple Silicon preview gives its
  [ChatGPT tunnel](https://danieltse.org/mcp-zap-server/getting-started/chatgpt-local-tunnel/)
  a separate local key. Finish guided operations before switching identity.
- **ZAP** — The supplied deployments pin ZAP 2.17.1 and disable automatic
  add-on updates. Check the saved ZAP profile and installed add-ons. Existing
  Compose settings retain their `ZAP_IMAGE`. In Helm remove `zap.config.addons`
  and pair any custom image tag with its own digest or clear the old digest.
  See [Upgrading the ZAP engine](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#upgrading-the-zap-engine).
- **GitHub Actions and GitLab CI** — Remove seed replay inputs. The supplied
  jobs no longer publish ZAP port 8090. Update consumers from
  `ci_gate_result/v2` to `ci_gate_result/v3`. Review a fresh baseline after
  changing the scanner inventory. See [CI contract migration](https://github.com/dtkmn/mcp-zap-server/blob/main/docs/scanning/CI_GATE_CONTRACTS.md#contract-migration).

## 4. Start and verify

Start the new deployment only after completing the database and configuration
steps. For standard Compose, use `./bin/bootstrap-local.sh --start` from the
v0.19.0 checkout. Before resuming submissions, verify the following.

- An authenticated `zap_passive_scan_status` call succeeds.
- `zap_scan_history_list` returns the expected entries. For retained PostgreSQL
  history, open a known entry with `zap_scan_history_get` and verify its
  workspace. A fresh SQLite database starts empty. The [history guide](https://danieltse.org/mcp-zap-server/operations/scan-history-ledger/#page-through-history)
  covers the new date range and cursor parameters.
- Review existing permissions. Fresh personal setups enable
  `zap_scan_job_reconcile`. On shared deployments the operator needs both
  explicit permission and designation. A timeout leaves the last known
  progress intact. If ZAP rejects a saved ID, the job can enter
  `TRACKING_LOST` and keep its slot. Only [confirm it stopped](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#operator-reconciliation)
  after independently verifying the original execution ended. Confirmation
  releases the slot without sending a stop request to ZAP.

If verification fails, keep submissions paused. Avoid pointing an older
controller at a queue containing new job states. Before reverting, account
for any work accepted since the backup and restore compatible configuration,
storage and images together.
