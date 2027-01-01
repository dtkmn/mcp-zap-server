---
title: "Scan Execution"
editUrl: false
description: "Start, monitor and stop queued operations using their original Operation IDs."
---
In v0.20.0, all new crawls and active scans enter the PostgreSQL queue.

## Start and Track a Scan

Use `zap_crawl_start` for discovery or `zap_attack_start` for an explicitly authorized active scan. Keep the returned **Operation ID**. Both follow-up tools take just `operationId`.

- `zap_operation_status` reads the latest status of that operation.
- `zap_operation_stop` requests cancellation. Use the same ID to check for the final result.

Acceptance records a job. ZAP may start it later. The job can wait for capacity, then prepare and start. A confirmed native start is tracked as `RUNNING`. A lost or uncertain start reply remains held for recovery and must not trigger another automatic start.

An optional `idempotencyKey` reuses an equivalent request from the same requester. Reusing the key with different parameters is rejected. Requests without a key can create separate jobs. Retry budgets do not permit repeating an uncertain start.

## Choose a Crawler

| Strategy | Queued crawler |
| --- | --- |
| `http` | Traditional HTTP Spider |
| `auto` or omitted | HTTP Spider, without automatic fallback |
| `client` | Client Spider for browser-based discovery |
| `browser` | AJAX Spider (deprecated for new crawls; remains AJAX without automatic remap) |

For queued crawls, `auto` selects HTTP without checking JavaScript coverage or switching crawlers after a start failure. Select the crawler appropriate for the authorized target. A successful HTTP crawl does not prove JavaScript routes were explored.

Client Spider jobs share the configured spider concurrency limit. AJAX Spider is deprecated for new crawls (emitting an advisory warning on start and idempotent replay) and uses a server-generated tracking ID because its native status and stop APIs are global. Prefer explicit `strategy=client` for future intentional browser crawls while keeping existing Operation IDs. See [Client Spider](../client-spider/), [AJAX Spider](../ajax-spider/), and [Migrating from AJAX Spider to Client Spider](../ajax-to-client-spider-migration/) for prerequisites, limits and outcome interpretation.

## Ask for a Crawl

With MCP ZAP Connect, **“crawl this site”** requests one HTTP crawl of the authorized target. The agent calls `zap_crawl_start` with `strategy=http` and tracks the returned Operation ID.

**“Crawl this site thoroughly”** asks the agent to run two passes in order. HTTP Spider follows ordinary links. Client Spider can discover routes that appear only after JavaScript runs in a browser.

1. Start the HTTP crawl and poll `zap_operation_status` with its Operation ID. Wait for `Status: SUCCEEDED`. If the HTTP crawl fails, is cancelled, or has an uncertain outcome, stop the sequence and report its status.
2. If browser crawling is in scope for the same target, call `zap_crawl_start` once with `strategy=client`. Track this pass with its own Operation ID. If you use idempotency keys, give each pass a different key. If the browser or required browser login profile is unavailable, report that only the HTTP pass completed. Never continue an authenticated crawl anonymously.
3. If asked to stop, end the sequence and use `zap_operation_stop` with the current pass’s Operation ID if it is still outstanding. After the browser finishes, check the discovered traffic before claiming coverage.

The agent submits each pass separately. Use explicit `strategy=http` for the first pass. A single call with `strategy=auto` does not request both spiders. A thorough crawl authorizes neither a wider target scope nor an active scan.

## Authentication and Scan Options

Prepared `kind: form` sessions support HTTP/auto crawling and active scans. Prepared `kind: browser` sessions require `strategy=client`; `strategy=browser` means AJAX Spider and does not accept a prepared authentication session. See [Authenticated Scanning](../authenticated-scanning-best-practices/).

When starting an active scan, use `recurse` to control recursion and `policy` to select a scan policy. Use an operator-configured policy name; the MCP catalog does not expose policy editing. See [Scan Policy Selection](../scan-policy-controls/).

<a id="http-crawl-limits-unreleased-correction"></a>

## HTTP Crawl Limits

In v0.20.0, HTTP Spider defaults to **1,000 children per node**, up from 10. The default depth stays at **10**. These settings apply to both anonymous and authenticated HTTP crawls.

| Setting | Server or Compose | Helm under `mcp.scan.limits` | Default |
| --- | --- | --- | --- |
| Children per node in ZAP's Sites tree | `ZAP_SPIDER_MAX_CHILDREN` | `spiderMaxChildren` | `1000` |
| Depth in link hops from the starting page | `ZAP_SPIDER_MAX_DEPTH` | `spiderMaxDepth` | `10` |

**Before upgrading**, check your environment and saved Helm values. An explicit value overrides the default. To keep the previous child limit, set `ZAP_SPIDER_MAX_CHILDREN=10` or set `mcp.scan.limits.spiderMaxChildren` to `10` in your Helm values. A value of `0` disables the corresponding limit. Client Spider uses the depth setting only.

Pages with many links can generate more requests and consume more memory after this change. The child limit applies to each parent in the current ZAP session. It sets neither a total request budget nor a request rate. Already queued links may still be fetched, and earlier visits can affect which children ZAP revisits. A successful crawl can therefore leave pages unvisited.

Keep the target scope and duration bounded. If coverage matters, check which pages were actually requested. The two settings have been independent since v0.15.0. In v0.14.0, the depth value was passed as the child limit.

## Storage and Recovery

Keep the same PostgreSQL records and Operation ID signing
secret across restarts and replicas. A signed Operation ID is tied to the
client and workspace that started the operation. Other clients in the same
workspace can review shared history but cannot reuse that ID.

MCP reserves capacity for uncertain starts and
lost tracking. After worker loss, an authorized client can
[stop an eligible crawl or active scan](../../operations/scan-queue-retry-policy/#stopping-a-crawl-or-active-scan-after-worker-loss)
through another replica using the original Operation ID.
See [Queue Retry and Launch Recovery](../../operations/scan-queue-retry-policy/).

For compatibility with older operation handles, see [Migrating older clients](../../getting-started/tool-migration/#existing-operation-handles).

## Finish the Evidence Workflow

After crawl or attack completion:

1. Run `zap_passive_scan_wait` and confirm analysis has drained.
2. Read findings for the target's `baseUrl`.
3. Generate and retrieve reports or snapshots as needed.

Completion alone does not prove coverage or a clean security result. See [Findings and Reports](../findings-and-reports/).
