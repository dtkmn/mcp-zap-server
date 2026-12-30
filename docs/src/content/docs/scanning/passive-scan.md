---
title: "Passive Scan"
editUrl: false
description: "Understand passive backlog status and when to wait before reading findings."
---
Passive scanning in ZAP runs asynchronously after traffic has already been captured. That means a crawl or active scan can finish before passive rules are done producing findings.

Use the passive scan tools when you need to know whether findings are still changing or when you want a bounded wait before reading alerts or generating reports.

## Available Tools

- `zap_passive_scan_status`
- `zap_passive_scan_wait`
- [`zap_passive_scan_replay`](#experimental-rust-replay) (optional, synthetic data only)

## `zap_passive_scan_status`

Returns:

- whether passive analysis is complete
- how many records are still waiting to be scanned
- how many passive scan tasks are active
- whether passive scanning is restricted to in-scope traffic only

Use this when:

- you want a fast non-blocking status check
- an agent needs to decide whether to wait or move on
- you are debugging why findings are still changing after crawl or scan steps

## `zap_passive_scan_wait`

Parameters:

- `timeoutSeconds` accepts `1`–`300` seconds; default `60`
- `pollIntervalMs` accepts `1`–`10000` milliseconds; default `1000`

Behavior:

- polls the passive backlog until it reaches zero
- returns early when the backlog is drained
- times out deterministically if passive analysis is still running
- returns by the accepted wait deadline, even if an engine status request is slow
- allows at most four concurrent waits per server instance; excess waits return a capacity error
- interrupts waiting work when the caller cancels; an engine request already in flight may finish at its configured network timeout
- reports completion as `unknown` if the deadline expires before any engine status read finishes

Use this when:

- you need a stable point before calling findings or report tools
- you want an agent workflow to block until passive analysis has caught up

## When To Wait

Use `zap_passive_scan_wait` after:

- `zap_crawl_start`
- `zap_attack_start`

The rule is simple: if the next step is findings review or report generation, passive wait should usually come first.

## Example Workflow

<a id="guided-flow"></a>
<a id="queue-managed-flow"></a>

### Wait for Findings After a Crawl or Active Scan

1. Submit a crawl with `zap_crawl_start` or an active scan with `zap_attack_start`.
2. Use the returned Operation ID with `zap_operation_status`. Follow the **Next Actions** in the reply. For browser and client crawls, a stopped crawl tells you ZAP has finished crawling. Check the captured traffic to see what it reached.
3. When you are ready to review the captured traffic, run `zap_passive_scan_wait` to let passive rules finish analyzing it.
4. Read the available findings or generate a report.

## Notes

- passive wait does not replace queue status
- queue status tells you whether the long-running job is finished
- passive wait tells you whether findings generation has caught up

If passive wait times out, use `zap_passive_scan_status` to inspect backlog and decide whether to retry or proceed with partial results.

## Experimental Rust replay

ZAP handles all captured traffic. With replay enabled, `zap_passive_scan_replay`
also lets you check one **invented** HTTP exchange with the local Rust engine.
It evaluates the supplied data in memory at the fixed origin `synthetic.invalid`.
It makes no target requests, reads no ZAP messages and leaves ZAP's backlog,
findings, history and reports unchanged. Never send real traffic or secrets.

### Enable on a local JVM server

Replay is off by default. The server still needs its usual ZAP configuration.
Supply a separate, trusted build of `passive-http-engine` with `--mcp-v1`
support. From its source directory, using a Rust 2024 toolchain and the default
Cargo target directory, run the following in the server's launch environment.

```sh
cargo build --release --locked --offline
export ZAP_EXPERIMENTAL_RUST_PASSIVE_EXECUTABLE="$(pwd -P)/target/release/passive-http-engine"
export ZAP_EXPERIMENTAL_RUST_PASSIVE_SHA256="$(shasum -a 256 "$ZAP_EXPERIMENTAL_RUST_PASSIVE_EXECUTABLE" | cut -d ' ' -f 1)"
export ZAP_EXPERIMENTAL_RUST_PASSIVE_ENABLED=true
```

Use an absolute path without symlinks. Protect the binary and its parent
directories from untrusted writes. It runs with the server's account privileges.
The server checks the SHA-256 at startup and before each replay. An invalid
installation prevents startup when replay is enabled. After rebuilding, verify
the new binary and update the configured hash.

Use API-key or JWT authentication with `MCP_SECURITY_AUTHORIZATION_MODE=enforce`.
Other modes hide the tool. Grant `zap:scan:passive:replay` to the client and
`mcp:tools:list` for discovery. Check existing wildcard grants before enabling
replay. A permitted `*` includes this operation. The backlog scope
`zap:scan:read` alone does not. Restart the server and reconnect the client.
To remove the tool, set `ZAP_EXPERIMENTAL_RUST_PASSIVE_ENABLED=false` and
restart the server.

### Replay an exchange

Call `zap_passive_scan_replay` with arguments like these.

```json
{
  "status": 200,
  "path": "/items",
  "responseHeaders": ["Content-Type: text/html"],
  "responseBody": "<a href='#'>Café</a>"
}
```

Supply `status` (100–599), ordered `responseHeaders` and a UTF-8
`responseBody` up to 8,192 bytes. Use `[]` and `""` for empty fields.
Repeated header lines are preserved. Each call starts a fresh session.

- `method` defaults to `GET`. For `POST`, a nonempty `requestBody` requires
  `Content-Type: application/x-www-form-urlencoded` in `requestHeaders`.
- `path` defaults to `/`. Use a single leading slash and simple ASCII path,
  query and form fields. Path and form data are each limited to 512 bytes.
- `secure` defaults to `false`. Set it to `true` to model HTTPS.
  `threshold` accepts `low`, `medium` (default) or `high`.
- Use up to 24 response and 8 request headers in printable ASCII. Request
  headers can be `Accept`, `Accept-Language`, `Cache-Control`, `Content-Type`,
  `User-Agent` or `X-Fixture`. Omit credentials, host and framing headers.

Results identify `backend: rust` and return alert IDs, references, names, risk,
confidence, CWE and WASC metadata. Raw messages and evidence are omitted.
`coverage` is always `partial`. The catalog lists 55 rule IDs. Rules 20020 and
10116 lack advisory and release data respectively, and other rules depend on
the exchange and built-in defaults. An empty alert list gives no assurance
about a live site.

Each server instance accepts two simultaneous replays. Excess calls fail
immediately. The child process has five seconds after launch. Each encoded
exchange and engine reply is limited to 16 KiB, with at most 100 alerts.
Unsupported encodings, exceeded limits and process failures return an error
without a partial alert list or a retry through ZAP.
