---
title: "Scan Tools"
editUrl: false
description: "Use MCP tools for scans, policy inspection, authentication, findings, reports, and add-on maintenance."
---
MCP ZAP Server **v0.20.0** queues crawls and active scans in PostgreSQL.
The base catalog contains **26 tools**, or **27** when operator reconciliation is enabled.
Optional recorded runs and passive replay add their own tools.
[Update older clients and policy bundles](../tool-migration/#status-and-stop-in-v0200) before switching.

## Scan and Authentication Tools

- `zap_target_import`
- `zap_crawl_start`, `zap_attack_start`
- `zap_scan_policies_list`, `zap_scan_policy_view`
- `zap_operation_status`, `zap_operation_stop`
- `zap_auth_session_prepare`, `zap_auth_session_validate`
- `zap_passive_scan_status`, `zap_passive_scan_wait`
- [`zap_passive_scan_replay`](../../scanning/passive-scan/#experimental-rust-replay) (experimental, disabled by default, invented exchanges only)

Use the Operation ID returned by `zap_crawl_start` or `zap_attack_start` to check progress or stop that operation. Admission can precede the native scan start. Check status before treating it as running. See [Scan Execution](../../scanning/scan-execution-modes/).

Use the Operation ID from `zap_target_import` with `zap_operation_status` to read the [import receipt](../../scanning/api-schema-imports/#import-receipts). Import IDs support status only.

Policy list and view tools inspect current ZAP configuration without starting a scan or changing rules. They require `zap:scan:policy:read`, separately from attack permission. See [Scan Policy Selection](../../scanning/scan-policy-controls/).

## Findings and Evidence Tools

- `zap_findings_summary`, `zap_findings_details`
- `zap_findings_snapshot`, `zap_findings_diff`
- `zap_report_generate`, `zap_report_read`, `zap_report_read_chunk`
- `zap_scan_history_list`, `zap_scan_history_get`, `zap_scan_history_export`
- `zap_scan_history_release_evidence`, `zap_scan_history_customer_handoff`

Snapshots and diffs support target-authorized baseline comparisons. See [Findings and Reports](../../scanning/findings-and-reports/).

Builds with shared recorded-run storage expose two additional read tools when the operator enables them. Use `zap_recorded_run_status` and `zap_recorded_run_report_chunk` with the UUID supplied by the publisher. See [reading a recorded run from any replica](../../operations/recorded-runs/).

## Operator Tools

- `zap_addon_inspect`, `zap_addon_update`, `zap_addon_update_status`
- `zap_scan_job_reconcile` (personal setup or a designated shared operator)

Add-on updates require explicit operator permissions and configuration. A wildcard alone does not grant an update. See [Add-on Maintenance](../../operations/engine-addons/).

An approved operator can release a `TRACKING_LOST` job's slot after confirming the original scan stopped. See [Operator Reconciliation](../../operations/scan-queue-retry-policy/#operator-reconciliation).

## Availability and Permissions

The server registers `zap_scan_job_reconcile` only with API-key
or JWT authentication enabled, enforced authorization and at least one
designated operator. Discovery
can list a tool that your client lacks permission to call. Unregistered
tools return the generic MCP `Unknown tool` response.

The packaged local client uses `*` for scan tools, including active attacks, authentication and imports. Run only the target and workflow the user requests. Operators can configure explicit scopes for restricted clients. See [Tool Scope Authorization](../tool-scope-authorization/).

<a id="migration-from-the-expert-interface"></a>

## Upgrading

See [Migrating older clients](../tool-migration/) for changes to older tool names, mode settings, permissions and operation handles.

## Current Capability Limits

Some ZAP inspection features have limited support in the MCP tools.

| Capability | MCP tool support |
| --- | --- |
| Report-template discovery and arbitrary template selection | `zap_report_generate` supports `html` and `json` using predefined templates. It cannot list templates or accept an arbitrary template name. Light/dark themes apply to full-session HTML; target-scoped HTML uses the engine default appearance, and JSON has no theme. |
| Complete AJAX Spider URL inventory | `zap_crawl_start` with `strategy=browser` (deprecated for new crawls; see [AJAX-to-Client Spider migration](../../scanning/ajax-to-client-spider-migration/)) provides status and stop controls through its Operation ID. No MCP tool returns the complete AJAX Spider discovered-URL inventory; findings and scan history are not that inventory. |
| ZAP context and user inventories | `zap_auth_session_prepare` takes an operator-configured profile and target, and `zap_auth_session_validate` checks the prepared session. Neither tool lists all existing ZAP contexts or users. |
