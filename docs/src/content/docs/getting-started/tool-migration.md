---
title: "Migrating Older Clients"
editUrl: false
description: "Update tool calls, permissions, and scan tracking when upgrading an older client."
---
<a id="upgrading-to-guided-tools"></a>

Use this guide when upgrading an installation or client that used the former expert interface or started scans directly. For a new installation, start with the [scan tools](../tool-surfaces/) and [scan-to-evidence workflow](../../scanning/mcp-client-scan-to-evidence/).

## Status and stop in v0.20.0

**Breaking change.** Both crawls and active scans use the same two tools. v0.20.0 removes all four former names. There is no alias period.

| Removed tool | Replacement | Required scope |
| --- | --- | --- |
| `zap_crawl_status` | `zap_operation_status` | `zap:scan:read` |
| `zap_attack_status` | `zap_operation_status` | `zap:scan:read` |
| `zap_crawl_stop` | `zap_operation_stop` | `zap:scan:stop` |
| `zap_attack_stop` | `zap_operation_stop` | `zap:scan:stop` |

For a crawl or active scan, send the original queued Operation ID returned by `zap_crawl_start` or `zap_attack_start` to either tool.

```json
{"operationId": "<original Operation ID>"}
```

MCP verifies the ID and determines the operation type. A stop request can be pending. Check `zap_operation_status` with the same ID for the final outcome. Neither tool accepts direct handles, raw scan numbers or queue job IDs. [Preserve the queued job, signing key, client and workspace](#existing-operation-handles) to reuse an ID across upgrades.

`zap_operation_status` also accepts the Operation ID from `zap_target_import` for a [read-only import receipt](../../scanning/api-schema-imports/#import-receipts). Imports cannot be stopped with `zap_operation_stop`.

### Review permissions before switching

Reading status and stopping an operation still require separate permissions. Each new tool covers **both** crawls and active scans owned by the caller. If a rule allowed only crawl cancellation, granting `zap_operation_stop` would also permit active-scan cancellation. The built-in policy cannot express a restriction by operation type. Withhold that grant if you require that distinction.

Update explicit allow and deny lists, integrations and cached tool catalogs. A [runtime policy bundle](../../operations/runtime-policy-bundles/) naming a removed tool is invalid. Enforcement blocks calls with an invalid bundle, even if its default is `allow`. Dry-run mode reports the decision without blocking calls.

### Coordinate the upgrade

1. Keep earlier clients, CI helpers and policies paired with their matching server version until you can switch them together.
2. Pause submissions and stop the old workers before the database upgrade. Do not route clients to a mixture of old and new MCP pods. Each version recognizes different tool names.
3. Start the upgraded replicas with matching configuration. Reconnect clients, refresh `tools/list` and check a saved queued ID with `zap_operation_status`. An `Unknown tool` error calls for a version check. Do not submit another job to recover status.

### Check credentials before restarting

Give each configured API key a nonblank `clientId` when authentication is
enabled. Use [one workspace per client ID](../tool-scope-authorization/#client-ids-and-workspaces)
on every replica. Multiple keys can share the same client and workspace.
Use a distinct client ID for a new workspace. Before reassigning an existing
ID, revoke its outstanding access tokens on all replicas or wait for them
to expire.

If you use JWT refresh, [exchange your API key](../../security-modes/jwt-authentication/#4-refresh-the-token-pair)
at `/auth/token` once after upgrading all replicas. Older refresh tokens
receive HTTP `401`. Keep your original Operation IDs.

## Replace Former Tool Calls

Every new crawl or active scan enters the PostgreSQL-backed job queue.

| Previous workflow | Current interface |
| --- | --- |
| Direct or explicit queue crawler starts | `zap_crawl_start` |
| Direct or explicit queue active-scan starts | `zap_attack_start` |
| Policy listing and inspection | `zap_scan_policies_list` and `zap_scan_policy_view`, requiring `zap:scan:policy:read` |
| Family-specific schema imports | `zap_target_import` |
| Raw findings summary, details or instances | `zap_findings_summary` and `zap_findings_details` |
| Snapshot and diff | Existing `zap_findings_snapshot` and `zap_findings_diff` names remain available |
| Raw report-template generation | `zap_report_generate` with its supported format/theme options |
| Raw context/user setup | Operator-managed auth profiles, `zap_auth_session_prepare`, and `zap_auth_session_validate` |

Raw inventory, job-ID administration/retry/dead-letter, scan-policy editing and policy-preview aliases have no equivalent raw MCP entrypoint. The current tools also have [inspection limits](../tool-surfaces/#current-capability-limits), including report templates, AJAX URL inventory and context/user inventories.

## Remove Obsolete Mode Settings

Remove `MCP_SERVER_TOOLS_SURFACE` and `mcp.server.tools.surface` from deployment configuration. Their old values, including `expert`, are ignored. They cannot select another catalog or enable direct scan starts.

## Update Client Permissions

Scope grants apply only to registered tools. Update restricted clients to grant the current actions they need:

| Action | Required scope |
| --- | --- |
| Discover tools | `mcp:tools:list` |
| Start a crawl | `zap:scan:crawl:run` |
| Start an active scan | `zap:scan:attack:run` |
| Import an API definition | `zap:api:import` |
| Read scan status or an import receipt | `zap:scan:read` |
| Stop a scan | `zap:scan:stop` |
| List or inspect active-scan policies | `zap:scan:policy:read` |

Clients using legacy scopes need explicit grants for the current scan tools. In particular, `zap:scan:active:run` does not authorize `zap_attack_start`. Policy inspection does not grant permission to run attacks or edit rules. See [Tool Scope Authorization](../tool-scope-authorization/) for authentication, import, findings, report and maintenance scopes.

Wildcard grants and authorization `warn` or `off` modes cannot restore an unregistered tool. Unknown and retired names receive the same generic MCP `Unknown tool` response. Add-on maintenance retains its separate explicit operator checks.

## Existing Operation Handles

Finish workflows that depend on direct handles or a database you will replace before upgrading.

**Queued Operation IDs.** To reuse an ID after a PostgreSQL upgrade, keep the original job record and signing key. Reconnect through MCP as the same authorized client in the same workspace. Keep the report files for file-backed reports. See [Upgrading PostgreSQL in place](../../operations/scan-queue-retry-policy/#upgrading-postgresql-in-place).

**SQLite and in-memory queues.** v0.20.0 requires PostgreSQL. There is no automatic import. A fresh database has no records for the previous IDs, even if you keep the signing key. [Finish outstanding work before switching](../../operations/scan-queue-retry-policy/#moving-to-postgresql).

**Legacy DIRECT Operation IDs.** Before upgrading, finish or stop direct work
on the old server and save the final status. v0.20.0 rejects direct IDs issued
before v0.18.0 even if the signing key is unchanged. A retained start record
cannot tell you how the operation ended. See the
[retirement notice](https://github.com/dtkmn/mcp-zap-server/discussions/455)
and [v0.20.0 upgrade guide](../../releases/0.20.0/).

For callers still starting browser crawls with `strategy=browser` (AJAX Spider, deprecated for new crawls), see [Migrating from AJAX Spider to Client Spider](../../scanning/ajax-to-client-spider-migration/). Existing queued AJAX Operation IDs retain their current status and stop support.

## Unresolved Launches and Reconciliation

v0.20.0 extends operator reconciliation from `TRACKING_LOST` to eligible
`START_OUTCOME_UNKNOWN` receipts. Check the original Operation ID first.
A verified final result can resolve a hold. Use `zap_scan_job_reconcile`
only after independently confirming that the original execution stopped.
The tool sends no stop request. A fresh running observation blocks manual
release. A missing update alone never releases a slot.

Read the job ID, attempt ID and reconciliation version from the job's scan
history entry. Omit the former `resolution` parameter. The originating client
can use its Operation ID with `zap_operation_status` in v0.20.0. Remove
`zap_scan_job_reconciliation_status` from clients and runtime policy bundles.
See [operator setup and confirmation](../../operations/scan-queue-retry-policy/#operator-reconciliation).

Remove the obsolete `ZAP_SCAN_RECONCILE_OPERATOR_CLIENT_IDS` environment variable, `zap.scan.jobs.launch-safety.operator-client-ids` property and Helm `mcp.launchSafety.operatorClientIds` value from existing configurations. The separate add-on maintenance operator settings remain in use.

`START_OUTCOME_UNKNOWN` continues to reserve capacity. Preserve the job database. A trusted late receipt can resolve its exact outstanding start. Manual attachment of a native scan ID remains unsupported.

## Automation Framework

The former MCP Automation Framework plan-run, plan-status and plan-artifact tools are retired. Plan IDs and plan paths cannot be converted into scan Operation IDs.

For agent-driven scanning, sequence the supported tools: prepare authentication or import an API definition when required, start an authorized crawl or attack, monitor its Operation ID, wait for passive analysis, then read findings and retrieve reports. See [Scan Execution](../../scanning/scan-execution-modes/).

If a workflow requires native YAML plans, use a separately managed ZAP deployment and [ZAP's Automation Framework documentation](https://www.zaproxy.org/docs/automate/automation-framework/). Its status, cancellation, credentials and artifacts belong to that workflow; the MCP scan queue does not track it. Finish or deliberately stop old plans through the existing operator workflow before upgrading.

Automation workspace settings and optional native examples do not expose plan execution through MCP. Keep the configured shared-storage, containment and directory-separation safeguards in place. See the [Helm workspace guidance](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#shared-report-storage) or [EC2 deployment guide](../../operations/aws-ec2-compose/).

## Release-Specific Upgrade Notes

This page describes the current MCP tools. Consult the [release notes archive](https://github.com/dtkmn/mcp-zap-server/blob/main/docs/releases/README.md) for the behavior and upgrade requirements of an older release, and deploy matching source, chart and image versions.
