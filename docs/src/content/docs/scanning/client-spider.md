---
title: "Client Spider"
editUrl: false
description: "Crawl JavaScript applications with Client Spider, verify browser login, and collect findings after a queued crawl."
---

In v0.19.0, Client Spider runs through the queue with `strategy=client`.
The Apple Silicon preview does not include a browser.

Client Spider explores a website using headless Firefox and ZAP's Client Side Integration browser extension. It can observe rendered page content, JavaScript navigation, and browser storage that ordinary HTTP link discovery does not see. Crawling generates traffic and observations for ZAP's checks; it does not itself run an active vulnerability scan.

## Choose a Crawler

| Crawl strategy | Queued execution with either storage backend |
| --- | --- |
| `http` | Traditional HTTP Spider job. |
| `client` | Client Spider job. |
| `browser` | Queue-managed AJAX Spider lifecycle (deprecated for new crawls; remains AJAX without automatic remap). |
| `auto` or omitted | HTTP Spider job; no automatic browser fallback. |

Use `http` for server-rendered links and explicit `client` for JavaScript applications, following [ZAP's recommended crawler](https://www.zaproxy.org/blog/2026-09-08-zap-updates-august-2026/). `auto` does not detect JavaScript coverage or select Client Spider. A successful HTTP crawl can still miss requests made only by JavaScript. Prepared form-login sessions use HTTP for both `http` and `auto`, without a browser fallback.

For a thorough crawl using HTTP Spider followed by Client Spider, see [Ask for a Crawl](../scan-execution-modes/#ask-for-a-crawl).

The strategy `browser` retains the AJAX Spider API route and is deprecated for new crawls (emitting an advisory warning on `zap_crawl_start` and idempotent replay). See [Migrating from AJAX Spider to Client Spider](../ajax-to-client-spider-migration/) before moving existing workflows. The authentication profile kind `browser` is a separate setting and currently works only with `strategy: client`.

ZAP describes Client Spider's direct access to page content in its [Client Spider documentation](https://www.zaproxy.org/docs/desktop/addons/client-side-integration/spider/). Coverage depends on the application, login state, and crawl limits. Do not assume it finds more issues than another crawler without comparing equivalent runs.

## Prerequisites and Limits

- ZAP Client Side Integration (`client`) add-on version **0.27.0 or newer**, Selenium, Firefox, and a compatible WebDriver. The default ZAP image used by Compose and Helm includes `client`, `spiderAjax`, Firefox and the WebDriver.
- For browser login: Authentication Helper and ZAP **2.16.1 or newer** for API configuration. Set `ZAP_API_READ_TIMEOUT_MS=60000` (`mcp.zapClient.readTimeoutMs: 60000` in Helm) so browser login has time to finish.
- `ZAP_SPIDER_MAX_DEPTH` sets the default depth (**10**). **0** means unlimited.
- `ZAP_MAX_SPIDER_SCAN_DURATION` sets the duration in minutes (**15** by default, **0** means unlimited) for queued crawls. The server sets ZAP's native duration option before starting; if that fails, it does not launch the crawl. Keep the setting consistent across replicas sharing ZAP.

Each crawl uses one headless Firefox browser. ZAP copies the duration setting into each crawl. Earlier Client versions could depend on browser events to notice the deadline; [Client `0.33.0`](https://github.com/zaproxy/zap-extensions/releases/tag/client-v0.33.0) fixes expiry when no new nodes are discovered. Browser shutdown remains cooperative, so the duration does not guarantee that all in-flight requests end at that instant. Queue and API timeouts remain separate. Upgrade all workers sharing a queue before submitting Client Spider jobs. Older workers cannot read stored `CLIENT_SPIDER` records, including completed jobs; account for the stored queue state before rolling workers back.

ZAP's [weekly and nightly defaults](https://www.zaproxy.org/blog/2026-10-01-zap-updates-september-2026/) now favor Client Spider and omit AJAX Spider and the DOM XSS Active Scan Rule add-on. Legacy AJAX compatibility belongs to ZAP; it does not change this server's strategy selection. For alternate or minimal images, verify the installed add-ons, browser, and start/status/stop APIs before use. Client Spider crawling does not replace a DOM XSS active scan rule: record the actual rule inventory when comparing security coverage.

<a id="guided-crawl"></a>

## Start a Client Spider Crawl

Call `zap_crawl_start` with these arguments:

```json
{
  "targetUrl": "https://shop.example.com/",
  "strategy": "client"
}
```

Use an authorized target reachable from the ZAP browser. For the supplied Juice Shop lab, use its address on ZAP's network rather than assuming the browser shares your machine's `localhost`.

In v0.20.0, crawls use the PostgreSQL queue. An optional `idempotencyKey` deduplicates equivalent requests from the same caller. Changing parameters while reusing the key causes rejection. Use the returned **Operation ID** as `operationId` for `zap_operation_status` and `zap_operation_stop`. An accepted crawl may still be waiting for capacity.

## Crawl Behind a Login

Configure an operator-managed [`kind: browser` profile](../authenticated-scanning-best-practices/#browser-authentication-for-client-spider), with a credential reference, login URL, and logged-in indicator.

If browser-storage findings are missing after login, follow the
[browser-storage troubleshooting steps](#browser-storage-alerts-missing-during-login).
A fresh ZAP session may need a saved page record before it can attach those
observations to an alert.

1. Call `zap_auth_session_prepare` with that `profileId` and a protected `targetUrl` whose response proves login. Use a non-sensitive path such as `/account`. Builds with the V14 migration save this path for [validation across replicas](../authenticated-scanning-best-practices/#reusing-a-prepared-session) and reject queries, fragments, user information and session parameters.
2. Call `zap_auth_session_validate`, passing the returned session ID as `sessionId`. Continue only after `Valid: true`.
3. Call `zap_crawl_start` with the site's crawl URL, `strategy: client`, and the same session ID as `authSessionId`.
4. Check that fresh requests reached protected content as the expected user.

Browser profiles enable automatic session detection, allowing ZAP to replay cookies or header tokens, including bearer tokens, during verification. This addresses applications such as Juice Shop where the browser login succeeds but a separate verification request would otherwise omit the token. A public page returning HTTP `200` is not proof of login.

Automatic replay depends on ZAP's passive Session Detection rule. Keep that rule enabled and let earlier passive work settle before browser authentication. A successful browser login does not prove ZAP has detected a session it can replay. If validation returns `Valid: false`, pause the workflow and inspect session detection, protected responses and the profile; do not treat the browser login alone as successful verification.

This profile supports automatic username/password login in queued Client Spider crawls. It does not configure custom login steps, MFA, or CAPTCHA. Browser sessions are rejected by `auto`, HTTP, AJAX, and active scans; keep a separate form profile for supported HTTP and active-scan workflows.

## Lifecycle and Permissions

Use the returned Operation ID with `zap_operation_status` and `zap_operation_stop`. Client Spider jobs share the spider concurrency limit and startup retry policy. Use the Operation ID for control. The native scan number is for diagnostics.

Starts require `zap:scan:crawl:run`, status requires `zap:scan:read`, and stopping requires `zap:scan:stop`.

### Reading a stopped crawl

Use the original Operation ID with `zap_operation_status`. A stopped Client Spider job uses the same unified status fields as every other scan type:

```text
Status: STOPPED
Outcome: UNCONFIRMED
Progress: 100%
```

`STOPPED` with `Outcome: UNCONFIRMED` means the crawler is no longer running,
without claiming natural completion. Client Spider can report 100% for several
reasons; percentage and elapsed time alone cannot distinguish natural
completion, a timeout, cancellation, or failure, so coverage remains unconfirmed.

When a matching companion observation records a lower percentage at stop time,
that observed percentage takes precedence in `Progress:`. A job that failed or
was cancelled before the browser started reports `Status: FAILED` (`Outcome: FAILED`)
or `Status: CANCELLED` (`Outcome: CANCELLED`).

### Stopping a running crawl

Use the same Operation ID on the original MCP replica or another replica in
the same workspace. Both use the companion to confirm that the original
Client Spider crawl ended.

1. When `zap_operation_status` shows `Crawl Stop: available`, call `zap_operation_stop`
   once with the original Operation ID.
2. `Crawl Stop: pending` means the queue slot is still reserved. A fresh
   observation can still show `Status: RUNNING`. `Crawl Stop Delivery: acknowledged`
   means the companion accepted the request. Keep checking `zap_operation_status`.
3. After the companion confirms cleanup, the job reports `Status: STOPPED` and
   `Outcome: UNCONFIRMED`. You can see that a stop was requested, but Client
   Spider cannot distinguish the request from a natural finish already in progress.

If a reply is lost or progress goes stale, check the same operation again.
A percentage of 100% alone cannot release the slot. If MCP cannot verify the
original run, it refuses to send a stop using the scan number alone.

See [Stopping a crawl after worker loss](../../operations/scan-queue-retry-policy/#stopping-a-crawl-after-worker-loss).

## Findings and Reports

Follow these steps after the crawl stops and any queue hold has been resolved.

1. Check actual discovered traffic and authenticated responses. `100%` or `Status: STOPPED` does not prove complete coverage.
2. Run `zap_passive_scan_wait` to let passive analysis finish.
3. Call `zap_findings_summary` with `baseUrl` set to the target, then `zap_findings_details` for evidence.
4. Call `zap_report_generate` with the same `baseUrl` and `format: html` or `format: json`.
5. Read the returned artifact using `zap_report_read` with its `reportPath`.

Findings and reports use the **shared ZAP session**. Filtering by `baseUrl` narrows the target; it does not isolate one Client Spider scan ID. Repeated crawls and other scans can contribute to the same report. Alert instances are recorded examples, not necessarily distinct confirmed vulnerabilities.

There is currently no dedicated crawler results-list or Client Map export tool in the MCP tool catalog. For controlled comparisons, use separate ZAP sessions or instances with the same target, authentication, and crawl settings. See [Findings and Reports](../findings-and-reports/).

## Browser-Storage Alerts Missing During Login

Browser login can succeed even when ZAP cannot attach a browser-storage
observation to a saved page record. If storage findings are missing, inspect
ZAP's logs for missing-history-reference or unable-to-raise-alert warnings.
These warnings can affect session-storage, local-storage and JWT-storage
findings independently of authentication success.

<a id="tested-workaround-visit-the-home-page-before-login"></a>
<a id="visit-the-home-page-before-login"></a>

### Previsit limitation and MCP-only access

MCP ZAP Server is the sole application client of the managed ZAP API, and the
supplied deployments keep ZAP’s API internal. MCP has **no standalone previsit
tool** to seed the ZAP session before browser login, and calling ZAP’s API
directly is not a supported MCP workflow.

If browser-storage findings are missing after login:

1. Review ZAP’s logs for missing-history-reference or unable-to-raise-alert warnings when interpreting the findings report.
2. Prepare and validate the browser-authentication session through MCP (`zap_auth_session_prepare` and `zap_auth_session_validate`) as described above, continuing only after `Valid: true` and positive evidence of the expected user.
3. Run the authenticated Client Spider via `zap_crawl_start` (`strategy: client`), wait for passive scanning (`zap_passive_scan_wait`), and inspect the MCP findings and ZAP logs together.

<a id="evidence-and-scope"></a>

### Troubleshooting scope

Reviewing ZAP logs alongside the findings report is a troubleshooting step, not
a guarantee that every browser-storage finding will be recorded. ZAP's
[general testing guide](https://www.zaproxy.org/docs/desktop/start/pentest/)
recommends exploration before active scanning; its
[Juice Shop authentication guide](https://www.zaproxy.org/docs/testapps/juiceshop/)
describes the application's login setup. A finished crawl and an empty passive
backlog do not prove that every browser-storage observation became a finding.
