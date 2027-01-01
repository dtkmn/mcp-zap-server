# Self-Serve First Run

Start a local scanner, connect your AI client and retrieve a complete HTML
report from a bundled demo target. Follow the three steps below for manual
Docker setup.

**Choose one installation path.** The tagged example below installs v0.19.0.
To try v0.20.0 before its release, use [Source development](#source-development)
in a separate checkout. Run `./dev.sh` with Docker running. It builds the
application locally and prepares a private PostgreSQL database. Keep the
released client, server and settings together on any existing installation.

You need Docker 20.10 or newer with its engine running, Docker Compose with
`--wait` and `--wait-timeout` support, Bash, Git, OpenSSL, curl and an MCP
client supporting Streamable HTTP with custom headers.

For agent-assisted setup, use [MCP ZAP Connect](https://danieltse.org/mcp-zap-server/getting-started/agent-guided-setup/)
or the [Claude Desktop connector](https://github.com/dtkmn/mcp-zap-server/blob/main/packaging/claude-desktop/SETUP.md)
matching your scanner release. Return to step 3 after the client connects.

<a id="1-bootstrap-local-settings"></a>
<a id="2-start-the-stack"></a>

## 1. Start The Local Stack

Use the same version for the Git checkout and the
[Docker Hub image](https://hub.docker.com/r/dtkmn/mcp-zap-server/tags).
The commands below install `v0.19.0`. For other versions, use the instructions
in the corresponding [release](https://github.com/dtkmn/mcp-zap-server/releases).
For development, [build from source](#source-development).

Choose an unused directory such as `~/mcp-zap-local` for a fresh installation.
Keep your development checkout separate. For an existing scanner, use
[Stop And Restart](#stop-and-restart) from its original directory.

**Keep each installation's Docker data separate.** The published `v0.19.0`
bootstrap uses the directory name by default, so two folders named
`mcp-zap-server` can share a project and SQLite volume. When bootstrap saves a
unique `COMPOSE_PROJECT_NAME` in `.env`, keep it across restarts and upgrades.
Leave existing project names and volumes unchanged. Never copy another
installation's `.env` or reuse its volume for a fresh install. MCP needs
host port `7456`. Juice Shop and Petstore use `3001` and `3002` respectively
when running. The published `v0.19.0` installer starts both demos.

```bash
git clone --branch v0.19.0 --single-branch https://github.com/dtkmn/mcp-zap-server.git "$HOME/mcp-zap-local" &&
  cd "$HOME/mcp-zap-local" &&
  ./bin/bootstrap-local.sh --start
```

When `.env` is absent, bootstrap creates private settings, separate MCP and ZAP
API keys and an Operation ID signing key. It preserves existing keys and
workspace data, downloads missing images, waits for MCP and ZAP
health, and verifies the authenticated MCP connection. The doctor reads ZAP’s
passive status through MCP. In v0.19.0, ZAP’s API port stays inside Compose.
Fresh local settings allow
localhost and private-network targets for the demos. Review those permissions
before sharing the scanner. Continue after the doctor reports ready.

The packaged local client uses the `*` grant for scan tools,
including active testing, authentication setup and API imports. The first-report
workflow below requests only an HTTP crawl, passive analysis and a report.
Fresh personal setup also lets you release a `TRACKING_LOST` job through
your client after you verify the original scan has stopped.
Existing custom client grants are preserved. See
[Quick-Start Permissions](https://danieltse.org/mcp-zap-server/getting-started/tool-scope-authorization/#quick-start-permissions)
for the default and optional per-client restrictions. Tool access does not
replace authorization to scan a target. Crawling also sends traffic.

The tagged v0.19.0 checkout uses `dtkmn/mcp-zap-server:v0.19.0`. The v0.20.0
installer selects `dtkmn/mcp-zap-server:v0.20.0` for both bootstrap and MCP.
Only use `--start` when that release is available. If the configured release
is missing, setup stops before creating a new `.env` or starting PostgreSQL.
Keep `IMAGE_TAG` aligned with the checkout and `.env` out of version control.

**Docker Hub rate limits and download timeouts.** Bootstrap uses Docker Hub
by default. If a Docker Hub image download returns HTTP 429 or times out,
check `./bin/bootstrap-local.sh --help` in the same checkout. If it lists
`--ghcr`, you can use GitHub Container Registry (GHCR) for this run.

```bash
./bin/bootstrap-local.sh --start --ghcr
```

This selects GHCR for both MCP and ZAP, keeps the MCP release tag and ZAP
digest, and saves no registry change in `.env`. Demo images still come from
Docker Hub. The published `v0.19.0` installer lacks `--ghcr`. With that
version, wait for Docker Hub to recover and rerun `./bin/bootstrap-local.sh --start`.

<a id="4-connect-a-client"></a>

## 2. Connect Your MCP Client

Use the [MCP Client Setup guide](https://danieltse.org/mcp-zap-server/getting-started/mcp-client-authentication/)
for Codex, Cursor, Claude Code, Antigravity, and other clients. Preserve any existing client connections.
The local connection uses:

- endpoint: `http://localhost:7456/mcp`
- transport: Streamable HTTP
- header: `X-API-Key` with the `MCP_API_KEY` value from your private `.env`

Ask your client:

```text
List the available ZAP tools and explain how to crawl the demo site and get a report.
```

It should discover tools including `zap_crawl_start`, `zap_passive_scan_wait`,
`zap_findings_summary`, and `zap_report_generate`. Resolve connection or
authentication errors before starting a scan. Client setup is separate from
server startup; no browser chat UI is bundled.

<a id="6-use-the-guided-happy-path"></a>

## 3. Generate Your First Report

This example needs Juice Shop. If it is not already running, see
[Optional Demo Applications](#optional-demo-applications) first.

Check scanner readiness before each new workflow using the procedure for your
installation. **Source builds started with `dev.sh`:** follow
[Source Development](#source-development), then return here. Other customized
deployments require their own verification procedure.

**Standard released-image Docker setup:** if you use MCP ZAP Connect, invoke its
[scan skill](https://danieltse.org/mcp-zap-server/getting-started/agent-guided-setup/#check-readiness-before-a-crawl-or-scan)
first. The plugin cannot intercept direct MCP calls. Without that skill, run
this from your selected scanner checkout:

```bash
./bin/scanner-readiness.sh
```

For that standard setup, continue only when it reports `READY`. After your
installation's readiness checks pass, ask your connected client:

```text
Verify this connection with zap_passive_scan_status once before starting. If recovery is needed, explain
the required action and wait for my approval. Preserve all client settings.
Run only an HTTP crawl against http://juice-shop:3000.
Follow the server's Next Actions and poll until the crawl is complete.
Wait for passive analysis to finish, summarize findings for this target,
generate an HTML report scoped to that target, and read the complete report
through MCP, including every chunk if needed.
Do not start an active scan.
```

Expect a completed crawl, drained passive analysis, a target-scoped findings
summary, and the complete HTML report returned through MCP. If the report is
truncated, read its chunks until the end; a preview alone is not complete
readback. Finding counts vary; completed operations and report readback
demonstrate a working setup.

Use container URLs for scans: `http://juice-shop:3000` or
`http://petstore:8080`. The host ports `http://localhost:3001` and
`http://localhost:3002` are browser previews; ZAP cannot use them to reach these
demo containers.

For optional active scanning and report handoff, follow the [Scan-To-Evidence
Guide](https://danieltse.org/mcp-zap-server/scanning/mcp-client-scan-to-evidence/).

## Optional Demo Applications

Run `docker compose config --profiles` from your installation directory.
If it lists `demos`, only MCP and ZAP start by default. You can verify
the connection without downloading either app.

Start just one app with `docker compose up -d juice-shop` or
`docker compose up -d petstore`. This command starts both apps.

```bash
docker compose --profile demos up -d juice-shop petstore
```

Stop both demos independently of the scanner with
`docker compose --profile demos stop juice-shop petstore`. When demos
are optional, restarting the scanner leaves stopped demos off.
Leave `COMPOSE_PROFILES` unset
for plugin-managed installations.

## Stop And Restart

For the standard released-image setup, run this from the repository directory.
Source builds use the [development restart procedure](#source-development) below.


```bash
docker compose --project-directory "$PWD" --env-file "$PWD/.env" -f "$PWD/docker-compose.yml" stop
./bin/bootstrap-local.sh --start
```

Restarting reuses settings, keys and downloaded images. Compose disables ZAP
startup update checks and uses the add-ons in the image and saved profile.
Restarting keeps any newer add-ons already in `zap-home`. If you use a custom
image, include the add-ons your workflows need.

Keep the original `COMPOSE_PROJECT_NAME`, `LOCAL_ZAP_WORKPLACE_FOLDER` and
database volume. On v0.19.0, preserve any custom `MCP_DATA_VOLUME` and follow
the [v0.19.0 upgrade guide](https://danieltse.org/mcp-zap-server/releases/0.19.0/).
The v0.20.0 stack uses `POSTGRES_DATA_VOLUME` and requires PostgreSQL even for
a single server. Review [Moving to PostgreSQL](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#moving-to-postgresql)
before upgrading. A fresh database cannot resolve Operation IDs from another
store. There is no automatic import from SQLite or an in-memory queue.

Never use `--force` to recover an installation. On v0.19.0 it can replace
credentials and storage settings. The v0.20.0 installer refuses to replace
an existing `.env`. Use `--workspace` only for a new installation.

### Upgrading the ZAP engine

Finish outstanding jobs and stop the stack before copying the ZAP profile
(`zap-home` under `LOCAL_ZAP_WORKPLACE_FOLDER`). Save the current ZAP image
digest alongside that backup. If you run a CI gate, also keep the matching
findings baseline.

To adopt the pinned ZAP 2.17.1 build, copy the entire `ZAP_IMAGE` line from
this release’s `.env.example` into your existing `.env`, replacing any previous
`ZAP_IMAGE` line. Keep the digest because the version tag can change.
Run `./bin/bootstrap-local.sh --start`. The doctor
checks the new engine through MCP. To roll back, stop the stack, restore the
saved profile, set `ZAP_IMAGE=zaproxy/zap-stable@sha256:<saved-digest>`
using the saved 64-character digest, and start the stack again.

## Readiness And Recovery After Environment Changes

Users can stop Docker, change its selected context or remove containers at any
time. Check current readiness before each new crawl or scan; a previous
installation, container restart policy or successful status response does not
establish readiness now.

For the standard released-image Docker setup, `./bin/scanner-readiness.sh` is
read-only. It checks the local Docker endpoint, Compose ownership, private
settings, scanner state and authenticated readiness
without calling a scan tool. It does not start Docker, recreate containers,
change client settings or rotate keys. Its `READY` result establishes server
readiness. One successful `zap_passive_scan_status` through the intended client
then confirms that client's loaded connection. For a source build, use
[Source Development](#source-development) after environment changes; the release
helper does not recognize the development image and override. For other custom
deployments, use their existing verification and recovery instructions.

The recovery actions below apply to the standard released-image setup.

| Blocker | Recovery |
| --- | --- |
| Docker is stopped | Open your existing Docker application and wait for its engine. An agent can offer to open it after your approval; your login-startup preferences stay unchanged. |
| This installation's containers are stopped or missing, and its settings remain intact | After checking ownership and conflicts, approve `./bin/bootstrap-local.sh --start` from the same checkout. It preserves keys and reports and may obtain missing published images. |
| Private settings are missing | Treat this as setup requiring separate approval. Do not generate new credentials merely to reconnect an existing client. |
| Another Docker context, installation or application owns the endpoint or ports | Resolve the reported conflict before continuing. Do not stop unrelated resources or switch contexts as a shortcut. |
| Credentials or the client connection differ | Diagnose the selected installation and alias. Approve any specific credential repair separately; leave other clients and permissions unchanged. |
| The scanner is customized or unhealthy | Follow its existing startup instructions or diagnose the reported failure before retrying. |

After an approved repair, run readiness again, reconnect the selected client if
needed, and make one native status call. Continue only the original target and
workflow. A pure status-only request goes directly to that client's status tool;
it does not authorize setup or recovery.

If a connection fails while a crawl or scan is starting, do not automatically
repeat the start call: the server may already have accepted it. Check current
state and establish what happened before starting anything again.

<a id="3-run-the-doctor"></a>
<a id="7-if-it-breaks"></a>

## Troubleshooting

Failed startup returns a failure and retains any containers it started. Check
`docker compose ps`, then run the doctor if needed:

```bash
./bin/self-serve-doctor.sh
```

The doctor checks container availability, API-key access, rejection without
authentication, MCP initialization, tool discovery, and a harmless tool
call. Inspect `docker compose logs mcp-server` or `docker compose logs zap`
privately if it reports a failure. For a standard released-image installation,
fix the reported problem and rerun `--start`. For a source build, follow
[Source Development](#source-development) to keep its development override.

For the standard released-image setup, the container health wait defaults to
300 seconds. For slower startup on that path, use
`./bin/bootstrap-local.sh --start --wait-timeout 600`; the allowed range is
1–900 seconds. Source builds use `dev.sh`, whose health wait is 300 seconds.
Image downloads and the doctor's bounded requests take additional time.

For a manually configured workspace, use a literal absolute path or
`./zap-workplace` in `.env`; Compose does not execute shell expressions there.
Ensure the directories are writable by the container users. When reporting a
problem, include the failing step and client version, and remove credentials
from any shared diagnostics.

<a id="5-decide-whether-the-target-needs-login"></a>

## Targets Requiring Login

The bundled demos do not require a target-auth profile. For an authorized target
with a traditional username/password HTML form, follow the
[Form-Login Target Authentication guide](https://danieltse.org/mcp-zap-server/getting-started/form-login-target-authentication/).
This is separate from the API key or JWT used by your MCP client. Never put the
website password in client configuration or an MCP prompt.

## Source Development

From the root of a separate source checkout, run `./dev.sh`. It creates
missing settings and builds one local image for PostgreSQL setup and MCP.
The source build uses the development override. Follow
[Development Setup](https://github.com/dtkmn/mcp-zap-server/blob/main/CONTRIBUTING.md#local-stack)
to build your checkout instead of running the published image. `./dev.sh` builds
`mcp-zap-server:dev`, waits for health and runs the authenticated doctor.

Before each new workflow, confirm Docker is using the intended local engine and
you are in the checkout that owns the development installation. Inspect that
project with both Compose files, then run the doctor:

```bash
docker compose --project-directory "$PWD" --env-file "$PWD/.env" \
  -f "$PWD/docker-compose.yml" -f "$PWD/docker-compose.dev.yml" ps
./bin/self-serve-doctor.sh
```

The doctor defaults to the `2025-11-25` session protocol. If you configured
your source build with `spring.ai.mcp.server.protocol=MODERN`, run
`./bin/self-serve-doctor.sh --protocol-version 2026-07-28`. The doctor checks
`server/discover`, lists tools and reads passive status without a session.
For scripts that call the doctor, run `export MCP_PROTOCOL_VERSION=2026-07-28`
in the calling shell. This selects the check only. The server and your MCP
client must support the selected protocol independently.

Confirm the expected development MCP image, healthy MCP/ZAP services and
the MCP loopback binding (`127.0.0.1:7456` by default) before accepting
the doctor's endpoint checks. Resolve any
ownership, port, configuration or authentication conflict first; do not stop
another installation, switch Docker contexts or replace credentials to make a
check pass. The doctor verifies the MCP endpoint and credentials; it does not
provide the release helper's installation-ownership checks.

`scanner-readiness.sh` and the MCP ZAP Connect scan skill's automatic preflight
recognize the standard released-image Compose layout. They can report a missing
scanner or configuration conflict for a healthy development stack. Use the checks above
for a source build; do not rename its image or relax the helper's checks. If a
client runs that helper, explain that this is a source deployment and use its
verified connection rather than requesting fresh setup.

After the doctor passes, use [step 2](#2-connect-your-mcp-client) to connect the
intended client with this installation's existing key. Continue with
[step 3](#3-generate-your-first-report), which includes a native
`zap_passive_scan_status` call through that client. Shell verification alone
does not prove that the client loaded the correct connection. Stop on a failed
status call and diagnose the selected connection before requesting a crawl.

To stop and restart this source-built stack from its checkout:

```bash
docker compose --project-directory "$PWD" --env-file "$PWD/.env" \
  -f "$PWD/docker-compose.yml" -f "$PWD/docker-compose.dev.yml" stop
./dev.sh
```

The restart rebuilds the checkout and repeats health and doctor checks while
preserving `.env`, keys and workspace data. Repeat the client status check before
starting another workflow. Use this development procedure even if a doctor
failure message suggests `bootstrap-local.sh --start`: that command selects the
published image and is not a source-build restart. Do not use `--force`, remove
persistent data or repeat an uncertain scan start as a recovery shortcut.

## Client Setup And Policies

<a id="guided-setup-in-codex"></a>
<a id="guided-setup-in-local-codex"></a>
<a id="guided-setup-in-codex-and-cursor"></a>
<a id="check-the-codex-cli"></a>
<a id="install-in-codex"></a>
<a id="use-in-the-desktop-app"></a>

- **Codex:** [Check the CLI](https://danieltse.org/mcp-zap-server/getting-started/agent-guided-setup/#check-the-codex-cli),
  [install the plugin](https://danieltse.org/mcp-zap-server/getting-started/agent-guided-setup/#codex-local-installation)
  and [use it in the app](https://danieltse.org/mcp-zap-server/getting-started/agent-guided-setup/#use-in-codex).

<a id="guided-setup-in-cursor"></a>

- **Cursor:** [Import from GitHub or install the local plugin and request setup](https://danieltse.org/mcp-zap-server/getting-started/agent-guided-setup/#cursor-desktop-free).

<a id="guided-setup-in-claude-code"></a>
<a id="test-the-local-preview"></a>
<a id="load-the-local-preview"></a>
<a id="install-from-github-after-publication"></a>
<a id="install-from-github"></a>

- **Claude Code:** [Load the plugin](https://danieltse.org/mcp-zap-server/getting-started/agent-guided-setup/#claude-code-local-preview)
  or [install from a marketplace](https://danieltse.org/mcp-zap-server/getting-started/agent-guided-setup/#install-from-a-marketplace).

<a id="guided-setup-in-antigravity"></a>

- **Antigravity:** [Install MCP ZAP Connect and verify status](https://danieltse.org/mcp-zap-server/getting-started/agent-guided-setup/#antigravity-local-preview).

<a id="terms-of-service-for-mcp-zap-connect"></a>

- [MCP ZAP Connect terms of service](MCP_ZAP_CONNECT_TERMS.md).

<a id="privacy-policy-for-mcp-zap-connect"></a>
<a id="privacy-policy-for-local-scan-companion"></a>

- [MCP ZAP Connect privacy policy](MCP_ZAP_CONNECT_PRIVACY.md).
