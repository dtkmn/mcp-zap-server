---
title: "Migrating from AJAX Spider to Client Spider"
editUrl: false
description: "Move future browser crawls from deprecated strategy=browser (AJAX Spider) to explicit strategy=client (Client Spider) while retaining existing Operation IDs."
---

`zap_crawl_start` with `strategy=browser` (AJAX Spider) is **deprecated for new crawls**. Prefer explicit `strategy=client` ([Client Spider](../client-spider/)) for future intentional JavaScript and browser crawls.

## Deprecation Status and Unchanged Behavior

This deprecation is advisory:

- `strategy=browser` **remains AJAX Spider** and is not disabled, remapped, or redirected to Client Spider.
- `strategy=auto` and an omitted `strategy` continue to select HTTP Spider without automatic browser fallback.
- New `zap_crawl_start` calls and idempotent replays that resolve to `strategy=browser` include a deprecation warning `Note:` recommending explicit `strategy=client` for future intentional crawls while retaining the current Operation ID.
- `zap_crawl_status` and `zap_crawl_stop` do **not** emit the start deprecation warning. Existing queued AJAX Operation IDs retain their current behavior and limits, and currently supported legacy direct AJAX handles remain unchanged by this advisory deprecation (subject to the separately announced [direct Operation ID retirement notice](https://github.com/dtkmn/mcp-zap-server/discussions/455)).
- No removal date, target version, or countdown is announced here. Existing workflows continue to work while callers migrate intentionally.

## Prerequisites and Limitations

Before switching a workflow from `strategy=browser` to `strategy=client`, verify the runtime prerequisites and behavioral differences:

| Area | AJAX Spider (`strategy=browser`, deprecated) | Client Spider (`strategy=client`, preferred) |
| --- | --- | --- |
| ZAP add-ons and browser | Requires `spiderAjax`, Selenium, Firefox, and WebDriver. | Requires Client Side Integration (`client`) **0.27.0+** (`0.33.0+` fixes idle expiry when no new nodes are discovered), Selenium, headless Firefox, and a compatible WebDriver. |
| Bundled images | Included in the default Compose/Helm ZAP image. Not included in the Apple Silicon preview. | Included in the default Compose/Helm ZAP image. Not included in the Apple Silicon preview. |
| Depth and duration limits | Uses `ZAP_MAX_SPIDER_SCAN_DURATION` (default `15` min, `0` unlimited) and forces `1` browser per MCP-managed run. Does not apply `ZAP_SPIDER_MAX_DEPTH`. | Uses `ZAP_SPIDER_MAX_DEPTH` (default `10`, `0` unlimited) and `ZAP_MAX_SPIDER_SCAN_DURATION` (default `15` min, `0` unlimited), applied natively before launch (fails before start on configuration error). Browser shutdown is cooperative for both crawlers. |
| Authentication | Rejects `authSessionId` (unauthenticated crawls only). | Supports operator-configured `kind: browser` profiles via `zap_auth_session_prepare` and `zap_auth_session_validate` (requires Authentication Helper, ZAP **2.16.1+**, and `ZAP_API_READ_TIMEOUT_MS=60000` / Helm `mcp.zapClient.readTimeoutMs: 60000`). |
| Scan tracking ID | MCP-local tracking ID over ZAP's global AJAX status/stop APIs. | Native ZAP scan ID per crawl, supporting scan-specific status/stop and `TRACKING_LOST` detection. |
| Raw crawler options and URL export | Not exposed through MCP. | Not exposed through MCP (no raw crawler options, custom scripts, or Client Map / crawled-URL export tool). |

Key limitations to account for during migration:

- **Authentication scope:** Client Spider `kind: browser` profiles support automatic username/password login only. They do not support custom login steps, client scripts, MFA, or CAPTCHA, and `strategy=client` rejects `kind: form`, `bearer`, and `api-key` sessions. A prepared browser session cannot be used with `zap_attack_start`; authenticated active testing still requires a separate `kind: form` profile where the target supports it. See [Authenticated Scanning](../authenticated-scanning-best-practices/#browser-authentication-for-client-spider).
- **Alternate or minimal ZAP images:** ZAP's [weekly and nightly defaults](https://www.zaproxy.org/blog/2026-10-01-zap-updates-september-2026/) omit AJAX Spider and the DOM XSS Active Scan Rule add-on while keeping AJAX Spider in the Marketplace. That upstream default does not change this server's strategy selection. On custom or minimal images, verify installed add-ons, Firefox/WebDriver, and APIs before crawling. Client Spider crawling does not replace a DOM XSS active scan rule; record the actual installed rule inventory when comparing coverage across images.
- **Queue worker rollout:** Upgrade all MCP workers sharing a queue before submitting `CLIENT_SPIDER` jobs. Older workers cannot read stored `CLIENT_SPIDER` records.
- **Coverage comparison:** Do not assume Client Spider discovers identical routes or more issues than AJAX Spider without comparing equivalent runs and reviewing actual discovered traffic.

## Migrate Future Crawl Requests

Do **not** replace an accepted, running, or held (`STARTING` or `START_OUTCOME_UNKNOWN`) AJAX crawl with a new Client Spider call while the original job is still outstanding. Keep the original AJAX Operation ID to check status or request stop as appropriate.

For **future intentional browser crawls**:

1. Change `"strategy"` explicitly from `"browser"` to `"client"` in `zap_crawl_start`.
2. Supply a **fresh `idempotencyKey`** whenever your client uses idempotency keys. Reusing an `idempotencyKey` that was previously admitted for `strategy=browser` (`AJAX_SPIDER`) with `strategy=client` (`CLIENT_SPIDER`) is rejected as a conflicting scan request.

Previous request (deprecated for new crawls):

```json
{
  "targetUrl": "https://shop.example.com/",
  "strategy": "browser",
  "idempotencyKey": "shop-crawl-ajax-001"
}
```

Future intentional request (explicit Client Spider with a fresh key):

```json
{
  "targetUrl": "https://shop.example.com/",
  "strategy": "client",
  "idempotencyKey": "shop-crawl-client-002"
}
```

If a client replays an identical `strategy=browser` request with its original `idempotencyKey`, the queue returns the existing backend job (along with the advisory deprecation warning) and signs a fresh Operation ID handle referencing that same backend job. Retain your original Operation ID rather than comparing handle bytes or submitting a replacement crawl.

## Existing Queued and Legacy Operation IDs

Existing AJAX handles remain usable under their existing rules:

- **Queued AJAX handles (`Execution Mode: queue`, `Strategy: browser`):** Keep their existing `zap_crawl_status` and `zap_crawl_stop` behavior, client and workspace isolation, and Operation ID signing-secret requirement. On PostgreSQL deployments with opt-in [companion progress observations](../../operations/scan-queue-retry-policy/#companion-engine-progress-observations-opt-in-postgresql), `zap_crawl_status` continues to report fresh exact-bound AJAX `RUNNING` lifecycle state (with percentage and activity unavailable) while keeping `Queue Control State: START_OUTCOME_UNKNOWN` and `Controller Restrictions` separate.
- **Legacy direct AJAX handles (`Execution Mode: direct`, `Strategy: browser`):** Preserve current `zap_crawl_status` and `zap_crawl_stop` compatibility while the same signing secret remains configured. This advisory AJAX deprecation does not extend legacy direct handles beyond the separately announced [direct Operation ID retirement notice](https://github.com/dtkmn/mcp-zap-server/discussions/455). Direct AJAX status and stop call ZAP's global AJAX APIs and do not provide per-run isolation or queued terminal history. See [Existing Operation Handles](../../getting-started/tool-migration/#existing-operation-handles).

Neither `zap_crawl_status` nor `zap_crawl_stop` emits the start deprecation warning.

## Shared-Session Findings and Reports

Both AJAX Spider and Client Spider write traffic into the **shared ZAP session**:

- Crawl Operation IDs (`http`, `client`, and `browser`) cannot be passed as `operationId` to `zap_report_generate`, `zap_report_read`, or `zap_report_read_chunk`. Per-run retained JSON reports apply only to completed queued active scans with verified launch receipts.
- After a crawl stops, run `zap_passive_scan_wait`, then call `zap_findings_summary`, `zap_findings_details`, and `zap_report_generate` with `baseUrl` set to the scanned target, and read the artifact with `zap_report_read` or `zap_report_read_chunk` using `reportPath`.
- Filtering by `baseUrl` narrows by target origin or path prefix; it does not isolate one crawl ID from other scans in the same ZAP session. See [Findings and Reports](../findings-and-reports/).

## Cancellation Uncertainty and Outcome Interpretation

- **Progress percentages do not prove termination or coverage:** A progress value of `100%` alone does not establish native termination, queue completion, or complete route discovery (for example, a queue job can still be `RUNNING`, `FAILED`, or held in `START_OUTCOME_UNKNOWN` when a progress sample reads `100%`).
- **Check the crawl and queue separately.** Both crawlers can report a stop without a reason. [Client Spider status](../client-spider/#reading-a-stopped-crawl) shows `Crawl Status: STOPPED` and `Stop Reason: Unconfirmed` separately from the queue result. A queue status of `SUCCEEDED` does not establish complete coverage.
- **Stop acknowledgement is not verified termination:** Calling `zap_crawl_stop` requests cancellation and records durable stop intent on queued jobs, which does not by itself confirm that ZAP has ended the crawl or finished browser cleanup. Check `zap_crawl_status` with the original Operation ID to observe whether the queue confirms `CANCELLED` or reports cancellation pending or unconfirmed.
- **AJAX global stop and busy cleanup:** Because AJAX Spider uses global status and stop APIs, MCP serializes queued AJAX starts and cancellations under a shared lifecycle lock. In AJAX Spider `23.33.0`, the stop API can report stopped while browser initialization or cleanup is still finishing, leaving ZAP temporarily busy for a subsequent AJAX start.
- **Pending or unconfirmed cancellation:** Cancelling any queued crawl during `STARTING` or `START_OUTCOME_UNKNOWN` records durable cancellation intent without confirming native termination. If the shared retry window (`ZAP_SCAN_QUEUE_CANCEL_MAX_WAIT_MS`) expires, status reports cancellation as unconfirmed and capacity remains reserved.
- **Held controller ownership across replicas:** If an owning replica stops mid-run and another replica reads the original Operation ID, `Queue Control State: START_OUTCOME_UNKNOWN` remains held. Read-only `zap_crawl_status` checks remain permitted, while the non-owning replica cannot adopt, cancel, or confirm completion of the scan. Client Spider jobs that enter `TRACKING_LOST` remain eligible for operator slot release via `zap_scan_job_reconcile` after independent stop confirmation; see [Queue Retry and Launch Recovery](../../operations/scan-queue-retry-policy/).

## MCP-Only Access Boundary

MCP ZAP Server is the sole application client of the managed ZAP API. Keep ZAP's API address, credentials, and raw engine scan numbers internal.

- Start, monitor, and stop crawls, prepare and validate browser authentication, wait for passive analysis, review findings, and retrieve reports exclusively through MCP tools using MCP Operation IDs and report paths.
- Do not call the ZAP API directly, open the ZAP UI to manage MCP-owned crawls, or substitute raw ZAP scan IDs for MCP Operation IDs.
- MCP has no standalone previsit tool (such as direct `core/accessUrl` calls) and no crawled-URL or Client Map export tool. If browser-storage alerts are missing after Client Spider login, follow [Client Spider browser-storage troubleshooting](../client-spider/#browser-storage-alerts-missing-during-login).

## Related Guides

- [Client Spider](../client-spider/)
- [AJAX Spider](../ajax-spider/)
- [Scan Execution](../scan-execution-modes/)
- [Authenticated Scanning Reference](../authenticated-scanning-best-practices/)
- [Findings and Reports](../findings-and-reports/)
- [Scan Queue Retry and Backoff Policy](../../operations/scan-queue-retry-policy/)
- [Migrating Older Clients](../../getting-started/tool-migration/)
