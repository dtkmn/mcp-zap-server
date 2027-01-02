---
title: "Multi-Replica Deployment Requirements"
editUrl: false
description: "State, session affinity, and recovery requirements for deployments with multiple MCP replicas."
---
The public repository provides a single-node local Compose stack and a Helm
chart. It does not include a runnable local HA Compose simulation: the legacy
`ha.sh` helper depends on `docker-compose.ha.yml` and an nginx template that are
not distributed here. Do not use that helper as an installation path.

For a local evaluation, use the [first-run guide](../../getting-started/self-serve-first-run/).
For Kubernetes deployment, use the [Helm guide](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md).

## Requirements Before Scaling

Multiple MCP replicas require deployment-specific configuration and validation:

- Activate the `postgres` profile on every replica and use one shared database
  for jobs and [scan history](../scan-history-ledger/). When upgrading to
  v0.20.0, [stop all older workers](../scan-queue-retry-policy/#restart-and-ownership)
  and apply the PostgreSQL migrations through V21, including the
  [writer checks](../scan-queue-retry-policy/#companion-progress-observations) and
  [report permissions](../../scanning/findings-and-reports/#postgresql-permissions).
- Configure every replica with the same verified primary ZAP instance and
  matching companion add-on. A worker that claims a job with a conflicting
  destination [refuses the job](../scan-queue-retry-policy/#queue-ownership-across-mcp-replicas).
- Provide the same [Operation ID signing secret](../scan-queue-retry-policy/#operation-id-signing)
  to each replica. Preserve it across replacements.
- Choose a claim lease suitable for the deployment. MCP assigns each worker a
  unique ID at startup. See [Queue Coordinator and Worker Claims](../queue-coordinator-leader-election/).
- Verify session affinity from initialization through subsequent calls. The HA
  profile uses `ClientIP` on the private MCP Service. A gateway that sends
  traffic directly to pods bypasses this setting. Configure affinity on the
  gateway and test with the intended client.
- Use shared JWT revocation state when JWT authentication must remain consistent
  across replicas. See the [JWT rotation runbook](../../security-modes/jwt-key-rotation-runbook/).
- Keep one ZAP runtime per trust boundary. Adding MCP replicas does not replicate
  ZAP's scanner state or remove ZAP as a single point of failure.

## TLS routing and upgrades

The HA and GCP profiles in v0.20.0 no longer create an Ingress. If you used
the [retired community ingress-nginx controller](https://kubernetes.io/blog/2025/11/11/ingress-nginx-retirement/),
[migrate the route before upgrading](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#migrate-from-ingress-nginx).
Applying the new values can remove the old Ingress and its network permissions.

Use a maintained HTTPS gateway or explicitly configure a TLS Ingress for
MCP. Keep ZAP private. Verify the certificate, block plaintext access and
check that streaming responses reach clients without buffering. A transport
session stays in one pod's memory. If that pod is replaced, initialize a
new session and use the original Operation ID to read the job.

## Recovery Validation

During a controlled worker replacement, reconnect to another MCP replica
with the original Operation ID. After the lease expires, an unresolved
launch can show `START_OUTCOME_UNKNOWN` as its queue control state while a
fresh companion observation shows `RUNNING`. The hold reserves capacity.
Verify that the job is never started twice and that a matching final
observation can settle it even if the original worker never returns.

When `Crawl Stop: available` or `Scan Stop: available` appears, verify the original client can
[stop the crawl or active scan](../scan-queue-retry-policy/#stopping-a-crawl-or-active-scan-after-worker-loss)
through another replica with the same Operation ID. The job stays held until
termination is confirmed. Review
[Restart and Ownership](../scan-queue-retry-policy/#restart-and-ownership) before
relying on worker replacement. Also test session affinity, authentication,
evidence retention, and the deployment's database and ZAP recovery procedures.

Use the [Production Readiness Checklist](../production-checklist/) and
[Production Simulation Runbook](../production-simulation-runbook/) to record
those checks. The default local Compose stack does not validate this topology.
