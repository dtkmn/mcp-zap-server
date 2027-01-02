---
title: "Queue Coordinator and Worker Claims"
editUrl: false
description: "Understand claim-based HA queue execution and the optional coordinator leadership signals."
---
## Objective

PostgreSQL records which worker holds each job claim. Each MCP worker generates
its own ID at startup and keeps it until the worker stops. During a rolling
update, the replacement gets a new ID even if it uses the same coordinator
label as the retiring worker.

## Default Behavior

- `single-node` backend: each process reports local leadership
- `postgres-lock` backend: replicas still compete for a Postgres advisory lock, but normal queue dispatch no longer depends on that lock

Dispatch ownership comes from durable worker claims. Coordinator leadership
does not restrict normal dispatch to one replica.

## Configuration

Starting with v0.20.0, even a single MCP controller requires PostgreSQL.
Use the `postgres` profile and point all replicas at the
[same job database](../scan-queue-retry-policy/#restart-and-ownership).
The `postgres-lock` setting controls leadership. It uses the job database
connection settings unless you override them for the coordinator.

```yaml
zap:
  scan:
    queue:
      claim-lease-ms: 15000
      coordinator:
        backend: single-node
        node-id: mcp-zap-node-1
        postgres:
          url: jdbc:postgresql://postgres:5432/mcp_zap
          username: mcp
          password: secret
          advisory-lock-key: 861001
          heartbeat-interval-ms: 5000
          fail-fast: false
```

Environment variables:

- `ZAP_SCAN_QUEUE_CLAIM_LEASE_MS`
- `ZAP_SCAN_QUEUE_COORDINATOR_BACKEND`
- `ZAP_SCAN_QUEUE_COORDINATOR_NODE_ID`
- `ZAP_SCAN_QUEUE_COORDINATOR_POSTGRES_URL`
- `ZAP_SCAN_QUEUE_COORDINATOR_POSTGRES_USERNAME`
- `ZAP_SCAN_QUEUE_COORDINATOR_POSTGRES_PASSWORD`
- `ZAP_SCAN_QUEUE_COORDINATOR_POSTGRES_ADVISORY_LOCK_KEY`
- `ZAP_SCAN_QUEUE_COORDINATOR_POSTGRES_HEARTBEAT_INTERVAL_MS`
- `ZAP_SCAN_QUEUE_COORDINATOR_POSTGRES_FAIL_FAST`

## Runtime Semantics

- any replica can admit queued jobs into shared durable `scan_jobs` state
- any replica can serve durable read paths and job mutations
- any replica can claim queued work and start an authorized job. The companion records progress in PostgreSQL
- running scans keep a renewable claim lease
- if a worker disappears and its lease expires, outstanding launch receipts are held as `START_OUTCOME_UNKNOWN`; another replica does not automatically adopt the stored ZAP scan ID
- a worker checks its claim before applying a running job’s observations. Held jobs use their recorded launch attempt and version
- lease renewal keeps the same fence; reclaim after expiry creates a new fence
- a late scan ID is accepted only for its exact outstanding launch attempt and resolution version; rejecting a stale result does not prove that its scan stopped
- queued active/spider capacity is checked under the Postgres queue mutation boundary so replicas cannot over-claim the same global capacity slot
- queue admission supports an optional client-generated `idempotencyKey`; a safe retry returns the existing durable job rather than creating a duplicate
- queue status responses show the claim owner and expiry. Match the `Claim Owner`
  UUID to `workerNodeId` in the MCP startup log. The `coordinatorNodeId` label
  can be shared by several workers.

`START_OUTCOME_UNKNOWN` and `TRACKING_LOST` jobs retain their capacity reservations, and ZAP may
still be running the scan. An authorized client can
[request a stop for an eligible crawl or active scan](../scan-queue-retry-policy/#stopping-a-crawl-or-active-scan-after-worker-loss)
on another replica. The new replica does not take ownership of the run.
See [Restart and Ownership](../scan-queue-retry-policy/#restart-and-ownership)
for the recovery limitations.

## Observability

Metrics:

- `mcp.zap.queue.leadership.is_leader`
- `mcp.zap.queue.leadership.transitions`
- `mcp.zap.queue.leadership.failures`
- `mcp.zap.queue.claim.events`

Queue claim events include:

- `queued_claimed`
- `running_recovered`
- `expired_claim_recovered`
- `renewed`
- `conflict`

## Failure Test Scenario

1. start 2 replicas with shared queue state
2. submit queued jobs and confirm no duplicate scan starts
3. confirm a running job has a recorded native scan ID, then terminate its worker
4. wait for the claim lease to expire and another worker to process the queue
5. while the launch remains unresolved, verify the queue control state is `START_OUTCOME_UNKNOWN` with capacity reserved and no duplicate start. A fresh companion observation can still show `RUNNING`
6. confirm a matching final observation releases the slot without a status request, then read the result from another replica with the original Operation ID

If you use `postgres-lock`, also verify the coordinator leadership metrics still behave as expected.

## Troubleshooting

- MCP replicas fail with missing-schema errors:
  - run Flyway migrations before scaling replicas
  - verify `scan_jobs` and `scan_history_entries` in the job database and `jwt_token_revocation` in the configured PostgreSQL revocation store if used
- A job remains held after worker loss:
  - this is expected for an outstanding launch whose ownership is unconfirmed; a saved scan ID alone does not permit adoption
  - preserve the job database and avoid submitting a replacement scan to bypass the hold
- Claims expire unexpectedly:
  - verify worker clocks are reasonably in sync
  - confirm Flyway/schema readiness completed and `claim_owner_id`, `claim_fence_id`, `claim_heartbeat_at`, and `claim_expires_at` columns are present in `scan_jobs`
  - increase `ZAP_SCAN_QUEUE_CLAIM_LEASE_MS` if startup or database operations can legitimately run longer
- Duplicate queued jobs after client retry:
  - provide a stable `idempotencyKey` when submitting queued scans
  - reuse the same key only for the same logical request payload
