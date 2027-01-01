---
title: "Scan Queue Retry and Backoff Policy"
editUrl: false
description: "Retry budgets, uncertain-start holds and cancellation for queued scans."
---
## Scope

Starting with v0.20.0, all deployments use PostgreSQL. Before upgrading,
[keep your existing PostgreSQL queue](#upgrading-postgresql-in-place) or
[prepare to move from SQLite or in-memory storage](#moving-to-postgresql).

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

These API timeouts apply to communication with ZAP, including start and
stop requests. The queue reads progress from PostgreSQL.

A timeout leaves the outcome unknown. ZAP may still process the action or may have completed it before its response was lost. An uncertain scan start keeps its slot. See [operator reconciliation](#operator-reconciliation) for the conditions under which a held job can be released.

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
| `STOPPED` | The run ended and the cause is unconfirmed. This includes Client Spider, legacy AJAX Spider and interrupted HTTP Spider or active scans. | Released |
| `INTERRUPTED` | The managed ZAP container restarted in the same pod. The original run cannot continue. Its outcome is unconfirmed. | Released when the queue saves the interruption |
| `TRACKING_LOST` (from v0.19.0) | MCP lost track of an accepted HTTP Spider, Active Scan or Client Spider run. The final result is unknown. | Reserved until a verified final result arrives (v0.20.0) or an operator independently confirms the original scan has stopped |

All four scan families share one unified three-axis status output:

- **`Status`**: canonical execution state (`QUEUED`, `STARTING`, `RUNNING`, `SUCCEEDED`, `FINISHED`, `STOPPED`, `INTERRUPTED`, `CANCELLED`, `FAILED`, `START_OUTCOME_UNKNOWN`, or `TRACKING_LOST`).
- **`Outcome`**: terminal outcome (`CONFIRMED_COMPLETE`, `UNCONFIRMED`, `CANCELLED`, or `FAILED`). Browser crawlers (Client Spider and legacy AJAX Spider) transition to `Status: STOPPED` with `Outcome: UNCONFIRMED` instead of claiming `SUCCEEDED`.
- **`Queue Control State`** and **`Controller Restrictions`** explain which actions MCP can take when a companion observation shows the execution state of a held job. The queue can still hold the job as `START_OUTCOME_UNKNOWN` or `TRACKING_LOST` while the run shows `Status: RUNNING`.

If either `Status` or `Queue Control State` shows `START_OUTCOME_UNKNOWN` or
`TRACKING_LOST`, pause new workflow actions and report both the Operation ID
and the returned status to the user. Check the original Operation ID with
`zap_operation_status`. If the response shows
`Crawl Stop: available` or `Scan Stop: available`, you can
[request a stop on the original run](#stopping-a-crawl-or-active-scan-after-worker-loss).
A replacement requires a new decision from the user.

Check `zap_operation_status` with the original Operation ID. The companion
records progress in PostgreSQL every two seconds by default. MCP checks
those observations during queue processing, with a five-second delay
between scheduled checks by default (`ZAP_SCAN_QUEUE_DISPATCH_INTERVAL_MS=5000`).
A verified final observation can release capacity even if nobody requests
status. MCP does not periodically ask ZAP for each job’s progress.

The worker still checks readiness, authorizes actions and handles explicit
stop requests. A legacy AJAX stop can check the crawler’s state to confirm
that it stopped. Report availability remains separate from job completion.

Use the original MCP Operation ID to look up the same job after reconnecting.
Active scans, HTTP Spider and Client Spider return a ZAP scan ID. AJAX Spider
acknowledges the start and MCP assigns a local tracking ID. A native scan
number such as `7` can also occur on another ZAP instance.

In v0.20.0, install the matching MCP ZAP companion add-on on each ZAP
instance, including single-instance deployments. MCP records the intended
instance and session before dispatch. Only a matching acknowledgement
confirms that ZAP accepted the job. HTTP Spider, Client Spider and AJAX
crawl status then include `Accepted by ZAP instance` and `Accepted in ZAP session`.
Use the original Operation ID to read those saved values from any MCP replica
sharing the job database and signing key, with the same authenticated client
and workspace. These values identify the accepting instance and add-on session
at the time of the acknowledgement.

If MCP cannot verify a destination, it will not start the job. If a start
request was sent and the acknowledgement is missing, malformed or identifies
a different destination, MCP keeps the original job for reconciliation.
Check the original Operation ID and avoid submitting a duplicate.

<span id="companion-engine-progress-observations-opt-in-postgresql"></span>

### Companion progress observations

**Every new queued crawl or active scan requires a compatible companion and
a working PostgreSQL observation writer.** This includes AJAX and externally
managed ZAP. Use PostgreSQL 16 or later, apply migrations through V21 and
install the companion from the same build as MCP. The bundled Compose
bootstrap provisions the database roles.

MCP checks the writer before admitting a new job, before preparing queued work
and again before dispatch. The companion must write a unique, short-lived value
for its instance and session. MCP must read and consume it in the same database
and schema within 15 seconds. These checks are separate from job progress and
apply even if automatic report saving is off.

If MCP reports `Companion observation writer unavailable`, check the companion
version, connection settings, writer registration and grants. No start request
was sent for that refusal. A previously queued job refused before dispatch
retains its Operation ID and reports `FAILED`. If ZAP already accepted the
work but no observation run ID was returned, MCP holds capacity for
reconciliation. Check the original Operation ID and avoid submitting a duplicate.

When only the writer is down, authorized clients can still read existing
status and saved reports if MCP can access their storage. A retry with a
matching idempotency key returns the existing job. Older HTTP Spider,
Client Spider and active jobs without an observation run ID remain readable.
MCP refuses to stop them using a native scan number alone.

Chart-managed ZAP now requires a private home, the matching companion and a
dedicated PostgreSQL writer. All three are enabled by default. Supply the
writer Secret, database access and instance binding described in the
[Helm guide](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#postgresql-reports).
Check for a fresh observation through MCP before relying on stop support.

Configure the ZAP container or process with:

| Environment variable | Required | Default / bounds |
| --- | --- | --- |
| `MCPZAP_OBSERVATION_POSTGRES_URL` | Yes | Use a `jdbc:postgresql:` URL for the same database and schema as MCP. Supply credentials separately and omit connection, login and socket timeout overrides. |
| `MCPZAP_OBSERVATION_POSTGRES_USERNAME` | Required (with authority binding) | Empty; use a dedicated non-superuser writer role per ZAP instance |
| `MCPZAP_OBSERVATION_POSTGRES_PASSWORD` | Recommended | Empty |
| `MCPZAP_OBSERVATION_POLL_INTERVAL_MS` | No | `2000` ms (clamped to `500`–`15000` ms) |

Use separate non-superuser `NOBYPASSRLS` PostgreSQL logins (`SESSION_USER`) for
migrations, MCP runtime, and each ZAP instance's companion add-on, and register
explicit writer and reader authority in `scan_engine_observation_writers` and
`scan_engine_observation_readers`:

- **Migrator role** owns the schema, applies Flyway migrations through V21, and
  manages `scan_engine_observation_writers` and `scan_engine_observation_readers`.
- **Add-on writer role** (one dedicated non-superuser `NOBYPASSRLS` login per ZAP
  instance, for example `mcp_zap_observer_<instance>`) receives
  `GRANT USAGE ON SCHEMA public` and
  `GRANT SELECT, INSERT, UPDATE ON TABLE scan_engine_observations`, with no
  access to `scan_jobs`, `scan_history_entries`, `prepared_auth_sessions`, `api_import_receipts`, `jwt_token_revocation`,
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

If you manage permissions separately, grant these V20 functions as the schema
owner. Substitute your schema and dedicated login names. Neither login needs
direct access to the probe table. Connect as the registered login without
switching roles.

```sql
GRANT EXECUTE ON FUNCTION public.mcp_zap_publish_observation_probe(text, text, text)
    TO mcp_zap_observer;
GRANT EXECUTE ON FUNCTION public.mcp_zap_consume_observation_probe(text, text, text, regclass)
    TO mcp_runtime;
```

Also apply the [V19 report view and function grants](../../scanning/findings-and-reports/#postgresql-permissions)
before starting MCP. These grants are required even when automatic saving is disabled.

When using authentication profiles, grant the MCP runtime role
`SELECT, INSERT, DELETE` on `prepared_auth_sessions` after V14. For example,
run `GRANT SELECT, INSERT, DELETE ON TABLE prepared_auth_sessions TO mcp_runtime`
as the table owner, substituting your runtime role. Keep this table inaccessible
to add-on writers and `PUBLIC`. MCP checks the table and grants at startup
when profiles are configured and before preparing a session.

Observations are read-only and strictly bound to the accepting `instance_id`,
`session_id`, `observation_run_id`, component, and (for numeric runs)
`native_scan_id`. Any MCP replica sharing the database and signing key displays
matching `Engine Observation ...` fields on authorized `zap_operation_status`
reads for the original Operation ID, even when the
queue holds the job after a worker stops. Freshness evaluates both the
source sample timestamp (`Engine Observed At`) and the database arrival
timestamp (`Engine Observation Recorded At`) so buffered samples flushed after a
database outage are labeled stale rather than fresh, and samples with future
source or database timestamps are labeled `invalid (future timestamp)`.

When a job is held in `START_OUTCOME_UNKNOWN` and has a **matching, non-future,
exact-bound** observation:

- **A fresh `RUNNING` observation** keeps the queue slot reserved under
  `START_OUTCOME_UNKNOWN`. `zap_operation_status` shows
  `Status: RUNNING` and current `Progress:` (numeric percentage for Active Scan,
  HTTP Spider, and Client Spider, or `unavailable (ZAP does not report a percentage)`
  for AJAX Spider), alongside `Queue Control State: START_OUTCOME_UNKNOWN` and
  `Controller Restrictions`.
- **Confirmed HTTP Spider cancellation** releases the slot with `Status: CANCELLED`
  after the companion confirms the requested stop on the original run.
- **Terminal `FINISHED` observation (uninterrupted Active Scan or HTTP Spider):**
  MCP atomically auto-settles the held `scan_jobs` row to terminal
  `Status: SUCCEEDED` (`Outcome: CONFIRMED_COMPLETE`, `Progress: 100%`) using
  the job's versioned launch receipt, clears the
  capacity hold, and releases the queue slot for waiting jobs.
- **Terminal `STOPPED_OUTCOME_UNKNOWN` observation (Client Spider, AJAX Spider,
  or an interrupted Active Scan / HTTP Spider):** MCP atomically auto-settles
  the held `scan_jobs` row to terminal `Status: STOPPED`
  (`Outcome: UNCONFIRMED`, with the companion's reported `Progress:`), clears
  the capacity hold, and releases the queue slot for waiting jobs.
- **Stale `RUNNING` samples, future timestamps, missing or mismatched observations,
  and removed or replaced runs (`MISSING`)** leave the job held. MCP shows
  `Status: START_OUTCOME_UNKNOWN`,
  `Progress: unknown (possible execution remains held)`, and the
  `Launch Attempt ID` and `Reconciliation Version` so an authorized operator can
  release the hold via `zap_scan_job_reconcile` after independently confirming
  the original execution stopped.

MCP checks for a terminal observation during queue maintenance and status
reads. The companion writes only its observations. MCP owns the job and
releases capacity. A late `RUNNING` sample cannot reopen a terminal job.

In v0.20.0 these final results can also resolve `TRACKING_LOST`. Check the
original Operation ID. MCP saves a verified result for the same run and
releases its slot, even if the original worker is offline. The regular
queue check does this even when nobody requests status. A completed run
needs no stop request.

While the job is held, a percentage of 100%, silence or a `MISSING`
observation cannot establish that the run finished. The companion treats
`MISSING` as its last observation for that run. If you see it, follow
[operator reconciliation](#operator-reconciliation).

Behavior by engine:

- **Active Scan (`ascan`)** binds the accepted scan object at start. A stop
  flag can appear before cleanup ends. The companion waits for completion
  evidence before reporting `FINISHED` for an uninterrupted run or `STOPPED`
  for an interruption. Removing or replacing the scan makes tracking unavailable.
- **HTTP Spider (`spider`)**: binds the accepted native scan object and
  controller instance at start, reporting `0`–`100%` and terminal `FINISHED` only
  when ZAP confirms uninterrupted completion at `100%`. A stop event tied to
  the exact request followed by termination can confirm `CANCELLED`. Other
  interruptions produce `STOPPED (outcome unconfirmed)`. Removal, controller
  reload or numeric ID reuse makes the observation unavailable.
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
exponential backoff. If a write fails after acceptance, the publisher retries
with the original source timestamp. An earlier successful check cannot guarantee
future writes. A stale sample does not confirm that the job is still running.
Allow time for database writes and queue checks when configuring the sampling
interval. An interval close to 15 seconds leaves little margin for delays.

Retained active-scan reporting can also save instance/session context observed
before dispatch. An older add-on may provide only a session. Status labels that
earlier observation separately because its identity lookup and start are two
requests.

In v0.20.0, a matching `RUNNING` observation can still show current progress
after MCP loses tracking. Both timestamps must be within the last 15 seconds
and neither can be in the future. For example, the original Operation ID can
return these fields on any authorized MCP replica.

```text
Status: RUNNING
Queue Control State: TRACKING_LOST
Controller Restrictions: Capacity remains held. This replica cannot take over the original worker.
Scan Stop: available
Progress: 82%
```

If the companion omits the percentage, current progress is `unknown`. Even
`Progress: 100%` with `Status: RUNNING` leaves the slot reserved.
An earlier stop request remains unconfirmed.

Once either timestamp is too old, the same ID returns `Status: TRACKING_LOST`
and `Last known progress: 82%` until a new observation arrives. MCP uses the
companion's last matching measurement, including a measured 0%. If that
measurement is unavailable or invalid, MCP uses the queue's saved percentage
above 0% or reports `unknown`.

### When progress stops arriving

A new job may show `UNKNOWN` while waiting for the first observation. The
15-second window starts when ZAP accepts the job. Waiting in the queue
does not count. If the first sample is overdue or either timestamp on the
latest running sample is stale, the next successful queue check places the
job on hold for [operator review](#operator-reconciliation). HTTP Spider,
Client Spider and active jobs use `TRACKING_LOST`. Legacy AJAX uses
`START_OUTCOME_UNKNOWN`. A matching `MISSING` observation can place a job
on hold immediately.

The slot stays reserved. MCP never treats silence, a database read error
or a percentage alone as proof of completion. Restore database access
before reviewing missing evidence. A recent database write still blocks
operator confirmation even if its source timestamp is old. The usual
stop-delivery safeguards also apply. A verified late result for the same
run can release the slot automatically. Keep checking the original ID
and avoid starting a replacement.

A timeout, malformed reply, lost worker claim or missing native scan ID does not
prove that a scan never started. An unresolved launch cannot be retried, replayed
as a dead-letter job or treated as cancelled merely to release its slot. Its
worker lease may expire while its capacity remains reserved. Other jobs can use
the remaining capacity.

Only failures known to precede native scan acceptance are eligible for the
bounded startup retry policy. Explicit engine-busy rejection follows the
separate waiting policy below. A late scan ID is accepted only while the exact
launch attempt and resolution version still own that work.

A stop during `STARTING` records intent while MCP waits for the start result.
MCP waits for a verified receipt before it can stop the original run.

<span id="stopping-a-crawl-after-worker-loss"></span>

### Stopping a crawl or active scan after worker loss

In v0.20.0, use the original Operation ID on any MCP replica. Reconnect as
the same client in the same workspace with permission to stop the run. The
replicas must share PostgreSQL and the Operation ID signing key. Install the
matching companion on each ZAP instance and enable progress observations.

1. Call `zap_operation_status` with the original `operationId`. A run can show
   `Status: RUNNING` while its queue control state is `START_OUTCOME_UNKNOWN`
   or `TRACKING_LOST`. The queue still reserves capacity.
2. If MCP reports `Crawl Stop: available` or `Scan Stop: available`, call
   `zap_operation_stop` with that same `operationId`. If the original worker still holds a live lease, it
   handles delivery. Another replica can deliver after the lease expires.
   MCP checks the saved instance, session, run, scan type and native number
   against a fresh observation. The companion verifies the original scan
   object again before acting.
3. Keep checking status with the same ID. Delivery marked `acknowledged`
   means the companion accepted the request. Wait for the final status
   before assuming the run has ended.

HTTP Spider can report `CANCELLED` when the companion can attribute the
stop to the request. Client Spider and interrupted active scans report
`STOPPED` with `Outcome: UNCONFIRMED` when termination is verified but
the cause is uncertain. An HTTP Spider or active scan that demonstrably
finished normally first keeps `SUCCEEDED`.

These safeguards apply while the original worker is online too. Older jobs
without a verified companion run ID remain readable. Neither replica can
stop one using a scan number alone. Before upgrading, let older runs
finish where possible.

With `TRACKING_LOST`, a stale or absent observation prevents a new stop
request. Restore the companion's database connection and check status
again. For a pending request, MCP waits within the
[cancellation window](#shared-cancellation-retry-window). Repeated calls
share one request. A lost reply leaves the slot held until the outcome is
known. For a missing run, follow [operator reconciliation](#operator-reconciliation).

A held AJAX crawl has only a global stop control. MCP refuses to use it after
worker loss. A missing start receipt or a changed engine session also prevents
delivery. If the original execution has independently been confirmed stopped,
follow [operator reconciliation](#operator-reconciliation).

## Restart and Ownership

Pause submissions, drain outstanding work and stop older MCP workers sharing
the engine or queue before upgrading. Check uncertain starts and cancellations
on the original installation. Older versions may reject newer job states or
discard receipt fields. Keep older workers offline after migration.

Completed jobs retain their stored outcomes and Operation IDs. Jobs that
have not started must meet the current routing and observation requirements.
If an older in-flight job has no verified companion run ID, MCP preserves its
receipt for review. It cannot recover progress from a native number alone.

### Queue ownership across MCP replicas

Configure every MCP replica with the same verified primary ZAP instance,
PostgreSQL queue, [signing key](#operation-id-signing) and client-to-workspace
mappings. Each replica checks the destination recorded for the job. Replicas
do not elect a primary or redirect work to a replacement session.

- Any worker can claim a queued job. It checks the original workspace, ZAP
  instance and session before preparing the job. For authenticated work, the
  original `authSessionId` must still be valid for that caller and destination.
- A conflicting primary or changed session causes a routing refusal. Even a
  temporarily misconfigured worker can fail a job that it claims. The original
  Operation ID remains readable. Correct the configuration before resubmitting.
- A queued job from an older version with no verifiable destination also fails
  when claimed, even with a single ZAP instance. Already accepted jobs keep
  their receipts. If a previous worker might have sent the start request, MCP
  keeps the capacity hold until the outcome is resolved.
- For a new v0.20.0 job, a retry with the same caller, idempotency key and
  inputs returns the original Operation ID if the record is retained and
  current admission checks pass. Quotas still apply. Authenticated retries
  require the original, unexpired `authSessionId` and an unchanged profile.
  After expiry, use the original Operation ID to read status.
- To replace a job after a confirmed routing refusal, submit a new request
  with a fresh key. Never replace a job while its start outcome is unknown.

### Upgrading PostgreSQL in place

1. Back up PostgreSQL, the private configuration, the ZAP profile and report
   files. Preserve the original database, schema, job and history tables,
   client identities, workspace mappings and [signing key](#operation-id-signing).
2. Use the configuration for your deployment below. Keep the checkout, Compose
   file and images on the same release. A v0.19.0 server image cannot run the
   v0.20.0 PostgreSQL bootstrap command. Keep older MCP workers offline. If
   updating components separately, upgrade every MCP replica before enabling
   the new companion writer. Older readers cannot verify
   [version 2 saved reports](../../scanning/findings-and-reports/#saved-reports-by-operation-id).
3. After startup, reconnect through MCP as the original authorized client and
   look up a known completed job with its original Operation ID. Check its
   saved report if available. If the job is missing, verify the database and
   workspace before submitting more work.

**Bundled Docker Compose.** Use the original installation directory and private
`.env`. Keep `COMPOSE_PROJECT_NAME`, `POSTGRES_DATA_VOLUME` (if set),
`POSTGRES_DB` and `LOCAL_ZAP_WORKPLACE_FOLDER` unchanged. The workspace
includes the ZAP instance identity in `zap-home` and report files in `zap-wrk`.
Use `POSTGRES_DB` to select the same database for bootstrap, MCP and the
companion. Leave `ZAP_SCAN_JOBS_STORE_POSTGRES_URL` unset so Compose can
derive the matching URL.

Keep the existing MCP and ZAP API keys and all four database passwords
(`POSTGRES_ADMIN_PASSWORD`, `POSTGRES_MIGRATOR_PASSWORD`,
`POSTGRES_MCP_PASSWORD` and `POSTGRES_ZAP_OBSERVER_PASSWORD`).
If settings are incomplete or authentication fails, restore the original
values from a secure backup. Do not regenerate credentials or remove the volume.
Keep these values in the installation's private `.env`. Unset shell overrides
before running either setup script. The bundled bootstrap expects a dedicated
`public` schema with the original migration owner. If it rejects the schema or
ZAP instance identity, check the database and workspace against your backup.

For a published release, set `IMAGE_TAG` to the matching tag and run
`./bin/bootstrap-local.sh --start`. The bootstrap service runs Flyway before
MCP starts. The v0.20.0 installer refuses `--force` when `.env` already exists.
For an existing local source build, use `./dev.sh` in the same checkout.
Both scripts check settings before startup. Direct Compose commands skip
the scripts' checks.

**External PostgreSQL.** Retain your existing deployment configuration,
`ZAP_SCAN_JOBS_STORE_POSTGRES_URL`, runtime credentials and migration role.
Switching to the bundled Compose database would select a different queue.
Use the `postgres` profile and your existing migration process. If you manage
migrations separately, apply the PostgreSQL migrations through V21 before
starting the new MCP workers. V12 creates the companion observation tables,
V13 adds active scan observations and V14 adds prepared authentication
references. V15 adds a nullable `routing_intent_json` text column to
`scan_jobs`. Apply the same change to a custom job table. Leave older rows
unchanged. V16 lets the companion record confirmed HTTP Spider cancellations.
V17 distinguishes an observed 0% from missing progress. If you use a custom
job table, add `zero_progress_measured BOOLEAN NOT NULL DEFAULT FALSE` to it
as well. Leave the default in place for older rows. V19 adds
[per-run report storage](../../scanning/findings-and-reports/#automatic-postgresql-reports).
V20 adds the [writer check and its two function grants](#companion-progress-observations).
V21 adds the observation fields for [same-pod restart recovery](#zap-container-restart-in-the-same-pod).
Drain older MCP and ZAP processes before upgrading. Apply the migrations
before starting the matching companion and MCP versions.
Include `beforeMigrate.sql` so Flyway can distinguish a fresh schema from an upgrade.
A missing URL or unavailable PostgreSQL store stops startup even
when the legacy job-store `fail-fast` setting is false.

### API import receipt grants

V18 adds `api_import_receipts`. Keep this table when upgrading to preserve
[import status](../../scanning/api-schema-imports/#import-receipts). The bundled
Compose bootstrap grants access to the runtime role. If you manage roles
separately, run this as the table owner after migration, substituting the
MCP runtime role for `mcp_runtime`.

```sql
GRANT SELECT,
      INSERT (receipt_id, requester_id, workspace_id, definition_type, source_kind),
      UPDATE (outcome, instance_id, session_id, updated_at)
ON TABLE public.api_import_receipts TO mcp_runtime;
```

Keep the table inaccessible to add-on writers and `PUBLIC`. MCP checks
receipt access before dispatch. If it cannot write the initial receipt,
the import stops before reaching ZAP.

### Moving to PostgreSQL

If your previous installation used SQLite or an in-memory queue, finish
outstanding work there and save any reports you need. Stop the old workers and
keep the old storage and settings intact. v0.20.0 has no automatic import.
A fresh PostgreSQL database has no previous jobs, launch receipts or history.
Preserving the signing key alone cannot make those Operation IDs usable.

Remove the `sqlite` profile and the obsolete `ZAP_SCAN_JOBS_STORE_BACKEND`,
`ZAP_SCAN_QUEUE_STORE_BACKEND` and `ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY`
settings. Use a separate installation directory for a fresh bundled Compose
database, or configure your provisioned PostgreSQL database and migrations.

### Controller replacement

Outstanding receipts are held conservatively after controller replacement.
Controller replacement alone does not establish ownership of a recorded native ID.

Adding a Postgres replica preserves another worker's live claimed work. When
that foreign ownership expires, recovery holds its receipts before using their
native IDs. An expired lease establishes lost liveness, not an idle engine.
Another worker cannot adopt an outstanding launch. An authorized caller can
still [request a stop for a verified crawl or active scan](#stopping-a-crawl-or-active-scan-after-worker-loss).

ZAP's endpoint, version and empty scan lists do not provide trustworthy proof of
engine identity. Do not rely on an old scan ID when ownership is unconfirmed.
A controller restart and a ZAP restart are different events, and native IDs can
be reused.
Keep engine lifecycle changes under the same operator's control. Outstanding
work can remain held after an engine restart or session replacement. The controller
cannot automatically detect every engine-only restart.

### ZAP container restart in the same pod

The Helm chart gives each managed ZAP container a new boot ID at startup.
The companion records it with the pod UID and each run’s progress in
PostgreSQL. After a restart, the companion can identify unfinished runs
from the immediately preceding container in the same pod. MCP releases
the matching slot automatically and preserves any confirmed final result.

Check `zap_operation_status` with the original Operation ID. For
`INTERRUPTED` with `Outcome: UNCONFIRMED`, treat progress as the last
measurement. If the response still shows a queue hold, check the same ID
again. The slot is released when MCP commits the interruption to PostgreSQL.
MCP does not rerun the job. A queued job tied
to the previous session can fail before launch. Check its status before
submitting new work in the current session.

A session change alone, a replacement pod, a missing observation or a run
without matching boot information cannot prove the original container
exited. If the job remains held, follow [operator reconciliation](#operator-reconciliation).

## Operation ID signing

Keep the same signing secret, PostgreSQL database, client and workspace to reuse a
`zop_` ID. Fresh bootstrap setups save `MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET`
in the private `.env`. Supply the same value to every MCP replica. If your
existing installation relies on `JWT_SECRET`, preserve its value and leave the
dedicated signing setting unset. An empty value suppresses that fallback.

For a new installation without a stable key, generate one with
`openssl rand -hex 32` and store it privately before issuing IDs.

**Helm deployments.** Starting with v0.20.0, every MCP pod checks its signing
key at startup, including a single replica. Missing, blank or known placeholder
values prevent startup. Reference the same Kubernetes Secret on every replica
and keep its value unchanged through a rolling update. The startup check
cannot compare keys across pods. After a rollout, reconnect with the same
client and workspace and use `zap_operation_status` with an existing ID.

**Compose upgrades.** If a custom service `env_file` supplies the signing key,
move the same value to the project's private `.env` before recreating MCP.
The Compose `environment` entry takes precedence over the service file.

Without a configured secret, IDs work only in the issuing process. Changing
the key invalidates previous IDs. Stored jobs and history remain available.

## Starting fresh with SQLite

This procedure applies only to older installations. See the
[v0.19.0 SQLite instructions](https://github.com/dtkmn/mcp-zap-server/blob/v0.19.0/docs/src/content/docs/operations/scan-queue-retry-policy.md#starting-fresh-with-sqlite).
For v0.20.0, follow [Moving to PostgreSQL](#moving-to-postgresql).

## Operator Reconciliation

Check the original Operation ID first. Use `zap_scan_job_reconcile` only
after independently confirming that the original execution of a held
`TRACKING_LOST` job has stopped. In v0.20.0 this also applies to an
unresolved `START_OUTCOME_UNKNOWN` receipt. A missing scan ID or an idle
snapshot alone is insufficient evidence.

For either hold in v0.20.0, a matching `RUNNING` observation received by
PostgreSQL within the last 15 seconds blocks manual release, even if the
companion clock is off. An older observation alone never releases the slot.
If the companion has not acknowledged a reserved stop, MCP blocks manual
confirmation until three seconds after the cancellation deadline. This
gives a request sent just before the deadline time to return. You still need
independent evidence of termination after that interval. A verified terminal
result can resolve the job during the interval.
If MCP cannot verify access to the run's observations or finds conflicting
run details, it keeps the slot reserved. Restore access or check the run
identity before retrying.

1. Fresh personal installs through Claude Code or Codex configure the local
   client as an operator during setup. On a shared deployment, use API-key or
   JWT authentication and authorization mode `enforce`. List your chosen operator's client ID in
   `ZAP_TRACKING_LOST_OPERATOR_CLIENT_IDS` and grant that client the exact
   `zap:scan:queue:reconcile` scope. Grant `mcp:tools:list` for discovery and
   `zap:scan:read` to read status. Use a dedicated operator credential in the
   job's workspace. With Docker Compose, pass the allowlist to the
   `mcp-server` service under `environment` in a Compose override and
   recreate that service. With Helm, supply it through `mcp.envFrom`.
2. Find the held entry in `zap_scan_history_list`. Open it with
   `zap_scan_history_get`. For an entry named `job:<jobId>`, take the
   `jobId` after the prefix and copy the `launchAttemptId` and
   `reconciliationVersion` from its metadata. The originating client can
   also supply these values from `zap_operation_status`
   using its own Operation ID. A ZAP scan ID such as `7` can be reused.
3. Call `zap_scan_job_reconcile` with `jobId`, `launchAttemptId`,
   `expectedResolutionVersion` and a short
   single-line `reason` of up to 512 characters describing how you verified
   the scan stopped. Keep credentials and sensitive target details out of it.

MCP checks the saved receipt again before acting. If a verified final result
has arrived for a `TRACKING_LOST` job, MCP saves and returns it without
recording an operator cancellation. For `START_OUTCOME_UNKNOWN` with a
verified result, MCP declines the confirmation. Check status to retrieve
the result.

When manual confirmation is needed and accepted, MCP saves the operator,
reason and completion time, marks the job `CANCELLED` and releases its slot.
The final scan result remains unknown. Reconciliation sends no command to
ZAP. If the job state or version changed, read its status again before
taking further action.

Before reconciliation, a trusted late receipt can still resolve
its exact launch attempt. The confirmation tool cannot attach a native scan ID
or adopt work after controller replacement.

Confirming one job releases only its own slot.

## Waiting for a Busy Engine

An explicit engine-busy rejection keeps the job `QUEUED (waiting for engine)` without consuming a startup attempt. The queue reuses the scan family's backoff settings, counting busy responses separately. The status tool shows the waiting reason and next retry time. Waiting jobs can be cancelled normally.

`ZAP_SCAN_QUEUE_ENGINE_BUSY_MAX_WAIT_MS` sets the maximum wait from the first busy response. The default is `180000` (three minutes); `0` disables waiting and fails immediately. Negative values are rejected. This limit applies to engine-busy waiting, not time spent queued before the first launch attempt. It is separate from the startup retry budget.

The queue stores the first waiting timestamp and backoff count with the job. PostgreSQL workers use that original deadline after a handoff. On the next dispatch cycle after expiry, the job becomes `FAILED` with a timeout reason, even if capacity is full or its next retry is later. For a start already in flight, the HTTP connection and read timeouts above still apply.

Engine integrations identify explicit busy responses; the queue does not guess from error-message text. ZAP's `scan_in_progress` launch response is currently recognized. Other failures follow the launch-outcome rules above; an unknown outcome does not consume retries by launching another scan. This handles the period when AJAX Spider reports stopped but ZAP is still cleaning up; it does not repair ZAP's immediate-stop error.

Configure this environment variable alongside the existing retry controls in `.env`/Docker Compose or your deployment's environment settings. PostgreSQL deployments require migration V7, which adds the two busy-wait fields; standard Flyway startup and the Helm migration bundle include it.

## Shared Cancellation Retry Window

`ZAP_SCAN_QUEUE_CANCEL_MAX_WAIT_MS` (`zap.scan.queue.cancel-max-wait-ms`) sets the window for stop requests on running jobs. The same window applies when you cancel an AJAX Spider during startup. It defaults to `30000` (30 seconds) and must be positive. AJAX retries use the existing spider backoff without consuming startup attempts.

The former `ZAP_SCAN_QUEUE_AJAX_CANCEL_MAX_WAIT_MS` environment variable and `zap.scan.queue.ajax-cancel-max-wait-ms` property remain fallback aliases for this shared setting. The new setting takes precedence. Configure it in `.env`/Docker Compose, deployment environment variables, or Helm's `mcp.env` list.

The deadline survives worker changes and PostgreSQL-backed restarts.
Repeating a pending request preserves that deadline. When the window expires,
the job may still be running.

- **HTTP Spider, Client Spider and Active Scan** require fresh evidence for
  one delivery. If the deadline passes before MCP could send the request,
  check status for availability and request a stop again. Once the request
  may have reached the companion, MCP will not send it again. A matching
  terminal observation can still release the slot after the deadline.
- **AJAX Spider** retries during the window as long as its worker retains
  control. An explicit cancellation after expiry opens a new window. A slow
  AJAX stop can delay other queue changes while MCP verifies termination.

## AJAX Cancellation During Startup

Cancelling an AJAX queue job records a durable cancellation request. If ZAP rejects the stop while its crawler initializes, the job shows `cancellation pending` and the queue retries using the spider family's backoff. Stop failures do not consume startup attempts, and a generic ZAP internal error is not interpreted as proof of initialization.

The job retains its AJAX slot until native status confirms the crawler is stopped. Cancelling a job whose start is already in flight also retains ownership. If startup never returns a scan ID, or persisted jobs disagree about who owns the crawler, the queue does not issue a global stop and cancellation remains unconfirmed. Ordinary queued jobs that have not started are cancelled immediately without calling ZAP.

AJAX crawl starts and cancellations share a lifecycle lock, including across PostgreSQL workers, because ZAP's stop API is global. Use the same job store for all replicas controlling one ZAP instance, and do not start unrelated AJAX crawls through ZAP's API/UI while this server owns it: synthetic AJAX IDs cannot fence those external callers.

If an AJAX start returns its ID after a cancellation request, the queue records it against the same launch attempt. Timeout alone does not request cancellation. An existing cancellation request remains pending and uses the same stop retry window. Delayed responses must still match the job's launch attempt and resolution version; they cannot take ownership of a resolved attempt.

The cancellation deadline bounds retry scheduling, separately from the connection and read timeouts above. An AJAX stop can outlast the cancellation window. MCP keeps the AJAX lifecycle lock until the call returns. A timed-out stop leaves cancellation unconfirmed. PostgreSQL deployments require migration V8, included in the application and Helm migration bundles.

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

## Retryable Errors

Auto-retry applies to transient startup failures known to occur before native dispatch. A possible accepted start remains held instead.

Temporary database read errors preserve the original job and receipt for
the next queue check. They do not restart the scan, consume startup attempts
or trigger a fallback request to ZAP.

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
- if failover is too aggressive during long startup or database operations, raise `ZAP_SCAN_QUEUE_CLAIM_LEASE_MS`
- if transient failures cause queue churn, increase backoff or lower max attempts
