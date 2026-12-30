---
title: "MCP Client Scan To Evidence"
editUrl: false
description: "Use MCP tools to scan a target, review findings, retrieve the report and prepare evidence to share."
---

Use this guide to run MCP ZAP Server from your own MCP client, from the first
crawl through report readback and evidence handoff.

## What This Path Proves

This path takes a user from:

1. target selection
2. optional auth or API import
3. crawl the target
4. optional active scan
5. passive analysis drain
6. findings review
7. report generation and readback
8. internal evidence bundle
9. customer-safe handoff summary

The server currently ships as a ZAP-backed security gateway. It is not a
runtime multi-engine gateway.

## Before You Start

Connect your client using the
[MCP Client Setup guide](../../getting-started/mcp-client-authentication/).
It includes the Cursor example and client compatibility notes. The default
local setup uses `http://localhost:7456/mcp` with an `X-API-Key` header.
Other clients need Streamable HTTP and custom-header support; no browser chat
UI is bundled.

The packaged local client's `*` grant permits the scan tools for the
steps below. Request active testing, imports or authentication setup only when
needed for the authorized workflow. Operators using explicit per-client scopes
must grant each selected step; see
[Quick-Start Permissions](../../getting-started/tool-scope-authorization/#quick-start-permissions).
Existing installations keep their configured scopes. A denied optional step is
not a reason to widen grants or disable authorization automatically.

For local Compose, first check that the
[optional demo application](../../getting-started/self-serve-first-run/#optional-demo-applications)
you plan to use is running. The browser and the scanner use different URLs.

| App | Browser preview | MCP scan target |
| --- | --- | --- |
| Juice Shop | `http://localhost:3001` | `http://juice-shop:3000` |
| Petstore | `http://localhost:3002` | `http://petstore:8080` |

When checking a newly announced vulnerability, first use `zap_addon_inspect` to
check the required add-on and passive rule. An approved operator can update an
installed add-on through MCP and verify loaded readiness before crawling. See
[ZAP add-on inspection and updates](../../operations/engine-addons/); a scanner
readiness result does not establish that a target was checked or is safe.

## The Short Version

Ask your MCP client:

```text
Run only a crawl against http://juice-shop:3000.
Follow the server's Next Actions and poll until the crawl is complete.
Wait for passive analysis to finish, summarize findings for this target,
generate an HTML report, and read the report back through MCP.
Do not start an active scan.
```

Expected result: a completed crawl, drained passive analysis, a target-scoped
findings summary, and an HTML report the client can read through MCP. Finding
counts vary. After this first report works, continue below for optional active
scanning, release evidence, and customer handoff.

Tool responses include `Next Actions`. Follow those first. If a response also
includes raw IDs, treat them as diagnostics, not as the main workflow.

## Recommended Tool Sequence

### 1. Optional Target Import

Use `zap_target_import` when you have an API definition. Keep its Operation ID
to read the [import receipt](../api-schema-imports/#import-receipts) with
`zap_operation_status`. A later crawl or active scan gets its own ID.

Use this for:

- OpenAPI
- GraphQL
- SOAP/WSDL

Skip this when the target is a normal crawlable web app and you only need page
discovery.

### 2. Optional Target Authentication

Skip this step for public routes and unauthenticated APIs. Choose an
operator-managed profile for the authorized target:

- For a traditional username/password HTML form, use a `kind: form` profile
  from the [first-timer form-login setup](../../getting-started/form-login-target-authentication/).
- For a JavaScript application that needs browser login, use a
  [`kind: browser` profile](../authenticated-scanning-best-practices/#browser-authentication-for-client-spider).
  Follow the [Client Spider login guide](../client-spider/#crawl-behind-a-login)
  for prerequisites and protected-response validation.

Prepare and validate an authentication session with these tools:

1. `zap_auth_session_prepare`
2. `zap_auth_session_validate`

Continue only after `Valid: true` and evidence that the protected target
response belongs to the expected user. A public page returning HTTP `200` is
not proof of login.

Select an operator-managed auth profile and provide a target URL on that
profile's allowed origin. Profiles hold exact `env:NAME` or
`file:/absolute/path` credential references; MCP callers never provide secret
references or inline secrets.

Prepared form-login sessions support HTTP crawling and active scans.
Prepared browser sessions support only queued Client Spider crawls with
`strategy=client`. Active scans cannot use those sessions. Bearer
and API-key session preparation is useful as a contract and validation path,
but support for these session types depends on the scan tool.

The target's website password never belongs in the MCP client or prompt. The
operator stores it in a mounted secret; MCP Server resolves it server-side to
configure the corresponding ZAP user.

<a id="3-start-a-guided-crawl"></a>

### 3. Start a Crawl

Call `zap_crawl_start`.

Recommended parameters:

- `targetUrl`: the container-reachable target, such as `http://juice-shop:3000`
- `strategy`: `auto` for unauthenticated first runs; `http` with a prepared
  form-login session; `client` with a prepared browser session
- `authSessionId`: only when you prepared and validated a form-login or browser
  session; it must match the strategy above

`strategy=browser` means AJAX Spider (deprecated for new crawls), not a browser
authentication profile; it rejects `authSessionId`. See
[Client Spider](../client-spider/) for JavaScript crawling and prerequisites,
and [Migrating from AJAX Spider to Client Spider](../ajax-to-client-spider-migration/)
when moving existing browser crawls.

Pass the returned `Operation ID` to `zap_operation_status`. The ZAP scan ID is for engine diagnostics.

### 4. Poll Crawl Status

Call `zap_operation_status` with the crawl’s `operationId`. Follow the returned guidance for a running or held job.

For a browser-authenticated Client Spider crawl, verify that protected pages
returned content as the expected user, then continue to step 6 for passive
analysis and findings. Crawl completion alone does not prove authenticated
coverage.

For other crawls, when the crawl completes, choose one:

- continue to `zap_attack_start` if active testing is approved
- call `zap_passive_scan_wait` if crawl-only evidence is enough

Do not read findings immediately after crawl completion. Passive rules can
still be processing discovered traffic.

<a id="5-optional-guided-active-scan"></a>

### 5. Optional Active Scan

Call `zap_attack_start` only when the target is yours to actively test.

Recommended parameters:

- `targetUrl`: same target or target subtree
- `recurse`: `true` for a normal web target
- `policy`: optional scan policy name when you need a non-default rule set
- `authSessionId`: only when you prepared and validated a supported form-login
  session

A prepared browser session cannot be used here. Authenticated active
testing requires a separately prepared and validated form-login session for
targets that support that login flow.

Use `zap_operation_status` with the Operation ID returned by the active scan. Keep it separate from the earlier crawl’s ID.

If a scan fails or is cancelled, do not proceed as if you have clean evidence.
Fix the target, auth, policy, or scan configuration first.

### 6. Wait For Passive Analysis

Call `zap_passive_scan_wait`.

This is separate because scan completion and passive-analysis completion are
not the same thing. A crawl or active scan can finish while passive rules are
still producing findings.

If the wait times out:

1. call `zap_passive_scan_status`
2. decide whether to wait again or proceed with a caveat

### 7. Review Findings

Start with `zap_findings_summary`.

Pass the scanned target as `baseUrl`, for example:

```json
{"baseUrl": "http://juice-shop:3000"}
```

`baseUrl` is required for both `zap_findings_summary` and
`zap_findings_details`. Findings reads also require visible scan-history
evidence for that target. Requests without a target or visible evidence are
rejected; these tools do not provide a global read of the shared ZAP session.

Then call `zap_findings_details` when you need:

- one alert family
- plugin-specific detail
- concrete instances
- URLs, params, evidence, or attack samples

For first-pass user review, do not start with raw alert instances. Start with
summary, then drill down using the same `baseUrl`.

### 8. Generate And Read A Report

Call `zap_report_generate`.

Recommended parameters:

- `baseUrl`: target filter when the report should be scoped
- `format`: `html` for humans or `json` for machine processing
- `theme`: `light` unless you need dark output

The response includes the report path and next actions. Call `zap_report_read`
with that path to review the generated artifact through MCP before attaching it
to internal or customer-facing evidence.

The preview can truncate. On a server exposing `zap_report_read_chunk`, retrieve
pages from offset `0`, append each `content` exactly, follow `nextOffset`, and
send the first `artifactSha256` as `expectedSha256` on later calls. Stop only
when `endOfFile` is true. These paged reads and scoped-report privacy protection
are introduced in `v0.15.0`; `v0.14.0` supports only the bounded preview. See
[complete report retrieval](../findings-and-reports/#preview-or-complete-retrieval)
for limits and the JSON contract. On older versions, retrieve an oversized
artifact through operator-controlled file access before treating it as complete.

Supply `baseUrl` for a customer-scoped report. Omitting it requests the full ZAP
session. Target scope does not establish ownership of results from one scan or
isolate multiple clients using the same target.

### 9. Create Internal Evidence

Call `zap_scan_history_release_evidence`.

Use this for internal review. It can include bounded ledger details, warnings,
scan/report coverage, and evidence-window diagnostics.

Recommended parameters:

- `releaseName`: a human label such as `local-juice-shop-proof`
- `target`: the target or public target substring
- `limit`: a bounded entry count

Review warnings before you treat the evidence as ready.

### 10. Create Customer-Safe Handoff

Call `zap_scan_history_customer_handoff`.

Use this for a curated external summary. It avoids raw internal IDs, backend
references, workspace IDs, and raw metadata.

Recommended parameters:

- `handoffName`: a human label such as `juice-shop-customer-summary`
- `target`: the same public target selector used for release evidence
- `limit`: a bounded entry count

For a single-customer package, do not leave the target selector empty unless
you intentionally want every visible ledger target in the summary. Customer-safe
formatting does not automatically mean customer-scoped evidence.

Do not attach raw release evidence JSON to customer-facing material unless it
has been reviewed and explicitly approved.

## Cursor Prompt Pattern

Use prompts like this:

```text
Scan http://juice-shop:3000 with ZAP.
Use the server's Next Actions after each tool result.
If a scan fails, check its status and follow the recovery instructions. An uncertain start must not be submitted again.
After scanning, wait for passive analysis, summarize findings, generate an HTML
report, read the report through MCP, and create both internal release evidence
and a customer-safe handoff.
```

For an active-scan-safe target:

```text
Run a crawl and then an active scan against http://juice-shop:3000.
Poll each operation until complete, wait for passive analysis, then produce
findings, report readback, release evidence, and customer handoff.
```

For crawl-only evidence:

```text
Run only a crawl against http://juice-shop:3000.
When the crawl completes, wait for passive analysis, then produce findings,
report, release evidence, and customer handoff. Do not start an active scan.
```

For a target with a configured form-login profile:

```text
Use only the ZAP tools available through MCP. Prepare form-login profile `local-form-app` for
http://host.docker.internal:8080/account and validate the returned session. Stop unless
the result contains `Valid: true`, `Outcome: authenticated`, and
`likelyAuthenticated=true`. If validation succeeds, start an HTTP crawl with
the returned authSessionId, poll until complete, wait for passive analysis,
and summarize findings. Never ask for or echo the website password. Do not
start an active scan.
```

## What The IDs Mean

| ID | Why it appears | What to do with it |
| --- | --- | --- |
| Operation ID | Identifies an API import, queued crawl or active scan. | Pass it to `zap_operation_status`. Only crawls and active scans support `zap_operation_stop`. |
| ZAP scan ID | Diagnostic number local to a ZAP instance and session. | Use the original Operation ID through MCP for status and stop requests. |
| Queue job ID | Job reference in PostgreSQL. | Use it for queue diagnostics through MCP. |
| Scan history entry ID | Evidence ledger record. | Use it when reading a specific ledger entry. |
| Report path | Local or mounted report artifact location. | Use it for report readback or artifact collection. |

If the tool response tells you a next action, follow that before trying to use
lower-level IDs.

## Queued Execution Evidence

New crawls and active scans always use the queue and return
`Execution Mode: queue`. Acceptance records a job in PostgreSQL.
Check its Operation ID to confirm when ZAP starts it and
follow the actual lifecycle. An uncertain start remains held for recovery and
must not be submitted again automatically.

Keep PostgreSQL, the Operation ID signing key and the caller's client and
workspace mapping across restarts. The database contains import receipts,
queue records and scan history. Back up report files separately.
Review [older direct handles](../../getting-started/tool-migration/#existing-operation-handles)
before upgrading to v0.20.0.

## What Ships Today

Today:

- ZAP crawls and active scans
- passive scan wait and status
- findings summaries and details
- report generation and retrieval
- scan history, release evidence, and customer handoff tools
- public extension API work for selected non-engine contracts

Not today:

- runtime multi-engine switching
- Nuclei, Semgrep, Burp, or other scanner adapters
- marketplace-style extension discovery
- enterprise-only governance in the OSS guide

## Troubleshooting

| Symptom | Likely cause | What to do |
| --- | --- | --- |
| Target works in browser but scan fails | You used `localhost` instead of the container target. | Use `http://juice-shop:3000` or the service name reachable from ZAP. |
| Client keeps asking for ZAP scan IDs | It is following retired raw-tool guidance or old context. | Tell it to follow the tool’s `Next Actions` and use the returned Operation ID. |
| Findings look empty immediately after scan | Passive analysis has not drained. | Run `zap_passive_scan_wait`, then check findings again. |
| Handoff has caveats | Evidence window is incomplete or direct-only. | Review `zap_scan_history_release_evidence` warnings and rerun with stronger coverage if needed. |
| Authenticated scan fails | Profile origin, login indicators, form fields, or configured credential reference is wrong, or browser login is unconfirmed. | Use the [form-login troubleshooting guide](../../getting-started/form-login-target-authentication/#troubleshooting) or [Client Spider login guide](../client-spider/#crawl-behind-a-login), fix the profile, then prepare and validate a new session. |

## Related Docs

- [MCP Client Authentication](../../getting-started/mcp-client-authentication/)
- [Form-Login Target Authentication](../../getting-started/form-login-target-authentication/)
- [Client Spider](../client-spider/)
- [Migrating from AJAX Spider to Client Spider](../ajax-to-client-spider-migration/)
- [Authenticated Scanning Reference](../authenticated-scanning-best-practices/)
- [Scan Execution](../scan-execution-modes/)
- [Passive Scan](../passive-scan/)
- [Findings And Reports](../findings-and-reports/)
- [API Schema Imports](../api-schema-imports/)
- [Scan History Ledger](../../operations/scan-history-ledger/)
- [Release Evidence Handoff Runbook](../../operations/release-evidence-handoff-runbook/)
