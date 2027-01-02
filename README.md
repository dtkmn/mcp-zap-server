<p align="center">
  <picture>
    <source media="(prefers-reduced-motion: no-preference)" srcset="images/brand.svg">
    <img src="images/brand.png" alt="MCP ZAP Server logo" width="112" height="112">
  </picture>
</p>

<h1 align="center">MCP ZAP Server</h1>

<p align="center">
  Use your AI client to crawl a site, scan it with ZAP and read the findings and reports on your own infrastructure.
</p>

<p align="center">
  <img src="https://img.shields.io/github/stars/dtkmn/mcp-zap-server?style=social" alt="GitHub stars">
  <img src="https://img.shields.io/github/forks/dtkmn/mcp-zap-server?style=social" alt="GitHub forks">
  <img src="https://img.shields.io/github/v/tag/dtkmn/mcp-zap-server" alt="GitHub tag">
  <img src="https://img.shields.io/github/license/dtkmn/mcp-zap-server" alt="GitHub license">
</p>

> **Note** This project is not affiliated with or endorsed by the ZAP project. It is an independent implementation.

`mcp-zap-server` exposes ZAP through MCP over streamable HTTP so agentic tools can run operator-controlled security workflows without brittle glue scripts or unsafe scanner access.

## Choose your installation

**v0.20.0 with Docker Compose.** Use the [quick start](#quick-start) once
`v0.20.0` appears in [GitHub Releases](https://github.com/dtkmn/mcp-zap-server/releases)
and the [Docker Hub image](https://hub.docker.com/r/dtkmn/mcp-zap-server/tags)
is available for your platform. Match the checkout, image and client package.
Compose includes PostgreSQL, one MCP server and one ZAP with its companion.

**If the release or image is unavailable**, follow the
[tagged v0.19.0 instructions](https://github.com/dtkmn/mcp-zap-server/blob/v0.19.0/README.md)
or [build v0.20.0 from source](./docs/getting-started/SELF_SERVE_FIRST_RUN.md#source-development).
For a source build, run `./dev.sh` in a separate checkout with Docker running.
Keep any existing installation's settings, keys and volumes together.

[Latest release and downloads](https://github.com/dtkmn/mcp-zap-server/releases/latest) · [Documentation](https://danieltse.org/mcp-zap-server/)

> **[v0.20.0 advance notice](https://github.com/dtkmn/mcp-zap-server/discussions/455)**
>
> Direct Operation IDs issued before v0.18.0 will stop working when you upgrade
> to v0.20.0 or later. Finish or stop any remaining direct operations and save
> any final status you need before upgrading.
>
> **Client migration for v0.20.0** — Use `zap_operation_status` and
> `zap_operation_stop` with the original queued ID. Keep the PostgreSQL job
> and signing key. [Update clients and review tool permissions](./docs/src/content/docs/getting-started/tool-migration.md#status-and-stop-in-v0200)
> before switching.
>
> **Report storage in v0.20.0** — Fresh installations automatically save
> eligible active-scan JSON in PostgreSQL for seven days, up to 1 GiB total.
> Upgrades start with saving off. [Review the storage settings](./docs/src/content/docs/scanning/findings-and-reports.md#automatic-postgresql-reports)
> before starting the new server.
>
> **HTTP crawls in v0.20.0** — The default rises from 10 to 1,000 children
> per node in ZAP's Sites tree. Depth stays at 10. This can increase traffic
> to the target. [Review the crawl limits](./docs/src/content/docs/scanning/scan-execution-modes.md#http-crawl-limits)
> before upgrading.

**Upgrading to v0.20.0?** Read the
[release and upgrade guide](./docs/releases/RELEASE_NOTES_0.20.0.md) before
replacing the server. PostgreSQL 16+ is required even for one MCP server.
Finish outstanding work and stop old workers before migrating. Keep the
original PostgreSQL data, credentials, signing key and file mounts for an
in-place upgrade through V21. New queued jobs require a matching companion
and a working PostgreSQL writer. For SQLite or in-memory queues, save the
results you need first and start a separate installation. There is no automatic import.

The unsigned [Apple Silicon preview](./docs/getting-started/MACOS_PACKAGE.md)
and its [private ChatGPT tunnel](./docs/getting-started/CHATGPT_LOCAL_TUNNEL.md)
apply to the native v0.19.0 package only.

Watch the demo: [browser demo](https://danieltse.org/mcp-zap-server/demo.html) or [YouTube](https://www.youtube.com/watch?v=9_9VqsL0lNw)

<a href="https://www.youtube.com/watch?v=9_9VqsL0lNw" target="_blank" rel="noopener noreferrer">
  <img src="https://img.youtube.com/vi/9_9VqsL0lNw/hqdefault.jpg" alt="MCP ZAP Server demo video thumbnail" width="480">
</a>

## Quick Start

Prerequisites:

- Docker 20.10+
- Docker Compose v2 or newer (`docker compose`) with `--wait` and `--wait-timeout` support
- Git, Bash, OpenSSL and curl for manual setup
- An MCP client that supports Streamable HTTP and custom headers

The following setup paths use published releases. Use `./dev.sh` for a source build.

| Client | Setup |
| --- | --- |
| Codex | [Install MCP ZAP Connect and ask Codex to verify the connection](./docs/getting-started/SELF_SERVE_FIRST_RUN.md#guided-setup-in-codex) |
| Claude Code | [Install the plugin in a local session or from GitHub](./plugins/mcp-zap-connect/README.md#claude-code-local-preview) |
| Cursor Desktop | [Import from GitHub or use the local plugin in Agent chat](./docs/getting-started/SELF_SERVE_FIRST_RUN.md#guided-setup-in-cursor) |
| Antigravity | [Install MCP ZAP Connect in Antigravity and verify status](./docs/getting-started/SELF_SERVE_FIRST_RUN.md#guided-setup-in-antigravity) |
| Claude Desktop on macOS | [Verify the bundle and setup guide against their checksums](./packaging/claude-desktop/SETUP.md) |
| Other Streamable HTTP clients | Follow the manual Compose steps below |

### Manual Docker Compose setup

For a **fresh installation** after the v0.20.0 release and image are available,
choose an unused directory. Keep the same directory and private `.env` on restart.

```bash
git clone --branch v0.20.0 --single-branch https://github.com/dtkmn/mcp-zap-server.git "$HOME/mcp-zap-local" &&
  cd "$HOME/mcp-zap-local" &&
  ./bin/bootstrap-local.sh --start
```

Bootstrap generates API keys, a signing key and database passwords in a
private `.env`. It prepares the database and companion, then verifies
authenticated MCP access. Fresh personal installations also grant permission
to reconcile a held job after confirming the original scan has stopped.
Existing grants are preserved. Review
[quick-start permissions](./docs/src/content/docs/getting-started/tool-scope-authorization.md#quick-start-permissions)
before sharing access.

Use [Self-Serve First Run](./docs/getting-started/SELF_SERVE_FIRST_RUN.md) for
version selection, configuration, stopping/restarting, startup timeouts,
and recovery. For source builds, use the
[contributor setup](./CONTRIBUTING.md#local-stack).

Connect your MCP client:

- MCP endpoint for host-side clients: `http://localhost:7456/mcp`
- Authentication: send `MCP_API_KEY` from `.env` in the `X-API-Key` header
- [MCP client setup and authentication](./docs/src/content/docs/getting-started/mcp-client-authentication.md)

Verify the connection through your client with `zap_passive_scan_status`.
The v0.20.0 installer leaves both demo applications off by default.

If Juice Shop is stopped or missing, run `docker compose up -d juice-shop`
from your installation directory before the example below.
See [optional demo applications](./docs/getting-started/SELF_SERVE_FIRST_RUN.md#optional-demo-applications)
for Petstore and how to stop the demos.

After connecting, try this first prompt:

```text
Crawl http://juice-shop:3000 with ZAP. Wait for the crawl
and passive analysis to finish, show a findings summary, generate an HTML
report, and read it back through MCP. Do not run an active scan.
```

Expect a completed crawl, a findings summary, and a report the client can
read. Use the container URL `http://juice-shop:3000` for this scan; the host
preview `http://localhost:3001` is for your browser. Finding counts vary;
a connection or scan error is not a clean result.

The default stack binds published ports to loopback. Review
[Quick Start Security](./QUICK_START_SECURITY.md) before changing access or
scan-target settings. [Agent install notes](./llms-install.md) cover setup
permissions and standalone OCI use.

## Discovery Metadata

The [MCP Registry](https://registry.modelcontextprotocol.io/v0.1/servers/io.github.dtkmn%2Fmcp-zap-server/versions/latest)
publishes separately from GitHub and the container registries. Check that the
listed version matches the image you deploy. The [registry manifest](./.mcp/server.json)
in this checkout targets v0.20.0. Use it only after the corresponding images are available.

For standalone OCI installations, follow the [agent install guide](./llms-install.md).
Prepare the PostgreSQL schema through V21, preserve the Operation ID signing
key and give the matching companion a dedicated
[observation writer](./docs/src/content/docs/operations/scan-queue-retry-policy.md#companion-progress-observations)
in the same database and schema as MCP. Only MCP should reach managed ZAP.

## What You Get

The following capabilities apply to v0.20.0.

- **Scan tools** for crawling, active and passive scanning, API imports, findings, reports and scan history.
- **Scan controls** for inspecting policies, setting up authentication and tracking or stopping queued scans.
- **Authentication**: API key mode by default, optional JWT mode with refresh and revocation support.
- **Runtime policy bundles**: configured dry-run and enforcement modes for MCP tool calls.
- **Scan queue and history**: PostgreSQL stores queued jobs, launch receipts and report history for one MCP server or multiple replicas.
- **Extension contracts**: experimental policy, protection, evidence metadata, and extension metadata APIs with sample extension packaging.
- **Operational guardrails**: request body limits, rate limits, workspace quotas, tool-scope authorization, structured logs, metrics, and audit events.
- **Deployment paths**: local Docker Compose, published JVM container images, and Helm charts for Kubernetes.

See the [Client Spider guide](./docs/src/content/docs/scanning/client-spider.md) for browser setup, authenticated crawling and reports.

## Release and upgrade guides

See [Upgrading to v0.20.0](./docs/releases/RELEASE_NOTES_0.20.0.md) for database,
configuration and CI changes. The [release archive](./docs/releases/README.md)
covers earlier versions. See the [changelog](./CHANGELOG.md) for individual
changes and [Migrating older clients](./docs/src/content/docs/getting-started/tool-migration.md)
for replaced tools.

## Security Defaults

The local Compose stack binds its published ports to loopback. This limits
inbound connections. **Local bootstrap enables localhost and private-network
targets** for the bundled demos. The standalone application defaults both
permissions to off. Link-local targets remain blocked with URL validation
enabled. Review [Quick Start Security](./QUICK_START_SECURITY.md) before
using a shared network.

- API-key authentication is the default. Reserve `none` for explicit local development or testing.
- The Java 25 JVM image uses a digest-pinned distroless runtime with no shell or
  package manager; debug it through logs, metrics, and external diagnostic
  containers rather than installing tools into the application container.
- Target authentication is optional and profiles default to an empty list. When enabled, the server binds an exact server-side credential reference and login settings to one approved origin; callers provide only `profileId` and `targetUrl`.
- Public auth exchange endpoints are rate-limited.
- MCP request bodies have a hard early size cap.

For Kubernetes 1.36+ with Helm 4.3.3+, follow the
[v0.20.0 chart guide](./helm/mcp-zap-server/README.md) for network policy,
credentials, storage and MCP autoscaling. ZAP stays at one replica.
The [EC2 example](./examples/aws-ec2/) and
[EKS infrastructure starter](./examples/aws-eks/) describe their own
prerequisites. Use release-specific [EC2 instructions](./docs/operator/runbooks/AWS_EC2_COMPOSE_GUIDE.md)
only with the versions they name.

Production and shared deployments should review:

- [Security Modes](https://danieltse.org/mcp-zap-server/security-modes/)
- [JWT Authentication](https://danieltse.org/mcp-zap-server/security-modes/jwt-authentication/)
- [Optional Target Form-Login](https://danieltse.org/mcp-zap-server/getting-started/form-login-target-authentication/)
- [Authenticated Scanning Reference](https://danieltse.org/mcp-zap-server/scanning/authenticated-scanning-best-practices/)
- [Abuse Protection](https://danieltse.org/mcp-zap-server/operations/abuse-protection/)
- [Production Readiness Checklist](https://danieltse.org/mcp-zap-server/operations/production-checklist/)
- [Security Policy](./SECURITY.md)

## Architecture

```mermaid
flowchart LR
  Client["Your MCP Client"] -->|"MCP over Streamable HTTP"| MCP["MCP ZAP Server"]
  MCP -->|"ZAP API"| ZAP["ZAP"]
  ZAP -->|"scan"| Target["Authorized target app"]
  MCP -->|"jobs, history and saved reports"| DB["PostgreSQL"]
  ZAP -->|"companion observations and active-scan reports"| DB
```

For multiple replicas, review how the workers share PostgreSQL, claim jobs
and route MCP sessions.

- [Queue Coordinator and Worker Claims](https://danieltse.org/mcp-zap-server/operations/queue-coordinator-leader-election/)
- [Multi-Replica Deployment Requirements](https://danieltse.org/mcp-zap-server/operations/local-ha-compose/)
- [Scan History Ledger](https://danieltse.org/mcp-zap-server/operations/scan-history-ledger/)
- [Helm Deployment](./helm/mcp-zap-server/README.md)

### Extension Model

The extension API exposes selected contracts for policy, protection, evidence
and metadata integrations:

- `mcp-zap-extension-api` packages selected policy, protection, evidence, and
  metadata contracts without gateway runtime internals.
- [How extensions work](./docs/extensions/README.md) explains the core versus
  extension boundary.
- [Build your own extension](./docs/extensions/BUILD_YOUR_OWN_EXTENSION.md)
  shows the target standalone repository shape.
- [Extension API release policy](./docs/extensions/EXTENSION_API_RELEASE_POLICY.md)
  explains publication stages and compatibility gates.
- [Standalone sample extension](./examples/extensions/standalone-policy-metadata-extension/README.md)
  shows how a separate project depends on the API artifact.

Extensions do not add runtime multi-engine support. Additional scanner engines
require their own adapters and explicit capability boundaries.

## Documentation Map

The guides cover the current source unless a specific release is named. For older deployments, select the matching
[release notes and documentation](./docs/releases/README.md).

Start here:

- [Full documentation](https://danieltse.org/mcp-zap-server/)
- [Self-Serve First Run](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/)
- [OSS Extension Model](./docs/extensions/README.md)
- [MCP Access Authentication](https://danieltse.org/mcp-zap-server/getting-started/authentication-quick-start/)
- [MCP Client Authentication](https://danieltse.org/mcp-zap-server/getting-started/mcp-client-authentication/)
- [Optional Target Form-Login](https://danieltse.org/mcp-zap-server/getting-started/form-login-target-authentication/)
- [Scan tools](https://danieltse.org/mcp-zap-server/getting-started/tool-surfaces/)
- [Migrating older clients](https://danieltse.org/mcp-zap-server/getting-started/tool-migration/)

Scanning:

- [MCP Client Scan To Evidence](https://danieltse.org/mcp-zap-server/scanning/mcp-client-scan-to-evidence/)
- [Scan Execution](https://danieltse.org/mcp-zap-server/scanning/scan-execution-modes/)
- [API Schema Imports](https://danieltse.org/mcp-zap-server/scanning/api-schema-imports/)
- [AJAX Spider](https://danieltse.org/mcp-zap-server/scanning/ajax-spider/)
- [Client Spider](https://danieltse.org/mcp-zap-server/scanning/client-spider/)
- [Migrating from AJAX Spider to Client Spider](https://danieltse.org/mcp-zap-server/scanning/ajax-to-client-spider-migration/)
- [Findings and Reports](https://danieltse.org/mcp-zap-server/scanning/findings-and-reports/)

Operations:

- [Runtime Policy Bundles](https://danieltse.org/mcp-zap-server/operations/runtime-policy-bundles/)
- [Observability](https://danieltse.org/mcp-zap-server/operations/observability/)
- [Production Checklist](https://danieltse.org/mcp-zap-server/operations/production-checklist/)
- [Release Evidence Handoff](https://danieltse.org/mcp-zap-server/operations/release-evidence-handoff-runbook/)

## Open Source Core And Extension Model

`mcp-zap-server` is the Apache-2.0-licensed open-source core. It is intended to be useful on its own for self-hosted MCP and ZAP workflows.

Private or enterprise capabilities may be built as separate extensions around this core. Those extensions are not required to run the OSS project, and enterprise implementation code is not shipped in this repository.

The boundary is intentional:

- this repository remains the public OSS distribution
- extension points should be documented and kept stable where practical
- private extensions must not weaken the security, licensing, or usability of the OSS core
- security scanning and open-source program entitlements for this repository apply only to this public project

## Contributing And Support

- [Contributing](./CONTRIBUTING.md)
- [Security Policy](./SECURITY.md)
- [Discussions](https://github.com/dtkmn/mcp-zap-server/discussions)
- [Demo video](https://danieltse.org/mcp-zap-server/demo.html)

If this project saves you time or becomes part of your security workflow, you can [sponsor the maintainer](https://github.com/sponsors/dtkmn) to support ongoing maintenance.

## License

Apache License 2.0. Copyright 2025-2026 Daniel Tse. See [LICENSE](./LICENSE).
