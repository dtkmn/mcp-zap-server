---
title: "Scan Queue Retry and Backoff Policy"
editUrl: false
description: "Retry budgets, uncertain-start holds and cancellation for queued scans."
---
## Scope

This policy applies to queue-managed scan job families:

- `ACTIVE_SCAN`, `ACTIVE_SCAN_AS_USER`
- `SPIDER_SCAN`, `SPIDER_SCAN_AS_USER`, `AJAX_SPIDER`
- `CLIENT_SPIDER` (in `v0.13.0`; see [Client Spider](../../scanning/client-spider/))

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
| `START_OUTCOME_UNKNOWN` | ZAP may have accepted the start, but its outcome is unconfirmed | Reserved |
| `RUNNING` | The accepted native scan ID is recorded | Reserved until completion or cancellation is established |
| `TRACKING_LOST` (unreleased) | ZAP no longer recognizes the saved HTTP Spider, Active Scan or Client Spider ID. The final scan result is unknown. | Reserved until an operator confirms the original scan has stopped |

If your client receives `START_OUTCOME_UNKNOWN` or `TRACKING_LOST`, stop the
workflow and report the Operation ID and returned status to the user. A
replacement scan requires a new decision from the user.

Checking a queued operation by its Operation ID returns the latest saved status and any unresolved cleanup jobs you can access. The queue updates progress on its scheduled tick, so two status requests between ticks can return the same percentage.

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

When upgrading to a version that reports `TRACKING_LOST`, stop all earlier MCP
workers sharing the engine and queue before starting the new version. Earlier
versions cannot account for this held state. Keep the new version in place
while a tracking-lost job remains in the job store.

When upgrading from a version without launch receipts, drain outstanding work
where possible, then stop all old controllers before starting receipt-aware
workers. Preserve the job database and journal and apply migration V9 for Postgres.
Surviving work may remain held; current MCP tools cannot manually resume it.
Do not run old and new workers against the same engine and queue during this
upgrade: older workers
do not understand the held launch states. Normal joins among receipt-aware
workers follow the ownership rules below. Do not downgrade to an older controller
while outstanding receipt-bearing work remains.

Postgres stores retain launch attempts and accepted scan receipts with their job
records. Migration V9 adds the launch receipt fields. An explicitly configured
Postgres store must initialize successfully. A missing URL or unavailable store
stops startup even when the legacy job-store `fail-fast` setting is false.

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

To use a `zop_` Operation ID after an MCP restart, keep the same job database,
signing key, client and workspace. MCP loads one key at startup, in this order.

1. `MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET` (Spring property
   `mcp.server.guided.operation-signing-secret`).
2. An existing `JWT_SECRET`, even when JWT authentication is disabled.
3. For SQLite only, a private `operation-signing.key` file in `MCP_DATA_DIRECTORY`.
   MCP generates this file on first use. Keep it with the database and
   `controller.lock` in your private backup. If the file is lost or changed,
   restore the matching backup before restarting MCP.

**PostgreSQL requires a shared secret.** Generate a dedicated value once with
`openssl rand -hex 32` and supply it to every MCP replica through your secret
manager or private Compose `.env`. Use a different value for each independent
deployment. MCP rejects placeholders and configured keys shorter than 32
characters. Keep signing secrets separate from API keys.

If first startup stops after writing the file but before SQLite records its
fingerprint, MCP reports an unpaired key. Preserve the state directory. Restore
a matching backup or set a new dedicated signing secret and keep it configured
on subsequent restarts. MCP leaves the unpaired file untouched.

Changing the effective key invalidates previously issued IDs. If you rely on
the JWT fallback, rotating `JWT_SECRET` also changes the Operation ID key.
Finish outstanding operations before switching keys and restart all replicas
together. IDs signed with an earlier process-only key cannot be recovered after
that process exits. The stored job and history records remain available.

## Starting fresh with SQLite

Upgrading from the old `in-memory` job backend starts an empty SQLite queue.
Existing job IDs, queued work and launch receipts do not transfer. MCP refuses
to open a queue directory containing the old `launches.properties` journal.

1. Pause new submissions on the old installation. Finish or stop outstanding
   jobs and confirm their outcomes there. If a start or cancellation is still
   uncertain, keep submissions paused and resolve it before switching.
2. Stop the old MCP controller and keep its private queue directory or volume
   intact. Keep the existing ZAP workspace, reports and credentials.
3. Remove the old job backend setting and give the new controller an unused
   private queue directory or volume. SQLite is the default without the `postgres` profile. Keep using that same storage for
   subsequent SQLite restarts and upgrades.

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

**Standalone Java.** Remove `ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY`. Use the default
`~/.mcp-zap/data` or set `MCP_DATA_DIRECTORY` to a fresh, private absolute path.

**Helm.** With the default SQLite profile selection, point
`mcp.launchSafety.persistence.existingClaim` at a fresh, writable MCP-only PVC. Retain the old PVC. See the [Helm storage instructions](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#scan-launch-safety-storage).

## Operator Reconciliation

An operator can use `zap_scan_job_reconcile` to release one `TRACKING_LOST`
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

## Shared Cancellation and Cleanup Retry Window

`ZAP_SCAN_QUEUE_CANCEL_MAX_WAIT_MS` (`zap.scan.queue.cancel-max-wait-ms`) sets one stop retry window for cancellation of running queue jobs, AJAX cancellation during startup, and abandoned active, traditional Spider, or Client Spider cleanup. It defaults to `30000` (30 seconds) and must be positive. All paths use the scan family's existing backoff without consuming startup attempts.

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

## Late Scan Receipts and Existing Cleanup Jobs

When an active scan, traditional Spider, or Client Spider returns a delayed native ID, the queue records it against the same unresolved launch attempt. This includes authenticated scans. The job can then resume status tracking, or finish an explicitly requested cancellation. A late receipt cannot change an already resolved attempt, and does not authorize stopping an unrelated or reused native ID.

Cleanup jobs retained from earlier versions remain visible with `Cleanup for Job ID` / `cleanupForJob`. They retain their scan family's capacity and use the shared cancellation retry window. They cannot be retried or replayed as new scans. Both SQLite and PostgreSQL retain these jobs.

After the retry deadline, an unresolved cleanup remains visible as cancellation unconfirmed and continues to reserve capacity. Background status polling can confirm the scan has finished. The current MCP catalog has no generic cleanup-job control. Historical cleanup-job IDs cannot be used as Operation IDs. Controller or engine replacement does not establish ownership of a saved native ID, and the current MCP catalog cannot manually clear a resulting hold.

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
