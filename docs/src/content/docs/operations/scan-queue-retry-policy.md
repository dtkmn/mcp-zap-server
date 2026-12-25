---
title: "Scan Queue Retry and Backoff Policy"
editUrl: false
description: "Retry budgets, uncertain-start holds and cancellation for queued scans."
---
## Scope

In v0.19.0, a single controller uses SQLite by default. Multiple controllers
use shared PostgreSQL. Before upgrading, review [restart and ownership](#restart-and-ownership)
and the [release guide](../../releases/0.19.0/).

This policy applies to queue-managed scan job families:

- `ACTIVE_SCAN`, `ACTIVE_SCAN_AS_USER`
- `SPIDER_SCAN`, `SPIDER_SCAN_AS_USER`, `AJAX_SPIDER`
- `CLIENT_SPIDER` (see [Client Spider](../../scanning/client-spider/))

## Default Policy

| Scan family | Max attempts | Initial backoff | Multiplier | Max backoff |
| --- | --- | --- | --- | --- |
| Active family | 3 | 2000 ms | 2.0 | 30000 ms |
| Spider family, including queued AJAX Spider and Client Spider | 2 | 1000 ms | 2.0 | 10000 ms |

`maxAttempts` includes the first execution attempt.

## ZAP API Connection and Read Timeouts

All calls from this server to ZAP use configurable HTTP timeouts:

| Environment variable | Application property | Default |
| --- | --- | --- |
| `ZAP_API_CONNECT_TIMEOUT_MS` | `zap.server.connect-timeout-ms` | `5000` (5 seconds) |
| `ZAP_API_READ_TIMEOUT_MS` | `zap.server.read-timeout-ms` | `10000` (10 seconds) |

Both values must be positive; startup rejects zero or negative values. The connection timeout limits connection establishment, and the read timeout limits inactivity while receiving a response. They are per-request limits, not a total scan duration or a strict overall call deadline. Configure them in `.env`/Docker Compose, deployment environment variables, or Helm's `mcp.zapClient.connectTimeoutMs` and `mcp.zapClient.readTimeoutMs` values.

The queue saves each worker’s result as it arrives. A slow status response from one job leaves other jobs free to report progress and release their slots.

A timeout leaves the outcome unknown. ZAP may still process the action or may have completed it before its response was lost. An uncertain scan start keeps its slot. Only a job in `TRACKING_LOST` is eligible for [operator confirmation](#operator-reconciliation).

`ZAP_CONNECTION_TIMEOUT` controls ZAP's connections to scan targets in seconds and is applied at startup through `zap.initialization.connectionTimeoutInSecs`. An existing `ZAP_INIT_CONNECTION_TIMEOUT` value takes precedence; when neither variable is set, the effective default remains 300 seconds. The example environment and Helm value `mcp.scan.limits.connectionTimeoutInSecs` specify 60 seconds. These values were previously ignored and now take effect. The unused application property `zap.scan.limits.connectionTimeoutInSecs` has been removed; deployments that set that property directly should use `zap.initialization.connectionTimeoutInSecs`.

## Launch Outcomes

Before dispatching a native scan-start request, the queue records a launch attempt.
The attempt remains associated with that job until its outcome is resolved.

| State | Meaning | Capacity |
| --- | --- | --- |
| `QUEUED` | Waiting for admission to the engine or a confirmed busy rejection | Subject to the ordinary queue rules |
| `STARTING` | A recorded native start is in flight | Reserved |
| `START_OUTCOME_UNKNOWN` | MCP cannot confirm launch or controller ownership. A matching companion observation can still show the observed scan state (`RUNNING`, `FINISHED`, or `STOPPED`). | Reserved |
| `RUNNING` | MCP recorded a launch acknowledgement and a tracking ID | Reserved until completion or cancellation is established |
| `SUCCEEDED` | Native scan completed and MCP confirmed uninterrupted completion (Active Scan and HTTP Spider) | Released |
| `STOPPED` | Native scan is no longer running, but natural completion, timeout, or external stop cannot be proved (Client Spider and legacy AJAX Spider) | Released |
| `TRACKING_LOST` (from v0.19.0) | ZAP no longer recognizes the saved HTTP Spider, Active Scan or Client Spider ID. The final scan result is unknown. | Reserved until an operator confirms the original scan has stopped |

All four scan families share one unified three-axis status output:

- **`Status`**: canonical execution state (`QUEUED`, `STARTING`, `RUNNING`, `SUCCEEDED`, `FINISHED`, `STOPPED`, `CANCELLED`, `FAILED`, `START_OUTCOME_UNKNOWN`, or `TRACKING_LOST`).
- **`Outcome`**: terminal outcome (`CONFIRMED_COMPLETE`, `UNCONFIRMED`, `CANCELLED`, or `FAILED`). Browser crawlers (Client Spider and legacy AJAX Spider) transition to `Status: STOPPED` with `Outcome: UNCONFIRMED` instead of claiming `SUCCEEDED`.
- **`Queue Control State`**: shown separately alongside `Controller Restrictions` whenever companion observations project `Status: RUNNING`, `Status: FINISHED`, or `Status: STOPPED` onto a held `START_OUTCOME_UNKNOWN` job.

If your client receives `START_OUTCOME_UNKNOWN` (either as primary `Status` or
as `Queue Control State` alongside an observed `Status: RUNNING`, `Status: FINISHED`, or `Status: STOPPED`) or
`TRACKING_LOST`, stop new workflow actions and report the Operation ID and
returned status to the user. Read-only `zap_crawl_status` / `zap_attack_status` checks with the same
original Operation ID remain permitted; a replacement scan requires a new
decision from the user.

Checking an Operation ID returns the latest saved status for that job.
The queue checks progress on a schedule with a
five-second delay by default (`ZAP_SCAN_QUEUE_DISPATCH_INTERVAL_MS=5000`).
Two requests between checks can return the same percentage.

Use the original MCP Operation ID to look up the same job after reconnecting.
Active scans, HTTP Spider and Client Spider return a ZAP scan ID. AJAX Spider
acknowledges the start and MCP assigns a local tracking ID. A native scan
number such as `7` can also occur on another ZAP instance.

On builds supporting crawl acceptance metadata, the matching MCP ZAP add-on
returns its instance and session identifiers with the successful crawl-start
acknowledgement. MCP saves both on the job. HTTP Spider, Client Spider and AJAX
crawl status then include `Accepted by ZAP instance` and `Accepted in ZAP session`.
Use the original Operation ID to read those saved values from any MCP replica
sharing the job database and signing key, with the same authenticated client
and workspace. These values identify the accepting instance and add-on session
at the time of the acknowledgement.

An older or absent add-on uses the existing crawl response with unknown origin.
A timeout or malformed acknowledgement leaves acceptance uncertain. MCP keeps
the original job for reconciliation. It cannot fill in missing identities from
a later response.

### Companion Engine Progress Observations (Opt-In, PostgreSQL)

When ZAP runs the matching companion add-on alongside a shared PostgreSQL store
(migrations V12–V13), you can optionally let the add-on publish read-only scan
and crawl progress samples directly to the fixed `scan_engine_observations`
table. This is disabled by default and does not apply to SQLite.

Configure the ZAP container or process with:

| Environment variable | Required | Default / bounds |
| --- | --- | --- |
| `MCPZAP_OBSERVATION_POSTGRES_URL` | Yes (to enable) | Disabled when unset; must start with `jdbc:postgresql:` |
| `MCPZAP_OBSERVATION_POSTGRES_USERNAME` | Required (with authority binding) | Empty; use a dedicated non-superuser writer role per ZAP instance |
| `MCPZAP_OBSERVATION_POSTGRES_PASSWORD` | Recommended | Empty |
| `MCPZAP_OBSERVATION_POLL_INTERVAL_MS` | No | `2000` ms (clamped to `500`–`15000` ms) |

Use separate non-superuser `NOBYPASSRLS` PostgreSQL logins (`SESSION_USER`) for
migrations, MCP runtime, and each ZAP instance's companion add-on, and register
explicit writer and reader authority in `scan_engine_observation_writers` and
`scan_engine_observation_readers`:

- **Migrator role** owns the schema, applies Flyway migrations through V13, and
  manages `scan_engine_observation_writers` and `scan_engine_observation_readers`.
- **Add-on writer role** (one dedicated non-superuser `NOBYPASSRLS` login per ZAP
  instance, for example `mcp_zap_observer_<instance>`): receives only
  `GRANT USAGE ON SCHEMA public` and
  `GRANT SELECT, INSERT, UPDATE ON TABLE scan_engine_observations`, with no
  access to `scan_jobs`, `scan_history_entries`, `jwt_token_revocation`,
  `scan_engine_observation_writers`, or `scan_engine_observation_readers`.
  Register its permitted ZAP instance UUID (`zap-home/mcpzap-state/instance-id`)
  via `INSERT INTO scan_engine_observation_writers (writer_role, instance_id) VALUES (...)`.
  PostgreSQL row-level security and triggers enforce fail-closed `SESSION_USER`
  authority: each writer login can read and publish only for its registered
  `instance_id`, cannot spoof `recorded_by_role` or `db_recorded_at`, and loses
  both read and write access immediately if its binding row is deleted.
- **MCP runtime role** receives `GRANT SELECT ON TABLE scan_engine_observations`
  in addition to its existing queue and history privileges, cannot insert or
  update observation rows, and must be explicitly registered in
  `scan_engine_observation_readers` (`INSERT INTO scan_engine_observation_readers (reader_role) VALUES (...)`)
  to read observations across authorized instances. Unregistered logins fail
  closed with zero visible rows.

Observations are read-only and strictly bound to the accepting `instance_id`,
`session_id`, `observation_run_id`, component, and (for numeric crawlers)
`native_scan_id`. Any MCP replica sharing the database and signing key displays
matching `Engine Observation ...` fields on authorized `zap_crawl_status` reads
for the original Operation ID, including while a job is held as
`START_OUTCOME_UNKNOWN` after a worker stops. Freshness evaluates both the
source sample timestamp (`Engine Observed At`) and the database arrival
timestamp (`Engine Observation Recorded At`) so buffered samples flushed after a
database outage are labeled stale rather than fresh, and samples with future
source or database timestamps are labeled `invalid (future timestamp)`.

When a job is held in `START_OUTCOME_UNKNOWN` and has a **matching, non-future,
exact-bound** observation, `zap_crawl_status` and `zap_attack_status` project
the observed engine state uniformly across all scan types while keeping control
ownership restrictions explicit:

- **Fresh `RUNNING` observation (non-cancelled job):** projects primary
  `Status: RUNNING` and current `Progress:` (numeric percentage for Active Scan,
  HTTP Spider, and Client Spider, or `unavailable (ZAP does not report a percentage)`
  for AJAX Spider), alongside `Queue Control State: START_OUTCOME_UNKNOWN` and
  `Controller Restrictions`.
- **Terminal `FINISHED` observation (uninterrupted Active Scan or HTTP Spider):**
  projects primary `Status: FINISHED`, `Outcome: CONFIRMED_COMPLETE`, and
  `Progress: 100%` alongside `Queue Control State: START_OUTCOME_UNKNOWN` and
  `Controller Restrictions` (never claiming control-plane `Status: SUCCEEDED` or
  releasing capacity).
- **Terminal `STOPPED_OUTCOME_UNKNOWN` observation (Client Spider, AJAX Spider,
  or an interrupted Active Scan / HTTP Spider):** projects primary
  `Status: STOPPED`, `Outcome: UNCONFIRMED`, and the companion's reported
  `Progress:` alongside `Queue Control State: START_OUTCOME_UNKNOWN` and
  `Controller Restrictions` (preserving any pending cancellation state in
  `Queue Control State` without conflating it with the stop reason).
- **Stale, future-dated, unavailable, removed/replaced (`MISSING`), or mismatched
  observations:** keep primary `Status: START_OUTCOME_UNKNOWN` and
  `Progress: unknown (possible execution remains held)`.

Workflow guidance stops new workflow actions (no replacement scans, follow-on
active testing, or normal stop actions on the non-owning replica) while control
remains held, and permits read-only status checks with the same original
Operation ID. Stored terminal job outcomes are never overwritten by late
`RUNNING` samples. Start, stop, and reconciliation responses do not project
observations and retain their existing queue semantics.

Engine observations never modify `scan_jobs`, release capacity holds, adopt or
relaunch scans, cancel jobs, or enable per-crawl reports. Behavior by engine:

- **Active Scan (`ascan`)**: binds the accepted `ActiveScan` object at `scanStart`,
  reporting `0`–`100%` and terminal `FINISHED` only when ZAP confirms uninterrupted
  completion without a stop event or Safe-mode interruption; otherwise reports
  `STOPPED (outcome unconfirmed)`. Removal, controller reload, or numeric ID reuse
  becomes unavailable.
- **HTTP Spider (`spider`)**: binds the accepted native scan object and
  controller instance at start, reporting `0`–`100%` and terminal `FINISHED` only
  when ZAP's spider event bus confirms uninterrupted `SCAN_COMPLETED_EVENT` at
  `100%` without a stop event or Safe-mode interruption; otherwise reports
  `STOPPED (outcome unconfirmed)`. Removal, controller reload, or numeric ID reuse
  becomes unavailable rather than reading recycled-ID progress.
- **Client Spider (`clientSpider`)**: binds the accepted native scan object and
  controller instance at start. A terminal observation always reports
  `STOPPED (outcome unconfirmed)` ([reading a stopped crawl](../../scanning/client-spider/#reading-a-stopped-crawl)).
  A removed or replaced object makes the observation unavailable.
- **AJAX Spider (`ajaxSpider`)**: binds an `observationRunId` only when exact
  per-run worker-thread and lifecycle-event provenance is established at start;
  otherwise fails closed and omits `observationRunId`. It publishes truthful
  lifecycle state (`RUNNING` to `STOPPED (outcome unconfirmed)`) with both
  percentage and activity reported unavailable rather than reading unbound global
  AJAX counters.

Sampling runs independently of database I/O with bounded latest-only per-run
state, bounded terminal retention, aggregate flush budgets, and shared
exponential backoff. Database write failures never fail crawl acceptance and
preserve original source timestamps on retry. Old receipts without
`observationRunId` and deployments with observations disabled use only saved
job data for the Client Spider summary.

Retained active-scan reporting can also save instance/session context observed
before dispatch. An older add-on may provide only a session. Status labels that
earlier observation separately because its identity lookup and start are two
requests.

For a tracking-lost job, status labels the last recorded percentage as **last known**.
If the queue never recorded progress above 0%, it reports that percentage as unknown.
The queue stops polling ZAP for that scan,
withholds stop requests for the missing ID and does not start a replacement scan.
Other jobs can use any remaining slots. A timeout while reading progress leaves
tracking active so the queue can poll again on a later tick. If a stop request fails,
the queue checks the same ID before retrying. Only a confirmed missing ID puts
the job in `TRACKING_LOST`. AJAX Spider uses a separate status mechanism.

A timeout, malformed reply, lost worker claim or missing native scan ID does not
prove that a scan never started. An unresolved launch cannot be retried, replayed
as a dead-letter job or treated as cancelled merely to release its slot. Its
worker lease may expire while its capacity remains reserved. Other jobs can use
the remaining capacity.

Only failures known to precede native scan acceptance are eligible for the
bounded startup retry policy. Explicit engine-busy rejection follows the
separate waiting policy below. A late scan ID is accepted only while the exact
launch attempt and resolution version still own that work.

Cancellation during `STARTING` or `START_OUTCOME_UNKNOWN` records intent. This
applies to active scans and every crawler family, including authenticated scans.
Without a trusted native ID, the queue cannot claim that a stop has completed.

## Restart and Ownership

**Upgrading from v0.18.0 or earlier** requires a maintenance window. Pause
submissions, drain outstanding work and stop every older MCP worker sharing
the engine or queue before starting v0.19.0. Older versions cannot read
`TRACKING_LOST` jobs. Avoid overlapping rollouts and keep older workers offline
while the store contains states they cannot read. If replacing the in-memory
queue, follow [Starting fresh with SQLite](#starting-fresh-with-sqlite).

PostgreSQL stores launch attempts and accepted scan receipts with their job
records. Preserve that database. Flyway runs at startup by default with the
`postgres` profile. Apply all PostgreSQL migrations through V13 if you manage
them separately. V9 adds receipt fields, V10 is SQLite-only, V11 adds
history indexes, V12 adds `scan_engine_observations` for opt-in companion
progress observations, and V13 extends `scan_engine_observations` to include
Active Scan (`ascan`). A missing URL or unavailable PostgreSQL store stops startup
even when the legacy job-store `fail-fast` setting is false.

Before upgrading to crawl acceptance metadata, drain outstanding work and stop
older MCP workers sharing the database. Older binaries can reject or discard
the new receipt field. Start all writers with the matching build before
accepting new jobs. The upgraded build can read older jobs whose acceptance
identity is unknown.

SQLite is the default for a single MCP controller. Jobs, held launches and
report history share `scan-jobs.sqlite`. Report files stay in the report workspace.

- `MCP_DATA_DIRECTORY` selects the private SQLite directory. Standalone Java
  defaults to `~/.mcp-zap/data`.
- The supplied containers use `/var/lib/mcp-zap/data`. Only MCP mounts the
  `mcp-data` volume at `/var/lib/mcp-zap`. Keep this storage separate from
  report and automation directories.

Use a local filesystem that supports file locking. MCP creates the private
state directory with mode `0700` and the database with mode `0600`. If you
create the directory yourself, give the MCP process ownership and set the same
permissions. Stop the controller before copying the entire directory for an
offline backup, including `controller.lock`.

On a single-controller SQLite restart, a queued job with no outstanding launch
attempt or native scan ID becomes `FAILED`, even if a worker had claimed it.
If cancellation was already requested, it becomes `CANCELLED`. Review the
recorded status before deciding whether to submit a new request with a fresh
idempotency key. A job whose launch may already have reached ZAP is held as
`START_OUTCOME_UNKNOWN`. An existing
`TRACKING_LOST` hold keeps its last known progress.

Helm selects a separate SQLite PVC and uses a one-controller `Recreate` rollout.
To reuse an existing claim, set `mcp.launchSafety.persistence.existingClaim`.
For multiple workers, add `postgres` to the Helm `mcp.profiles` list and configure
the shared PostgreSQL connection. Helm uses that list for both the MCP pods and
their storage and rollout strategy. For Docker Compose or standalone Java, set
`SPRING_PROFILES_ACTIVE=postgres`, or append it to existing profiles, such as
`SPRING_PROFILES_ACTIVE=prod,postgres`.

Outstanding receipts are held conservatively after controller replacement.
Controller replacement alone does not establish ownership of a recorded native ID.

Adding a Postgres replica preserves another worker's live claimed work. When
that foreign ownership expires, recovery holds its receipts before using their
native IDs. An expired lease establishes lost liveness, not an idle engine.
These jobs are not automatically adopted, and the current MCP catalog cannot
manually adopt them.

ZAP's endpoint, version and empty scan lists do not provide trustworthy proof of
engine identity. Do not rely on an old scan ID when ownership is unconfirmed.
A controller restart and a ZAP restart are different events, and native IDs can
be reused.
Keep engine lifecycle changes under the same operator's control. Outstanding
work can remain held after an engine restart or session replacement. The controller
cannot automatically detect every engine-only restart.

## Operation ID signing

Keep the same signing secret, job database, client and workspace to reuse a
`zop_` ID. Fresh bootstrap setups save `MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET`
in the private `.env`. The macOS preview uses `credentials.env`. Repeating setup
preserves these files. Docker bootstrap's `--force` rotates the keys.

For an existing installation without a stable key, generate one with
`openssl rand -hex 32`. Set the variable in the private settings file or
server environment and recreate MCP. Supply the same value to every replica.
If you already rely on `JWT_SECRET`, omit the dedicated setting entirely.
An empty value suppresses that fallback.

**Compose upgrades.** If a custom service `env_file` supplies the signing key,
move the same value to the project's private `.env` before recreating MCP.
The Compose `environment` entry takes precedence over the service file.

Without a configured secret, IDs work only in the issuing process. Changing
the key invalidates previous IDs. Stored jobs and history remain available.

## Starting fresh with SQLite

Upgrading from the old `in-memory` job backend starts an empty SQLite queue.
Existing job IDs, queued work and launch receipts do not transfer. MCP refuses
to open a queue directory containing the old `launches.properties` journal.

1. Pause new submissions on the old installation. Finish or stop outstanding
   jobs and confirm their outcomes there. If a start or cancellation is still
   uncertain, keep submissions paused and resolve it before switching.
2. Stop the old MCP controller and keep its private queue directory or volume
   intact. Keep the existing ZAP workspace, reports and credentials.
3. Remove `ZAP_SCAN_JOBS_STORE_BACKEND`, its alias `ZAP_SCAN_QUEUE_STORE_BACKEND`
   and `ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY` wherever configured. Give the new
   controller an unused private directory or volume. SQLite is the default
   without the `postgres` profile. Keep using that same storage on restart.

**Docker Compose.** After draining the old queue, run `docker compose stop mcp-server`
from the existing project. Keep its project name and private `.env`. Use the new
release's Compose file and set `IMAGE_TAG` in `.env` to its matching published tag.
The default volume is now `<project>_mcp-data`. Compose leaves the old
`<project>_mcp-launch-safety` volume intact.

To choose another volume, set `MCP_DATA_VOLUME` in the project's `.env` to its
full Docker volume name. For a fresh queue, choose a unique, unused name.

```dotenv
MCP_DATA_VOLUME=my-scanner-data
```

Start with `./bin/bootstrap-local.sh --start` or `docker compose up -d mcp-server`.
Keep the same volume on every restart. Leave `MCP_DATA_VOLUME` unset in your shell.
Use manual Compose commands for custom deployments with additional Compose files.

**Standalone Java.** Use the default
`~/.mcp-zap/data` or set `MCP_DATA_DIRECTORY` to a fresh, private absolute path.

**Helm.** With the default SQLite profile selection, point
`mcp.launchSafety.persistence.existingClaim` at a fresh, writable MCP-only PVC. Retain the old PVC. See the [Helm storage instructions](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#scan-launch-safety-storage).

## Operator Reconciliation

From v0.19.0, an operator can use `zap_scan_job_reconcile` to release one `TRACKING_LOST`
job's slot after independently confirming its original scan has stopped.
A missing scan ID or an idle snapshot alone is insufficient evidence.

1. Fresh personal installs through Claude Code or Codex configure the local
   client as an operator during setup. On a shared deployment, use API-key or
   JWT authentication and authorization mode `enforce`. List your chosen operator's client ID in
   `ZAP_TRACKING_LOST_OPERATOR_CLIENT_IDS` and grant that client the exact
   `zap:scan:queue:reconcile` scope. Grant `mcp:tools:list` for discovery and
   `zap:scan:read` to read status. Use a dedicated operator credential in the
   job's workspace. With Docker Compose, pass the allowlist to the
   `mcp-server` service under `environment` in a Compose override and
   recreate that service. With Helm, supply it through `mcp.envFrom`.
2. Find the `TRACKING_LOST` entry in `zap_scan_history_list`. Open it with
   `zap_scan_history_get`. For an entry named `job:<jobId>`, take the
   `jobId` after the prefix and copy the `launchAttemptId` and
   `reconciliationVersion` from its metadata. The originating client can
   also supply these values from `zap_attack_status` or `zap_crawl_status`
   using its own Operation ID. A ZAP scan ID such as `7` can be reused.
3. Call `zap_scan_job_reconcile` with `jobId`, `launchAttemptId`,
   `expectedResolutionVersion` and a short
   single-line `reason` of up to 512 characters describing how you verified
   the scan stopped. The reason is saved with the job. Keep credentials and
   sensitive target details out of it.

On success the queue records the operator, reason and completion time, marks the
job `CANCELLED` and releases its slot. The final scan result remains unknown.
Confirmation sends no command to ZAP. If the job
state or version has changed, read its status again before taking further action.

`START_OUTCOME_UNKNOWN` remains held. A trusted late receipt can still resolve
its exact launch attempt. The confirmation tool cannot attach a native scan ID
or adopt work after controller replacement.

After a single-controller SQLite restart, new starts remain paused while any
other recovered hold is outstanding. Confirming one job releases its own slot.

## Waiting for a Busy Engine

An explicit engine-busy rejection keeps the job `QUEUED (waiting for engine)` without consuming a startup attempt. The queue reuses the scan family's backoff settings, counting busy responses separately. The status tool shows the waiting reason and next retry time. Waiting jobs can be cancelled normally.

`ZAP_SCAN_QUEUE_ENGINE_BUSY_MAX_WAIT_MS` sets the maximum wait from the first busy response. The default is `180000` (three minutes); `0` disables waiting and fails immediately. Negative values are rejected. This limit applies to engine-busy waiting, not time spent queued before the first launch attempt. It is separate from the startup retry budget.

The queue stores the first waiting timestamp and backoff count with the job. PostgreSQL workers use that original deadline after a handoff. On a SQLite controller restart, waiting jobs follow the restart rules above. On the next dispatch cycle after expiry, the job becomes `FAILED` with a timeout reason, even if capacity is full or its next retry is later. For a start already in flight, the HTTP connection and read timeouts above still apply.

Engine integrations identify explicit busy responses; the queue does not guess from error-message text. ZAP's `scan_in_progress` launch response is currently recognized. Other failures follow the launch-outcome rules above; an unknown outcome does not consume retries by launching another scan. This handles the period when AJAX Spider reports stopped but ZAP is still cleaning up; it does not repair ZAP's immediate-stop error.

Configure this environment variable alongside the existing retry controls in `.env`/Docker Compose or your deployment's environment settings. PostgreSQL deployments require migration V7, which adds the two busy-wait fields; standard Flyway startup and the Helm migration bundle include it.

## Shared Cancellation Retry Window

`ZAP_SCAN_QUEUE_CANCEL_MAX_WAIT_MS` (`zap.scan.queue.cancel-max-wait-ms`) sets how long the queue retries stop requests for running jobs. The same window applies when you cancel an AJAX Spider during startup. It defaults to `30000` (30 seconds) and must be positive. Retries use the scan family's existing backoff without consuming startup attempts.

The former `ZAP_SCAN_QUEUE_AJAX_CANCEL_MAX_WAIT_MS` environment variable and `zap.scan.queue.ajax-cancel-max-wait-ms` property remain fallback aliases for this shared setting. The new setting takes precedence. Configure it in `.env`/Docker Compose, deployment environment variables, or Helm's `mcp.env` list.

A slow native stop or confirmation request can delay other queue changes while
it remains in flight. Ownership cannot be reassigned during that stop
operation.

The original deadline and retry schedule survive worker changes and PostgreSQL-backed restarts. Repeating cancellation while it is pending preserves the deadline. Once the window expires, automatic stop retries end and status reports that cancellation is unconfirmed and the scan may still be running. An explicit new cancellation request opens a new window. After a stop acknowledgement, the queue checks native status before releasing capacity. If ZAP rejects the saved ID, follow the [operator confirmation steps](#operator-reconciliation).

Cancelling a running active scan, traditional Spider, or Client Spider, including authenticated scans, saves cancellation on the existing job before attempting to stop its ZAP scan ID. A failed stop remains pending and retries within this window; it does not create a cleanup record. Other scans can continue using the remaining capacity.

## AJAX Cancellation During Startup

Cancelling an AJAX queue job records a durable cancellation request. If ZAP rejects the stop while its crawler initializes, the job shows `cancellation pending` and the queue retries using the spider family's backoff. Stop failures do not consume startup attempts, and a generic ZAP internal error is not interpreted as proof of initialization.

The job retains its AJAX slot until native status confirms the crawler is stopped. Cancelling a job whose start is already in flight also retains ownership. If startup never returns a scan ID, or persisted jobs disagree about who owns the crawler, the queue does not issue a global stop and cancellation remains unconfirmed. Ordinary queued jobs that have not started are cancelled immediately without calling ZAP.

AJAX crawl starts and cancellations share a lifecycle lock, including across PostgreSQL workers, because ZAP's stop API is global. Use the same job store for all replicas controlling one ZAP instance, and do not start unrelated AJAX crawls through ZAP's API/UI while this server owns it: synthetic AJAX IDs cannot fence those external callers.

If an AJAX start returns its ID after a cancellation request, the queue records it against the same launch attempt. Timeout alone does not request cancellation. An existing cancellation request remains pending and uses the same stop retry window. Delayed responses must still match the job's launch attempt and resolution version; they cannot take ownership of a resolved attempt.

The cancellation deadline bounds retry scheduling, separately from the connection and read timeouts above. An in-flight stop can outlast the cancellation retry window; its lifecycle lock is retained until the call returns, and a timed-out stop leaves cancellation unconfirmed. PostgreSQL deployments require migration V8, included in the application and Helm migration bundles.

## Late Scan Receipts

When an active scan, traditional Spider, or Client Spider returns a delayed native ID, the queue records it against the same unresolved launch attempt. This includes authenticated scans. The job can then resume status tracking, or finish an explicitly requested cancellation. A late receipt cannot change an already resolved attempt, and does not authorize stopping an unrelated or reused native ID.

## Upgrading PostgreSQL with older cleanup jobs

Versions v0.12.0 through v0.17.1 could save a separate cleanup job for a late
scan response. Before upgrading, pause submissions, verify outstanding scans
have stopped, and let the existing installation finish any pending cleanup.
Stop all old workers before starting the new version.

If PostgreSQL contains an unfinished legacy cleanup job, the server refuses
to start. Retrying the original request could otherwise start a duplicate scan.
Keep submissions paused and check the previous installation's job records
and the original ZAP instance. MCP cannot clear a legacy job held as
`START_OUTCOME_UNKNOWN` through the reconciliation tool. Preserve the database
and seek operator assistance if the job remains unresolved. Do not delete
rows to bypass the check or restart an old worker against the upgraded database.

Completed cleanup records remain in history and do not block startup.
This check does not apply to SQLite.

## Retryable Errors

Auto-retry applies to transient startup failures known to occur before native dispatch. A possible accepted start remains held instead.

Temporary errors reading progress preserve the running job and its engine scan ID for the next status refresh. They do not restart the scan or consume startup attempts. An explicit missing-ID response follows the `TRACKING_LOST` rule above.

Non-retryable paths:

- invalid input rejected before enqueue
- cancelled jobs are not automatically restarted
- inconsistent internal running state requiring explicit recovery

## Backoff Formula

For attempt `n`:

`delayMs = min(maxBackoffMs, round(initialBackoffMs * multiplier^(n - 1)))`

## Runtime Overrides

- `ZAP_SCAN_QUEUE_ENGINE_BUSY_MAX_WAIT_MS`
- `ZAP_SCAN_QUEUE_CANCEL_MAX_WAIT_MS`
- `ZAP_SCAN_QUEUE_RETRY_ACTIVE_MAX_ATTEMPTS`
- `ZAP_SCAN_QUEUE_RETRY_ACTIVE_INITIAL_BACKOFF_MS`
- `ZAP_SCAN_QUEUE_RETRY_ACTIVE_MAX_BACKOFF_MS`
- `ZAP_SCAN_QUEUE_RETRY_ACTIVE_MULTIPLIER`
- `ZAP_SCAN_QUEUE_RETRY_SPIDER_MAX_ATTEMPTS`
- `ZAP_SCAN_QUEUE_RETRY_SPIDER_INITIAL_BACKOFF_MS`
- `ZAP_SCAN_QUEUE_RETRY_SPIDER_MAX_BACKOFF_MS`
- `ZAP_SCAN_QUEUE_RETRY_SPIDER_MULTIPLIER`

Internal retry policy respects the configured per-type attempt budget. It cannot retry an
unresolved launch or bypass its ownership hold.

## Operator Notes

- inspect `retryAt` along with claim owner and claim expiry when debugging HA behavior
- if failover is too aggressive during long startup or polling windows, raise `ZAP_SCAN_QUEUE_CLAIM_LEASE_MS`
- if transient failures cause queue churn, increase backoff or lower max attempts
