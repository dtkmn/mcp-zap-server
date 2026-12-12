# Install MCP ZAP Server For Agentic MCP Clients

Use Docker Compose for normal installs. This project is a streamable HTTP MCP server that runs with a ZAP sidecar; do not install it as a stdio-only MCP package.

The standalone OCI example below selects the published `v0.17.1` release, available
from GHCR and Docker Hub for Linux AMD64 and ARM64. Use the
[v0.17.1 release and upgrade guide](https://github.com/dtkmn/mcp-zap-server/blob/v0.17.1/docs/releases/RELEASE_NOTES_0.17.1.md)
for that release's requirements.

For the execution options available in `v0.17.1`, use its
[tagged guide](https://github.com/dtkmn/mcp-zap-server/blob/v0.17.1/docs/src/content/docs/scanning/scan-execution-modes.md).
Scanner `0.18.0` queues every new crawl and active scan and records each start attempt.
For Postgres, `0.18.0` requires V9 and `0.17.1` uses V1–V8. To set up
`0.19.0`, use [Self-Serve First Run](docs/getting-started/SELF_SERVE_FIRST_RUN.md)
after verifying its tag and image. See the [0.18.0 upgrade guide](docs/releases/RELEASE_NOTES_0.18.0.md)
before changing an existing installation.

## What This Server Does

MCP ZAP Server lets authorized clients use ZAP for:

- traditional Spider, AJAX Spider, Client Spider, active scan, passive scan, API import, findings, reports, and scan history tools
- API-key or JWT authentication for the MCP endpoint
- tool-scope authorization, runtime policy controls, rate limits, request limits, audit events, and metrics
- Docker Compose for local/self-hosted use and Helm for Kubernetes deployments

## Install Locally

Follow [Self-Serve First Run](docs/getting-started/SELF_SERVE_FIRST_RUN.md)
for prerequisites, the supported `./bin/bootstrap-local.sh --start` path,
version selection, restart, and recovery. The stack does not bundle an MCP
client; configure the user's chosen client separately.

Before assisting with setup:

- Download images, run local containers, and edit client settings within the
  user's authorized setup scope. Preserve unrelated settings and connections;
  obtain permission for changes beyond that scope.
- Inspect the existing setup before replacing it. Preserve `.env`, credentials,
  workspace contents, and the user's selected version. Do not use bootstrap
  `--force` for recovery; it resets settings and rotates API keys.
- Keep credentials in private local settings. Never print API keys, tokens,
  complete credential-bearing configs, or private logs into the conversation.
- Report readiness only after the startup checks succeed and the client can
  discover tools. If blocked, use the existing guide's diagnostics and report
  the failing step instead of treating installation as a working connection.

For source builds, use [contributor setup](CONTRIBUTING.md#local-stack).

## MCP Client Configuration

Use Streamable HTTP with the `X-API-Key` header from `MCP_API_KEY` in `.env`.
Follow the [client compatibility and setup guide](docs/src/content/docs/getting-started/mcp-client-authentication.md)
for the user's client and its connection requirements. Do not assume one client's
configuration schema or environment-variable syntax works in another client.
The default `http://localhost:7456/mcp` endpoint requires a client running on
the same host as Compose; web-only clients cannot reach that loopback address.

## Standalone OCI Image With External ZAP

Use this path only when you already run, or are willing to run, ZAP separately. Marketplace and registry clients do not automatically start the ZAP sidecar for this package.

This recipe runs released `v0.17.1`. Create a shared network and report workspace
volume, then initialize the workspace for the standard ZAP container UID/GID:

```bash
docker network create mcp-zap-network
docker volume create mcp-zap-wrk
export ZAP_API_KEY="$(openssl rand -hex 32)"
export MCP_API_KEY="$(openssl rand -hex 32)"

docker run --rm \
  --user root \
  -v mcp-zap-wrk:/zap/wrk \
  zaproxy/zap-stable:2.17.1@sha256:d0fa70b1d435b883ed66ab97f8b50a5406dc75e9fbaeef80a8884293c8f9437c \
  sh -c 'mkdir -p /zap/wrk && chown -R 1000:1000 /zap/wrk && chmod -R u+rwX,g+rwX /zap/wrk'
```

Start ZAP with the same report workspace mounted:

```bash
docker run -d \
  --name mcp-zap-zap \
  --network mcp-zap-network \
  -v mcp-zap-wrk:/zap/wrk \
  -e ZAP_API_KEY="$ZAP_API_KEY" \
  zaproxy/zap-stable:2.17.1@sha256:d0fa70b1d435b883ed66ab97f8b50a5406dc75e9fbaeef80a8884293c8f9437c \
  zap.sh -daemon -host 0.0.0.0 -port 8090 \
  -config start.checkForUpdates=false \
  -config "api.key=$ZAP_API_KEY" \
  -config "api.addrs.addr.name=.*" \
  -config "api.addrs.addr.regex=true"
```

Then start the MCP server image:

```bash
docker run -d \
  --name mcp-zap-server \
  --network mcp-zap-network \
  --user 1000:1000 \
  -p 127.0.0.1:7456:7456 \
  -v mcp-zap-wrk:/zap/wrk \
  -e ZAP_API_URL=mcp-zap-zap \
  -e ZAP_API_PORT=8090 \
  -e ZAP_API_KEY="$ZAP_API_KEY" \
  -e MCP_SECURITY_MODE=api-key \
  -e MCP_SECURITY_ENABLED=true \
  -e MCP_SECURITY_ALLOW_PLACEHOLDER_API_KEY=false \
  -e MCP_API_KEY="$MCP_API_KEY" \
  ghcr.io/dtkmn/mcp-zap-server:v0.17.1
```

Check the MCP server:

```bash
curl http://127.0.0.1:7456/actuator/health
```

Configure the MCP client to use:

```text
http://localhost:7456/mcp
```

and send:

```text
X-API-Key: $MCP_API_KEY
```

The `mcp-zap-wrk:/zap/wrk` volume must be mounted into both containers. ZAP writes report artifacts there, and the MCP server reads those same paths back for report and evidence-handoff tools. The MCP container is run as UID/GID `1000:1000` to match the standard `zaproxy/zap-stable` container user, so report directories remain writable by both containers.

The pinned `v0.17.1` image predates both the launch journal and SQLite job storage.

For a **current-source deployment**, follow [contributor setup](CONTRIBUTING.md#local-stack)
and [launch recovery](docs/src/content/docs/operations/scan-queue-retry-policy.md#restart-and-ownership)
before starting it. The default single-controller job store uses SQLite. The
source Compose configuration supplies a persistent MCP-only volume. Custom
containers must mount writable private storage outside report and automation
directories and set `ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY` to a directory within
it. When replacing the old in-memory queue, finish outstanding work and stop
the old MCP instance before selecting a fresh private volume for SQLite. See
[Starting fresh with SQLite](docs/src/content/docs/operations/scan-queue-retry-policy.md#starting-fresh-with-sqlite).
PostgreSQL deployments use database receipts
and require migration V9.

The tools support crawling, status checks, findings, snapshots and reports,
including complete report readback. For migration from older tool settings, use
[Migrating older clients](https://danieltse.org/mcp-zap-server/getting-started/tool-migration/).

## Safe First Test

Use the bundled demo workflow in [Self-Serve First Run](docs/getting-started/SELF_SERVE_FIRST_RUN.md)
after tool discovery succeeds. For Compose targets, use the container URL
reachable by ZAP, not the host browser preview. Do not run active scans without
the user's explicit authorization for the target and scan scope. A failed
scan or report retrieval is not a clean security result.

## Important Safety Notes

- Only scan systems you own or are explicitly authorized to test.
- Keep the default loopback binding unless you are deliberately deploying behind trusted network controls.
- Keep `MCP_SECURITY_MODE=api-key` or `jwt`; use `none` only for isolated local development.
- The optional [Claude Desktop MCPB](https://github.com/dtkmn/mcp-zap-server/blob/v0.17.1/packaging/claude-desktop/SETUP.md)
  adapts that client's local stdio connection to the scanner's authenticated
  Streamable HTTP endpoint. It is not an OAuth connector; the scanner itself
  remains an HTTP server.

More documentation:

- [Full documentation](https://danieltse.org/mcp-zap-server/)
- [Quick Start Security](QUICK_START_SECURITY.md)
- [Production Readiness Checklist](docs/src/content/docs/operations/production-checklist.md)
