---
title: "Migrating Older Clients"
editUrl: false
description: "Update tool calls, permissions, and scan tracking when upgrading an older client."
---
<a id="upgrading-to-guided-tools"></a>

Use this guide when upgrading an installation or client that used the former expert interface or started scans directly. For a new installation, start with the [scan tools](../tool-surfaces/) and [scan-to-evidence workflow](../../scanning/mcp-client-scan-to-evidence/).

## Replace Former Tool Calls

Every new crawl or active scan enters the job queue, whether it uses SQLite or PostgreSQL storage.

| Previous workflow | Current interface |
| --- | --- |
| Direct or explicit queue crawler starts | `zap_crawl_start`, then `zap_crawl_status` or `zap_crawl_stop` with its Operation ID |
| Direct or explicit queue active-scan starts | `zap_attack_start`, then `zap_attack_status` or `zap_attack_stop` with its Operation ID |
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
| Read scan status | `zap:scan:read` |
| Stop a scan | `zap:scan:stop` |
| List or inspect active-scan policies | `zap:scan:policy:read` |

Clients using legacy scopes need explicit grants for the current scan tools. In particular, `zap:scan:active:run` does not authorize `zap_attack_start`. Policy inspection does not grant permission to run attacks or edit rules. See [Tool Scope Authorization](../tool-scope-authorization/) for authentication, import, findings, report and maintenance scopes.

Wildcard grants and authorization `warn` or `off` modes cannot restore an unregistered tool. Unknown and retired names receive the same generic MCP `Unknown tool` response. Add-on maintenance retains its separate explicit operator checks.

## Existing Operation Handles

Finish or stop workflows that use retired tools before upgrading. The status and stop tools require an Operation ID. A raw ZAP scan ID or queue job ID cannot substitute for it.

If an older client received a signed Operation ID for a direct start, it can still check or stop that scan while its signing key remains valid. Preserve the configured signing key when handles must remain valid across MCP replacement. These compatibility controls do not permit new direct starts.

For callers still starting browser crawls with `strategy=browser` (AJAX Spider, deprecated for new crawls), see [Migrating from AJAX Spider to Client Spider](../../scanning/ajax-to-client-spider-migration/). Existing queued AJAX Operation IDs retain their current status and stop support, and this advisory deprecation does not change the existing rules or separately announced [retirement notice](https://github.com/dtkmn/mcp-zap-server/discussions/455) for legacy direct handles.

## Unresolved Launches and Reconciliation

In v0.19.0, an approved operator can use `zap_scan_job_reconcile` after
independently verifying that the original scan stopped. The tool records the
confirmation for a `TRACKING_LOST` job and releases its slot. It sends no stop
request to ZAP. The final outcome remains unknown.

Read the job ID, attempt ID and reconciliation version from the job's scan
history entry. Omit the former `resolution` parameter. The originating client
can use its Operation ID with the usual attack or crawl status tool. Remove
`zap_scan_job_reconciliation_status` from clients and runtime policy bundles.
See [operator setup and confirmation](../../operations/scan-queue-retry-policy/#operator-reconciliation).

Remove the obsolete `ZAP_SCAN_RECONCILE_OPERATOR_CLIENT_IDS` environment variable, `zap.scan.jobs.launch-safety.operator-client-ids` property and Helm `mcp.launchSafety.operatorClientIds` value from existing configurations. The separate add-on maintenance operator settings remain in use. When replacing an in-memory queue, finish outstanding work on the old installation and start SQLite with fresh storage. [Queue upgrade instructions](../../operations/scan-queue-retry-policy/#starting-fresh-with-sqlite).

`START_OUTCOME_UNKNOWN` continues to reserve capacity. Preserve the job database. A trusted late receipt can resolve its exact outstanding start. Manual attachment of a native scan ID remains unsupported.

## Automation Framework

The former MCP Automation Framework plan-run, plan-status and plan-artifact tools are retired. Plan IDs and plan paths cannot be converted into scan Operation IDs.

For agent-driven scanning, sequence the supported tools: prepare authentication or import an API definition when required, start an authorized crawl or attack, monitor its Operation ID, wait for passive analysis, then read findings and retrieve reports. See [Scan Execution](../../scanning/scan-execution-modes/).

If a workflow requires native YAML plans, use a separately managed ZAP deployment and [ZAP's Automation Framework documentation](https://www.zaproxy.org/docs/automate/automation-framework/). Its status, cancellation, credentials and artifacts belong to that workflow; the MCP scan queue does not track it. Finish or deliberately stop old plans through the existing operator workflow before upgrading.

Automation workspace settings and optional native examples do not expose plan execution through MCP. Keep the configured shared-storage, containment and directory-separation safeguards in place. See the [Helm workspace guidance](https://github.com/dtkmn/mcp-zap-server/blob/main/helm/mcp-zap-server/README.md#shared-report-storage) or [EC2 deployment guide](../../operations/aws-ec2-compose/).

## Release-Specific Upgrade Notes

This page describes the current MCP tools. Consult the [release notes archive](https://github.com/dtkmn/mcp-zap-server/blob/main/docs/releases/README.md) for the behavior and upgrade requirements of an older release, and deploy matching source, chart and image versions.
