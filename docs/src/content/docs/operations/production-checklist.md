---
title: "Production Readiness Checklist"
editUrl: false
description: "Use this checklist before exposing MCP ZAP Server outside a single-user development setup."
---
Use this checklist before exposing MCP ZAP Server outside a single-user development setup.

For a first private AWS evaluation, follow [AWS EC2 with Docker Compose](../aws-ec2-compose/). It includes the single-instance example, verification and cleanup; review this checklist before expanding that setup.
For Kubernetes, follow the [private EKS deployment guidance](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#first-private-eks-deployment) and review the chart's storage and egress requirements.

## 1. Image and Release Control

- [ ] Verify that `zaproxy/zap-stable` uses the approved image digest. A release tag can be republished.
- [ ] Pin the MCP server image to an explicit application version.
- [ ] Verify required add-ons are installed explicitly for the features you plan to use.
- [ ] Avoid mutable `latest` tags in production release manifests.

## 2. Network Boundaries

- [ ] Keep the ZAP API on private networking only.
- [ ] Use HTTPS for non-local MCP access, including internal load balancers; verify the certificate and hostname.
- [ ] Use a maintained TLS gateway, an explicitly configured TLS Ingress or an encrypted private access path for MCP. [Migrate retired ingress-nginx routes](../local-ha-compose/#tls-routing-and-upgrades) before applying the private HA or GCP profiles.
- [ ] Add network rules so only trusted clients can reach `/mcp`.
- [ ] Use a trusted Kubernetes namespace. Restrict who can create or relabel pods and change network policies. Reserve the `mcp-zap-server.io/zap-client` label for this release's MCP pods.
- [ ] Verify that the cluster enforces NetworkPolicy. Check live ZAP status through each MCP replica and confirm unrelated pods in the same and other namespaces cannot connect to the ZAP Service or pod. Review additive policies and the actual VPC, pod, service and node address ranges.
- [ ] Review hosting-node access separately: Kubernetes NetworkPolicy permits traffic to and from the node hosting a pod. Verify node-service authentication and add host or CNI-specific controls when that access must be blocked; see the [Helm network policy boundaries](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#network-policy).
- [ ] Configure authorized scan-target egress separately from MCP ingress. Account for required ZAP add-on and background update/version requests; inspect the active passive rule when completion stalls. See the [Helm egress guidance](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#zap-web-egress-and-background-requests).

## 3. Authentication and Secrets

- [ ] Enable authentication on the MCP server.
- [ ] Use JWT for shared or internet-reachable deployments.
- [ ] Keep `MCP_SECURITY_AUTHORIZATION_MODE=enforce`.
- [ ] Define per-client scope sets instead of sharing one broad key.
- [ ] Disable wildcard scopes once migration is complete.
- [ ] Replace placeholder values for `ZAP_API_KEY`, `MCP_API_KEY`, and `JWT_SECRET`.
- [ ] Rotate API keys and JWT secrets on a schedule and after incidents.

## 4. Scan Scope and Safety

- [ ] Leave `ZAP_URL_VALIDATION_ENABLED=true`.
- [ ] Keep `ZAP_ALLOW_LOCALHOST=false` and `ZAP_ALLOW_PRIVATE_NETWORKS=false` outside isolated lab environments.
- [ ] Set `ZAP_URL_WHITELIST` or enforce scope through ZAP contexts.
- [ ] Use dedicated ZAP instances per trust boundary.

## 5. Capacity and Isolation

- [ ] Keep ZAP as a single stateful replica. Scale the MCP layer horizontally instead.
- [ ] Size ZAP using measurements from representative scan workloads.
- [ ] Review [HTTP crawl limits](../../scanning/scan-execution-modes/#http-crawl-limits) before upgrading to v0.20.0. The default rises from 10 to 1,000 children per node, which can increase target traffic.
- [ ] Keep concurrency limits conservative until you have target-specific data.
- [ ] Keep `MCP_PROTECTION_ENABLED=true`.
- [ ] Tune workspace quotas and backpressure to match one real ZAP runtime.
- [ ] For file reports or automation, persist `/zap/wrk` and verify both MCP and ZAP see the same files. Helm shares the PVC by default. PostgreSQL per-run reports do not need this mount.
- [ ] For Helm, provision any `zap.persistence.existingClaim` and verify its real access mode and UID/GID permissions.
- [ ] If enabling OpenAPI content staging, use the [single-writer storage configuration](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#openapi-content-import-storage), separate staging from report/automation mounts, and use `Recreate` for MCP. Migrate and verify existing files before changing `workspaceSubPath`; do not assume EFS/NFS or multiple writers are supported.
- [ ] Before moving an older chart-managed workspace to `existingClaim` or RWX, identify its actual live PVC and verify `helm.sh/resource-policy=keep` before changing ownership. Quiesce all writers, verify a consistent backup/restore, migrate required files with the destination's real UID/GID permissions, and validate both workloads before retiring the old volume; follow the [Helm workspace preservation procedure](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#preserve-the-workspace-before-changing-claims).
- [ ] Prove backup/restore and review PVC retention, namespace deletion and uninstall consequences.

## 6. HA and State Management

- [ ] Before upgrading to v0.20.0, [stop all older MCP workers](../scan-queue-retry-policy/#restart-and-ownership) sharing the engine or queue.
- [ ] Keep jobs and retained JSON on shared PostgreSQL. Review automatic saving, expiry, storage limits and backup retention. Back up file reports separately.
- [ ] Activate the `postgres` profile and verify database migrations through V21. Apply the [observation writer and reader grants](../scan-queue-retry-policy/#companion-progress-observations), [API import receipt grants](../scan-queue-retry-policy/#api-import-receipt-grants) and [report grants](../../scanning/findings-and-reports/#postgresql-permissions).
- [ ] Verify [queue ownership](../scan-queue-retry-policy/#queue-ownership-across-mcp-replicas) by configuring the same primary on all replicas and installing the matching companion add-on on every ZAP instance.
- [ ] Preserve the [Operation ID signing secret](../scan-queue-retry-policy/#operation-id-signing) across restarts and replicas.
- [ ] Before upgrading, let older jobs without companion run IDs finish. For HTTP Spider, Client Spider and active scan stops, verify the matching companion and [PostgreSQL observations](../scan-queue-retry-policy/#companion-progress-observations) on every ZAP instance.
- [ ] Use shared PostgreSQL JWT revocation for multiple replicas or revocations that must survive restart; in Helm configure `mcp.security.jwt.revocation`, not raw duplicate environment entries.
- [ ] Set a sane queue claim lease with `ZAP_SCAN_QUEUE_CLAIM_LEASE_MS`.
- [ ] With multiple replicas, verify session affinity through the actual client route, including initialization, follow-up calls and streaming. A gateway routing directly to pods bypasses Service `ClientIP` affinity.
- [ ] For planned MCP replacements, allow capacity for the extra pod. Check that the Helm `mcp.preStopSleepSeconds` delay covers route updates and leaves enough time for shutdown within `mcp.terminationGracePeriodSeconds`.
- [ ] Test status and report reads through the Service during a rolling update. If the pod holding the MCP session exits, initialize a new session and use the same Operation ID to continue.
- [ ] On worker loss, check the original Operation ID through another replica. An unresolved launch retains capacity after lease expiry. A fresh observation can show `RUNNING` alongside a queue hold. Verify a matching final result releases the slot without a duplicate start.
- [ ] For a [crawl or active scan that supports stopping after worker loss](../scan-queue-retry-policy/#stopping-a-crawl-or-active-scan-after-worker-loss), request a stop from another replica with the original Operation ID. Confirm that the queue reserves capacity until termination is verified. Review the [recovery limitations](../scan-queue-retry-policy/#restart-and-ownership) for other jobs.
- [ ] Validate that no duplicate scan starts occur during failover or restart.

## 7. Observability and Operations

- [ ] Monitor `/actuator/health`, queue depth, scan durations, and ZAP availability.
- [ ] Use `/actuator/health/readiness` for MCP routing and optional startup checks. Keep TCP liveness independent of ZAP and PostgreSQL.
- [ ] During a ZAP outage, verify the Service still returns saved status and available reports using the original Operation ID. Confirm aggregate health detects primary ZAP loss and recovers when mandatory outbound settings can be applied again.
- [ ] Keep `/actuator/metrics`, `/actuator/prometheus`, and `/actuator/auditevents` on private or authenticated access paths only.
- [ ] Monitor `mcp.zap.http.requests`, `mcp.zap.auth.events`, `mcp.zap.authorization.decisions`, `mcp.zap.tool.executions`, `mcp.zap.queue.jobs`, and `mcp.zap.audit.events`.
- [ ] Monitor `mcp.protection.rate_limited`, `mcp.protection.workspace_quota_rejections`, and `mcp.protection.backpressure_rejections`.
- [ ] Alert on repeated scan retries, stuck `RUNNING` jobs, and authentication failures.
- [ ] Alert on sustained `429` rates so you can distinguish client abuse from capacity saturation.
- [ ] Preserve `X-Correlation-Id` through reverse proxies.
- [ ] Keep structured logs for both the MCP service and ZAP.
- [ ] Retain scan history long enough to cover release sign-off, pilot support, and incident review.

## 8. Pre-Go-Live Validation

- [ ] Smoke-test crawl, attack, report generation followed by MCP readback, and authenticated scanning against a staging target.
- [ ] For Helm, test a clean installation and a migration-bearing upgrade against a disposable database; lint/render checks alone do not test hook ordering.
- [ ] Run `zap_scan_history_list`, `zap_scan_history_release_evidence`, and `zap_scan_history_customer_handoff` after the smoke test. Attach raw JSON only to the internal record, and attach the curated summary to customer-facing packages.
- [ ] Confirm the deployed MCP endpoint requires auth and the ZAP endpoint is not reachable from untrusted networks.
- [ ] Re-run this checklist whenever you change image tags, add-ons, exposure model, or queue backend.
