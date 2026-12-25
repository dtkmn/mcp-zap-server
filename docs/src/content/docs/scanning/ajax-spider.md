---
title: "AJAX Spider"
editUrl: false
description: "Deprecated for new crawls: start, track, and stop an existing AJAX Spider workflow, or migrate to Client Spider."
---
**Deprecated for new crawls:** `zap_crawl_start` with `strategy=browser` (AJAX Spider) is deprecated for new crawls and returns an advisory deprecation warning on start and idempotent replay. Prefer explicit [Client Spider](../client-spider/) with `strategy=client` for future intentional JavaScript crawls, following [ZAP's recommendation](https://www.zaproxy.org/blog/2026-09-08-zap-updates-august-2026/). `strategy=browser` remains AJAX Spider without automatic remapping, `auto`/omitted remains HTTP Spider, existing queued AJAX Operation IDs retain their current status and stop behavior, and currently supported legacy direct handles remain unchanged here (subject to the separately announced [direct Operation ID retirement notice](https://github.com/dtkmn/mcp-zap-server/discussions/455)). See [Migrating from AJAX Spider to Client Spider](../ajax-to-client-spider-migration/).

AJAX Spider uses a real browser to explore rendered pages and JavaScript navigation. Browser crawling does not guarantee that every route is discovered or that WAF and bot protections are bypassed.

<a id="guided-lifecycle"></a>

## Start, Track, or Stop an AJAX Crawl

Use `zap_crawl_start` with `strategy=browser`, then pass its Operation ID to `zap_crawl_status` and `zap_crawl_stop`. Starting or replaying a `strategy=browser` crawl includes an advisory deprecation warning note recommending explicit `strategy=client` for future intentional crawls while keeping the current Operation ID; `zap_crawl_status` and `zap_crawl_stop` do not emit that warning. Do not submit a replacement crawl while an accepted or held AJAX job is still outstanding.

Client Spider supports browser authentication profiles. The AJAX API route selected by `strategy=browser` rejects `authSessionId`.

## Resource Limits

Each MCP-managed AJAX crawl uses one browser, overriding ZAP's native or custom browser-count setting. This bounds browser startup resource use; it can change throughput and the pages reached within a time limit compared with a multi-browser configuration.

`ZAP_MAX_SPIDER_SCAN_DURATION` sets the AJAX crawl duration in minutes (default `15`; `0` means unlimited). ZAP enforces this limit cooperatively: browser initialization and shutdown can continue after the timer expires. Timer expiry alone does not establish that the crawler or all browser requests have stopped.

## When To Use It

Keep AJAX Spider for existing workflows that need its API or crawl behavior. Choose the crawler with the `strategy` argument.

- `http`: queued traditional HTTP link discovery.
- `client`: queued Client Spider.
- `browser`: queue-managed AJAX Spider (deprecated for new crawls; remains AJAX without automatic remap).
- `auto` or omitted: queued HTTP Spider, with no automatic browser fallback after a failure.

These strategies work with both SQLite and PostgreSQL storage.

`auto` does not inspect JavaScript coverage. HTTP start success alone is not a reason to assume a modern application's routes were explored.

The default ZAP image used by Compose and Helm includes both `spiderAjax` and `client`. ZAP [removed AJAX Spider from weekly/nightly defaults](https://www.zaproxy.org/blog/2026-10-01-zap-updates-september-2026/) but keeps it available in the Marketplace and provides legacy compatibility through Client Spider when AJAX is absent. That compatibility belongs to ZAP. An alternate or minimal image still needs compatible APIs, a browser, and the required add-ons; verify those before using it with this server.

## Queue Tracking

AJAX queue jobs retain a server-generated backend tracking ID. It is not an independent native ZAP scan ID; the underlying AJAX status and stop APIs remain global. Do not treat an old AJAX Operation ID as an independent crawler instance. Use Client Spider when native scan-specific status and stopping are required.

Use an optional `idempotencyKey` for equivalent admission requests. Queue tracking does not prove crawl coverage.

## After The Crawl

ZAP's AJAX status confirms whether the crawler is running, not whether crawling succeeded. A finished queue lifecycle also does not prove coverage. Check the discovered traffic and follow the crawl with `zap_passive_scan_wait` before findings review or report generation.

In AJAX Spider `23.33.0`, the stop API can report stopped while its worker is still initializing browsers or finishing cleanup. ZAP can still reject a new start as busy until that worker finishes. Queued work waits for the engine within its configured wait limit; a stop response does not establish readiness for another crawl or immediate termination of all requests.

Crawler selection and vulnerability-rule coverage are separate. Weekly/nightly defaults also omit the DOM XSS Active Scan Rule add-on; using Client Spider does not by itself provide the same active checks. Record installed rules when comparing findings across images.

## Best Practices

- use HTTP Spider for simple server-rendered sites
- prefer explicit `strategy=client` ([Client Spider](../client-spider/)) for new JavaScript application workflows, and follow the [AJAX-to-Client Spider migration guide](../ajax-to-client-spider-migration/) when moving existing callers (using a fresh `idempotencyKey`)
- retain existing AJAX Operation IDs for status and stop; do not replace accepted or held work
- watch memory usage because browser crawling is heavier than the HTTP spider
