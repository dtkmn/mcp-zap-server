# Quick Start Security Guide

Use this guide with [Self-Serve First Run](docs/getting-started/SELF_SERVE_FIRST_RUN.md)
to review who can access MCP, what ZAP can reach and where the stack stores
credentials and results.

## Fastest Local Path

For v0.20.0, use a matching checkout and image once the image is available.
For a source build, run `./dev.sh` in a separate checkout. The startup helper
checks container health and authenticated MCP access. For a status-only
check, ask the client to call `zap_passive_scan_status` and stop there.

**Upgrading from v0.19.0?** Read the [upgrade guide](docs/releases/RELEASE_NOTES_0.20.0.md)
before replacing the server. Save the final status of legacy direct operations
on the old server. PostgreSQL 16+ is required. A fresh database cannot look
up old jobs. SQLite data is not imported automatically.

## Local Security Reality

The v0.20.0 Compose stack uses API-key authentication. By default it publishes
only MCP at `http://127.0.0.1:7456/mcp`. Optional demos publish their own
loopback ports when started. PostgreSQL and ZAP have no published ports.
Only MCP should connect to ZAP's API on the private `zap-control` network.
Keep other containers off that network and restrict Docker administration
to trusted users.

The standalone application blocks localhost and private targets by default.
Local Compose enables both for the bundled demos. Review `ZAP_ALLOW_LOCALHOST`
and `ZAP_ALLOW_PRIVATE_NETWORKS` before shared use. Link-local targets remain
blocked with URL validation enabled.

- Protect the private `.env`, database passwords, signing material, tokens
  and client settings. Never share a resolved Compose configuration.
- Keep loopback binding unless you deliberately expose the stack behind
  trusted network controls. Authentication alone does not provide HTTPS.
- Only scan systems you own or are explicitly authorized to test. Enforce
  outbound network restrictions separately from MCP URL validation.
- MCP API keys or JWTs authenticate the client to this server. Optional target
  login credentials authenticate ZAP to a website. Keep those credentials
  server-side and out of MCP prompts and client settings.

## Quick-Start Permissions

The packaged local client uses the `*` grant for scan tools. This includes
crawling, active scanning, target authentication, API imports, findings,
history and reports. Limit each action to the authorized target and scope.
Target URL and network restrictions remain separate controls.

Fresh personal v0.20.0 bootstrap also designates the local client as an operator
with the explicit `zap:scan:queue:reconcile` scope. Use it only after verifying
that the original execution has stopped. [Operator reconciliation](docs/src/content/docs/operations/scan-queue-retry-policy.md#operator-reconciliation)
can release a held queue slot. It does not stop a running job.
Bootstrap preserves existing `.env` files, keys and custom client grants.
Operators can configure explicit per-client scopes for restricted or shared
deployments. Follow
[Quick-Start Permissions](docs/src/content/docs/getting-started/tool-scope-authorization.md#quick-start-permissions)
for the default and optional restrictions. A denied operation does not
authorize widening that client's grants or disabling enforcement.

Review [tool permissions](docs/src/content/docs/getting-started/tool-migration.md#review-permissions-before-switching)
before updating clients. The unified status and stop tools cover both crawls
and active scans. If a tool policy previously allowed only crawl stops,
allowing `zap_operation_stop` also permits the caller to stop their own
active scans. Withhold that grant if the distinction matters.

## Preserve identities and reports

- Keep the installation's database, signing key and client-to-workspace
  mappings together. For multiple MCP replicas, use the same signing value
  on each one. Follow [Operation ID signing](docs/src/content/docs/operations/scan-queue-retry-policy.md#operation-id-signing)
  before changing a JWT secret or moving a deployment.
- Bundled Compose provisions the database roles and the matching companion.
  For a separately managed database, follow the [writer and reader setup](docs/src/content/docs/operations/scan-queue-retry-policy.md#companion-progress-observations).
  Never give the companion the MCP runtime or migration credentials.
- Protect database backups, ZAP home and the report workspace. Fresh
  PostgreSQL schemas default to [saving per-operation active reports](docs/src/content/docs/scanning/findings-and-reports.md#automatic-postgresql-reports)
  for seven days. File reports and backups need separate retention controls.

## Client Setup

Use the [MCP client guide](docs/src/content/docs/getting-started/mcp-client-authentication.md)
for Codex, Cursor, supported headers, and connection troubleshooting. API-key
mode uses `X-API-Key`. `Authorization: Bearer` requires an issued JWT access token.
For websites requiring login, use
[Form-Login Target Authentication](docs/src/content/docs/getting-started/form-login-target-authentication.md).

## Manual MCP Check

Use the doctor's connection checks from the first-run guide. For raw HTTP
diagnostics, follow the [manual MCP session example](docs/src/content/docs/getting-started/mcp-client-authentication.md#test-the-endpoint-manually).
A bare GET to `/mcp` cannot verify protocol initialization or tool calls.

## JWT Quick Check

Use JWT when the deployment manages issuance, expiry, refresh, and revocation.
Follow [JWT Quick Start](docs/src/content/docs/getting-started/jwt-quick-start.md)
and the [JWT Authentication guide](docs/src/content/docs/security-modes/jwt-authentication.md).
The startup helpers' doctor verifies the API-key path. Check JWT issuance
and bearer-token access separately. After upgrading every replica to
v0.20.0, exchange your API key once at `/auth/token` if you use refresh.
Earlier refresh tokens return HTTP 401.

## Recommended Local Settings

| Environment | Required review |
| --- | --- |
| Isolated local lab | Keep API-key authentication and loopback binding. Allow private targets only within the authorized test scope. |
| Shared or cloud deployment | Keep authentication enabled, protect ingress with TLS and network controls, restrict target egress and `ZAP_URL_WHITELIST`, and review workspace access and scan isolation. |

Keep authentication enabled. For shared deployments, review the
[Production Readiness Checklist](docs/src/content/docs/operations/production-checklist.md).
Use separate installations for mutually untrusted clients. They would
otherwise share a ZAP session, including the live findings for a target.

## Apply Configuration Changes

For the published-image stack, recreate the MCP service after changing its
authentication settings:

```bash
docker compose up -d --no-build --force-recreate mcp-server
```

Use the same Compose files that started the stack. Source development uses
`docker-compose.dev.yml`. Follow the
[MCP authentication configuration guide](docs/src/content/docs/getting-started/authentication-quick-start.md#choose-a-mode)
for that command and client credential updates. A container restart alone does
not reload its environment.

## Common Mistakes

For authentication, session, or target-host failures, use the
[client troubleshooting guide](docs/src/content/docs/getting-started/mcp-client-authentication.md#troubleshooting).
For container startup or workspace failures, use the
[first-run recovery guide](docs/getting-started/SELF_SERVE_FIRST_RUN.md).
Do not disable authentication or broaden target access merely to suppress an error.

## Read Next

- [Security Modes](docs/src/content/docs/security-modes/index.md)
- [Production Readiness Checklist](docs/src/content/docs/operations/production-checklist.md)
- [Security Policy](SECURITY.md)
