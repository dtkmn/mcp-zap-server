---
title: "Findings and Reports"
editUrl: false
description: "Use findings and report tools for triage, evidence, baselines, and artifacts."
---
MCP ZAP Server supports multiple findings and report layers. The right tool depends on whether you want a fast summary, grouped detail, raw evidence, or a stable artifact.

## Required Findings Scope

Findings reads require a nonblank `baseUrl` for the scanned target and visible
scan-history evidence for that target. This applies to summaries, details, snapshots, and diffs. Supply the target
you scanned, such as `http://juice-shop:3000`; other supported filters narrow
that target's findings. Missing `baseUrl` or visible evidence is rejected.

Findings tools can include passive alerts and results from several runs against
the same target in the shared ZAP session. To review one completed active scan,
use its original Operation ID to [read the saved report](#saved-reports-by-operation-id).

<a id="guided-tools"></a>

## Findings and Report Tools

- `zap_findings_summary`
- `zap_findings_details`
- `zap_findings_snapshot`
- `zap_findings_diff`
- `zap_report_generate`
- `zap_report_read`
- `zap_report_read_chunk` (introduced in `v0.15.0`)

Use these when:

- you want quick triage with less tool selection overhead
- you want report generation and readback without selecting a raw ZAP template
- you want snapshots and diffs for reviewed baselines

## Summary Layer

Use:

- `zap_findings_summary`

This is the first-pass risk picture. It is the cheapest place to start.

## Grouped Details

Use:

- `zap_findings_details` for grouped detail or bounded instances

Choose grouped detail when you need description, remediation guidance, CWE, WASC, or alert-family context before drilling into raw evidence.

## Raw Instances

Use:

- `zap_findings_details` with `includeInstances=true`

Choose raw instances when you need:

- concrete URLs
- params
- evidence
- attack samples
- message IDs

Raw records retain ZAP's `nodeName`, HTTP `method`, and alert `tags` when
available. `nodeName` identifies a full structural location, including its
origin and path; it is not just the final path segment.

The `SYSTEMIC` tag marks findings that are typically site-wide. Their counts
describe recorded examples, not the total number of affected endpoints. ZAP
may limit additional examples; the tag alone does not prove a limit was reached.

## Snapshot And Diff

- `zap_findings_snapshot`
- `zap_findings_diff`

Use them when:

- you want a stable baseline after a known-good scan
- you need before/after comparison for CI or release gates
- you want to focus on net-new findings instead of total backlog size

Snapshots from `v0.16.0` use version 3 and include measured scanner inventory.
See the
[release and upgrade guide](/mcp-zap-server/releases/0.16.0/) before updating
the server and gate together. Version 3 retains version 2 finding identity:
comparisons prefer the full `nodeName`
plus HTTP method, falling back to the raw URL when `nodeName` is unavailable.
Rule, risk, confidence, and parameter differences still distinguish findings.
This avoids treating changing parameter values as new locations when ZAP maps
them to the same structural node. Keep the same ZAP context and site-structure
configuration when comparing scans. See [ZAP's alert de-duplication guidance](https://www.zaproxy.org/blog/2025-09-30-alert-de-duplication/).

Snapshots preserve individual example records; diffs count unique finding
identities. Several exported records can therefore count as one finding.

Version 1 and 2 baselines remain readable. Version 1 uses the previous URL-based
algorithm and shows a legacy notice; version 2 retains node identity. Neither
old format records scanner provenance, so its comparison is marked `unknown`.
Update the bundled CI gate alongside the server and update external snapshot
readers for version 3 before accepting a reviewed replacement baseline.

The `scanner` object records the measured ZAP version and installed add-on
IDs, versions and maturity, plus available server build identity. Missing
revision or image digests remain `null`; configured image tags are not measured
image identities. Failed, malformed or changing inventory reads make
`inventoryComplete` false while findings remain readable.

New/resolved counts require complete matching engine/add-on inventories.
Changed or unknown inventories show informational added/removed/retained
observations instead. A disappeared alert after a rule update is therefore not
reported as an application fix. In the CI gate, `baseline-mode: enforce` with
`fail-on-new-findings: true` fails for an incomparable baseline; `seed` permits
review. Accepted baselines are never automatically overwritten.

Inventory is measured around snapshot export, not reconstructed from past
scan history. Keep the engine and add-ons fixed during the scan/report run;
matching inventory alone proves neither identical coverage nor remediation.
See the repository's [CI gate contracts](https://github.com/dtkmn/mcp-zap-server/blob/main/docs/scanning/CI_GATE_CONTRACTS.md)
for the versioned evidence fields and baseline migration.

## Report Artifacts

The scoped-report protection and paged readback below are introduced in
`v0.15.0`. They are not included in `v0.14.0`. Check `tools/list` on your running
server before using `zap_report_read_chunk`.

Available tools:

- `zap_report_generate`
- `zap_report_read`
- `zap_report_read_chunk` (introduced in `v0.15.0`)

`zap_report_generate` accepts `baseUrl`, `format` (`html` or `json`), and
`theme`, and returns the artifact path. Supply `baseUrl` for an absolute HTTP(S)
origin or path prefix. A scoped report includes that target's alert evidence and
omits shared-session insights, statistics, sequences and automation diagnostics.
JSON retains engine identity and generation timestamps. Scoped HTML uses the
standard template's default appearance; light/dark themes apply to full-session
HTML. A path filter remains a prefix filter, not a scan-ID boundary.

The root-origin preservation fix is included in released `v0.16.0`:
reports generated with that version treat `https://target.example` and `https://target.example/`
equally, including alerts ZAP records with an empty root path. Other hosts,
schemes and ports remain excluded. Non-root path prefixes are case-sensitive.

Report templates group alert families and instances. Their totals are not
necessarily interchangeable with individual alert records returned by the
findings API. Compare the concrete URLs and evidence when investigating a
difference; a count difference alone does not establish missing findings.

Omitting `baseUrl` explicitly requests the full ZAP session. `zap_report_generate` supports HTML and JSON output with a server-selected template. Reports generated outside this MCP path use their own isolation and sanitization rules. Use separate ZAP sessions or engines when workloads require client isolation.

### Saved reports by Operation ID

**Each saved report covers only the active findings recorded for that Operation ID.**
It excludes passive alerts and other runs, even when they used the same URL.
An empty `findings` array means no active findings were recorded for this run.
It does not establish full coverage or rule out issues.

New per-operation JSON reports have `schemaVersion: 2` and a `scope` description
even when empty. Each finding pairs a numeric `ruleId` with a readable `ruleName`,
such as `6` and `Path Traversal`. The same label appears in each instance's
`name`. Names come from the bundled catalog of ZAP active rules. An unknown rule
uses `Rule <id>`. Use the ID for comparisons. Several finding groups can share
one rule ID.

**Upgrade all MCP readers before enabling the new companion writer.** Use
matching versions in bundled deployments. Older readers cannot verify the
new format. Previously saved reports retain their original
bytes, labels and SHA-256. When you read them by Operation ID, MCP describes
their scope separately. You can continue using the original ID.

### Automatic PostgreSQL reports

Starting in v0.20.0, the companion add-on can save a JSON report when an
active scan finishes naturally. In addition to the rule names and IDs, it
stores occurrence identifiers, counts, risk levels and HTTP(S) origins where
available. It omits paths, query strings, fragments, credentials, request
bodies and response bodies. Origins can still identify sensitive hosts.
Crawls, API imports and interrupted or unverified runs are ineligible.

1. Keep the **original Operation ID**. Reconnect to any MCP replica using the
   original client and workspace. All replicas need the same PostgreSQL
   database and [signing secret](../../operations/scan-queue-retry-policy/#operation-id-signing).
2. Call `zap_operation_status` with `operationId` and `zap:scan:read`.
   `Status: SUCCEEDED` describes the scan. Check **Report status** separately.
3. When the report is `AVAILABLE`, use `zap_report_read` for a preview or
   `zap_report_read_chunk` for complete retrieval. Both require `zap:report:read`.
   Pass only the Operation ID as the report selector. No generation permission,
   file path, shared report volume or running ZAP process is needed for these reads.

```json
{"operationId":"<original MCP Operation ID>","offset":0,"maxChars":20000}
```

Use this same ID for every page. MCP verifies the accepted instance, session,
run, native scan number, final observation and saved content before serving it.
If ZAP exits **before the database commit**, the report can be lost.
Reconnecting cannot recreate it from current session findings.

| Report status | What to do |
| --- | --- |
| `PENDING_VERIFICATION` | Check the same Operation ID again. Saving and verification can finish after the scan. |
| `AVAILABLE` | Read the saved JSON before it expires. |
| `DISABLED` | Automatic saving was off when MCP dispatched this operation. Enabling it later applies to future operations. |
| `FAILED (POLICY_LOOKUP_FAILED)` | MCP could not read the saving policy at dispatch, so it did not request an automatic save. Check the MCP database connection and its permission to run `mcp_zap_report_saving()`. |
| `FAILED (no durable save)` | MCP expected a report, but found no saved record after the five-minute window following the final observation. Check the companion writer and PostgreSQL logs. |
| `TEMPORARILY_UNAVAILABLE` | Retry. If it persists, check PostgreSQL access, reader registration and the original observation. |
| Other `FAILED` reasons | `TOO_LARGE` exceeds 50 MiB. `BUDGET_EXCEEDED` means the remaining shared capacity was insufficient. Failed verification also blocks retrieval. |
| `EXPIRED` | The retention period ended. The scan result remains available while the job exists. |
| `NOT_APPLICABLE` | The run did not qualify for a completed report. |

An empty saved report still shows `AVAILABLE`. If saving was enabled at dispatch
but switched off before the report was stored, MCP can report
`FAILED (no durable save)` after the window expires. The current policy cannot
establish why an earlier save is missing.

If manual file export is enabled, MCP labels a skipped PostgreSQL save as
**Automatic report saving**. You can still use the original Operation ID for
the file export. Older operations without a recorded saving decision can omit
the reason.

#### Storage settings

The same defaults apply to Compose, single-instance Helm and multi-replica
Helm. A fresh MCP schema starts with saving **on**. An existing or ambiguous
schema starts **off**, even if its queue is empty. Check the effective setting
in the MCP startup log. Use identical settings on all replicas.

| MCP environment variable | Helm value | Initial setting |
| --- | --- | --- |
| `ZAP_REPORT_AUTO_SAVE` | `mcp.reports.autoSave` | `auto` preserves the database policy. Set `true` or `false` to change it. |
| `ZAP_REPORT_RETENTION_DAYS` | `mcp.reports.retentionDays` | 7 days from the first durable save, including time awaiting verification |
| `ZAP_REPORT_STORAGE_BUDGET_MIB` | `mcp.reports.storageBudgetMiB` | 1024 MiB (1 GiB) across all workspaces and replicas |

Blank duration and budget values keep the prior settings. Use positive whole
numbers. A retention change affects future saves. Reading or verifying a
report never extends its life. Enabling saving applies to new dispatches.
Disabling it also stops pending saves, while unexpired reports stay readable.
MCP rejects expired reads immediately, including later pages. MCP periodically
purges expired data even with saving off. New saves also reclaim expired space.

Reports are limited to **50 MiB each**. MCP warns when usage reaches 80% and
rearms the warning after usage falls below 80%. Unverified saves count toward
the total. If space is insufficient, only the new save fails. Existing reports
are never evicted to make room. Smaller reports can still fit. Allow separate
space for PostgreSQL overhead, transaction logs and backups. Limit access to
these copies and set their own deletion schedules. The live retention setting
does not erase backups or change [scan history retention](../../operations/scan-history-ledger/).

#### PostgreSQL permissions

The bundled Compose bootstrap provisions these grants. For managed databases,
run Flyway through V19 with the bundled `beforeMigrate.sql` callback. Keep the
original schema owner for upgrades. If you use a connection pool for Flyway,
allow at least three connections for the migration and its callback. The
bundled bootstrap uses separate migration connections. Configure the
[observation roles and instance binding](../../operations/scan-queue-retry-policy/#companion-progress-observations).
As the migration owner, add these grants **before starting MCP**, substituting
your runtime login and each instance's dedicated writer login.

```sql
GRANT SELECT ON mcp_zap_reports TO mcp_runtime;
GRANT EXECUTE ON FUNCTION mcp_zap_configure_reports(boolean, integer, bigint),
  mcp_zap_purge_reports(), mcp_zap_take_report_warning() TO mcp_runtime;
GRANT EXECUTE ON FUNCTION mcp_zap_report_saving() TO mcp_runtime, mcp_zap_observer;
GRANT EXECUTE ON FUNCTION mcp_zap_preserve_report(text, text, text, text, bytea, text)
  TO mcp_zap_observer;
```

Keep the policy and payload tables private to the migration owner. Use the
matching companion and configure its PostgreSQL connection for the same
database and schema. Keep the writer credentials separate from MCP.

### Preview Or Complete Retrieval

Existing per-run files stay on their original volume. MCP never copies them to
PostgreSQL automatically. Keep their job, signing key and file mount available
to every reader. When automatic saving is off, `ZAP_REPORT_RETAINED_ENABLED=true`
enables on-demand per-run file export with `zap_report_generate` and the
original `operationId` while the original ZAP session is available. New file
exports use the same rule names and active-only scope as PostgreSQL reports.
They also include a separate `metadata` object for provenance. Its own version
describes that object. For an already saved report, supply `operationId` to
either read tool. Supply exactly one of `operationId` and `reportPath`.

Pass the generated path as `reportPath` to `zap_report_read` for a preview. Its
default is 20,000 UTF-16 characters and its maximum is 200,000; `Truncated: yes`
means the complete artifact has not been retrieved.

For complete retrieval, call `zap_report_read_chunk`:

```json
{
  "reportPath": "<path returned by zap_report_generate>",
  "offset": 0,
  "maxChars": 20000
}
```

The JSON result contains `content`, `offset`, `nextOffset`, `endOfFile`,
`charactersReturned`, `totalCharacters`, `offsetUnit` and `artifactSha256`.
When you use `operationId`, every page also includes a separate `scope` field.
Append only `content`, preserving newlines. On each subsequent call, use the
returned `nextOffset` and supply the first page's hash as `expectedSha256`.
Stop when `endOfFile` is true (`nextOffset` is then null). If MCP rejects a
changed digest, discard the partial copy and restart at offset zero.

Large reports can take many requests. If MCP returns HTTP 429 with
`retryAfterSeconds`, wait that long and retry the same page with the same
offset and digest. Advance the offset only after a successful read.

Offsets and page sizes count **Unicode code points**. Supplementary Unicode
characters count as one code point; pages never split a UTF-16 surrogate pair.
Joined or multi-character emoji can span pages; append the content exactly to
reconstruct them. The default page is 20,000 code points, capped
at 200,000. Reports must be valid UTF-8 and at most **50 MiB**. Each file page streams
the file to verify its complete SHA-256 and length while retaining only the
requested page in memory. This bounds memory; reading many small pages still
requires repeated file processing. The hash covers the original UTF-8 bytes.

For file reads, both tools enforce the caller's report directory. They reject traversal,
symbolic-link paths, generation staging files and multiple hard links where the
file system exposes link counts. The report directory must remain controlled by
trusted server processes.

## Client Spider Findings

[Client Spider](../client-spider/) uses these same findings and report tools. Wait for crawl completion and `zap_passive_scan_wait`, then filter the summary, details, and report by the target's `baseUrl`.

These tools read the shared ZAP session, not an exclusive set of findings for one crawl. A `baseUrl` filter narrows the target but does not isolate a scan ID. Other crawls, authentication checks, and active scans against that target can contribute alerts. Recorded alert instances are not necessarily distinct confirmed vulnerabilities.

There is no dedicated crawler results-list or Client Map export tool in the MCP tool catalog. Use separate ZAP sessions or instances when a comparison requires results attributable to one crawler.

## Typical Flow

```text
1. Finish crawl or attack work
2. Run zap_passive_scan_wait
3. Read findings summary with the scanned target's baseUrl
4. Drill into grouped details using the same baseUrl
5. Expand to raw instances only when you need evidence
6. Generate a report artifact
7. Retrieve the complete report, following page offsets if the preview truncates
8. Snapshot or diff findings for later comparison
```
