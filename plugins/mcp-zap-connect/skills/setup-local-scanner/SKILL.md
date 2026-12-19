---
name: setup-local-scanner
description: Set up or reconnect local MCP ZAP Server in Codex, Cursor, Claude Code, Gemini CLI or Antigravity using the project's Docker Compose release setup. Use for local scanner installation, startup, connection troubleshooting, or stopping its containers. Help install missing prerequisites with approval, then recheck and continue setup.
---

# Set up the local scanner

Help the user reach an authenticated local MCP connection using the existing
Docker Compose setup. This plugin supplies shared skills and a release
checker; installing it does not install Docker, start containers or register MCP
tools. Explicit user instructions take precedence.

Configure only the client the user requested. Leave the other clients' settings
unchanged. Claude Code means a local session on the scanner's machine; a Claude
web chat or cloud coding session cannot reach that machine's loopback endpoint.
For a pure status-only request through an existing connection, go directly to
that client's passive-status call; setup prerequisites must not block it.

## Check prerequisites and reuse the project

- Commands must execute on the user's machine, where the requested client can reach the
  scanner's loopback endpoint. A remote or web-only execution host does not
  establish access to the user's local scanner.
- For setup or restart, identify the host OS and architecture. Check Bash,
  Docker with a reachable engine, and Compose supporting `--wait` and
  `--wait-timeout`. Check Git, OpenSSL when creating new settings, and the
  documented bootstrap/doctor utilities. Let the release checker handle tag
  verification. It needs curl and GitHub access only on the first check of a release.
  Java and ZAP run inside containers; no host Java installation is required.
- If a prerequisite check fails, follow the recovery steps below before
  continuing. Preserve existing installations and the selected Docker context.

### Resolve missing prerequisites

- Distinguish missing software from a missing PATH entry, a stopped engine or
  an access error. Locate an installed executable or Docker Desktop first;
  use its full path or a session-only PATH adjustment before proposing another
  installation. Do not change shell startup files or Docker contexts as a shortcut.
- If Codex blocks GitHub release verification or Docker socket access, identify
  the required action and ask the user to review that request individually
  (`/permissions` shows settings when available). Never change policy, request
  broad access or skip verification.
- Explain the missing tool and propose the specific download, installation or
  update, including any administrator access or Docker restart it requires.
  Obtain approval before downloading or installing prerequisites, updating
  software or restarting an existing engine. Reuse explicit approval already
  given for those steps; a scanner setup request alone does not authorize
  software installation. If approval is declined, leave setup incomplete and
  provide the manual next step.
- On macOS, follow the official [Docker Desktop installation guide](https://docs.docker.com/desktop/setup/install/mac-install/),
  matching the host's chip and supported OS. Docker Desktop includes Compose;
  do not install a competing engine to repair its CLI or Compose. For missing
  Git, use the [official macOS installation options](https://git-scm.com/install/mac),
  such as Apple's Command Line Tools or an existing package manager. Do not
  install another package manager just to complete setup. For other systems,
  use the vendor's platform-specific [Docker/Compose](https://docs.docker.com/compose/install/)
  and [Git](https://git-scm.com/install/) instructions. Check platform-specific
  utility availability and container architecture compatibility before setup.
- Carry out only approved steps within the host's permissions. Leave license
  acceptance, account sign-in, password entry and OS security prompts to the
  user. If a step requires their interaction or an app restart, explain it and
  wait for completion. Preserve macOS quarantine and security checks. A
  download or installer exit is not proof that the tool is usable.
- If Docker is installed but stopped, explain that blocker and offer to open
  the existing application. Start it only after the user approves that action,
  then wait a bounded time for its engine. Never change startup-at-login settings.
  For an access
  error, diagnose the selected endpoint and permissions before proposing a
  repair; do not run setup as root or change permissions automatically.
- After approved changes or the user's manual step, rediscover executable
  paths and recheck Bash, required utilities, Git, `docker info`,
  `docker compose version`, and both flags in `docker compose up --help`.
  Continue the original setup below only when the needed checks pass. If they
  still fail, explain the remaining blocker; retry after an identified fix,
  rather than repeatedly installing software or changing client settings.
- A loaded Desktop skill does not require a separate Codex CLI installation
  for scanner setup. The direct GitHub plugin installation commands need the
  CLI before this skill is available. For that prerequisite, follow
  [Check The Codex CLI](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#check-the-codex-cli):
  check the desktop app's bundled CLI first, then guide an approved installation
  only if needed.

### Choose the scanner checkout

- When the user submits this skill by itself, set up or reconnect the current
  client and verify passive status only. Do not start a crawl or scan.
- Reuse the user's selected installation in place without updating it. A source
  checkout or plugin cache alone does not identify an installed scanner. If the
  intended installation is unclear, ask which to use before making changes.
- For a fresh personal installation, suggest `~/mcp-zap-local` unless the user
  chose another path. Keep the directory name stable across releases. If the
  destination exists or is a symlink, stop and clarify. Clone only into a new
  user-owned directory.

  ```bash
  git clone --branch v0.19.0 --single-branch https://github.com/dtkmn/mcp-zap-server.git "$HOME/mcp-zap-local"
  ```

  Never overwrite a directory, clone floating `main`, pull, reset or switch an
  existing checkout. This release uses the `v0.19.0` scanner checkout and
  matching release image. After the first successful check, the
  checker saves the official tag's commit in the user's cache. Later checks
  verify the checkout and setup files against that commit locally and check the
  selected Compose image and container, including a stopped container.
- Before executing checkout setup/readiness/recovery helpers or changing client
  settings, run the bundled compatibility check with a bounded command
  deadline. Resolve the checker from this installed skill's plugin directory:

  ```bash
  bash "<installed-plugin-directory>/scripts/check-scanner-release.sh" --directory "<absolute-scanner-directory>"
  ```

  Continue only on exit 0 with `COMPATIBLE`; then read the verified checkout's
  `docs/getting-started/SELF_SERVE_FIRST_RUN.md`. Missing output, a timeout or a
  mismatch blocks this setup workflow. Report the reason and preserve the
  checkout, `.env`, selected image, keys, workspaces and client settings. Do not
  repair the mismatch, override `IMAGE_TAG` to make it pass, or automatically
  upgrade or downgrade an existing scanner. For a release mismatch, offer a
  separate installation in an unused directory such as `~/mcp-zap-local`.
  Once the user chooses that option, check the new checkout independently.
  Pure native status calls through an existing connection still bypass setup checks.
- Use only the verified bootstrap to select images. Never edit registry
  settings, retag images, change the MCP release tag or ZAP digest, build
  from source, use `latest` or add another installer or Compose file.
  Preserve existing `.env`, API keys, workspace files and target restrictions.
  Never print credentials or put them in command arguments, prompts or reports.
- The packaged local client uses the `*` grant for the standard scanner tools.
  Preserve existing grants, custom client lists, Compose overrides and
  `env_file` entries. Operators can use native per-client scope configuration
  for restricted or shared deployments. Do not insert, remove or widen scopes,
  change authorization mode, disable enforcement or regenerate settings during
  setup or recovery. Permission changes require a separate operator request;
  preserve existing keys and client/workspace identity.
- Before startup, check the effective Compose project and the working-directory
  and configuration labels of any containers already belonging to that project.
  Preserve the installation's project name and data volume. Without a saved
  `COMPOSE_PROJECT_NAME`, directories with the same final name can select the
  same project. Stop on an ownership conflict, including a pre-existing volume
  for a fresh install. Never copy another installation's `.env` or adopt its data.
- Check whether inherited environment settings override this checkout's image or
  authentication configuration. Conflicting API keys or authentication modes
  require the user to choose the intended configuration before startup. Stop
  and explain the conflict without printing values. Do not automatically unset,
  replace or ignore inherited credentials, or configure a client from `.env`
  when the containers use a different credential.
- Before running bootstrap, check only the host ports of services that the
  verified checkout starts. The published `v0.19.0` setup includes both demos.
  If the checkout puts Juice Shop and Petstore behind the `demos` profile,
  leave it disabled during setup and ignore their ports. Never require the
  demo containers for MCP readiness.
  Listeners belonging to this installation are expected on a restart. If any
  other application occupies a required port, stop before bootstrap or client
  configuration; identify the conflict and preserve that application.
  Map Docker-managed listeners to the confirmed project's published ports;
  a Docker process name alone does not establish installation ownership.

## Start and connect

The user's request to set up the scanner authorizes ordinary local setup within
its host's permissions. Ask only for missing information or an action outside
that request. Installing this plugin alone does not authorize execution.

1. Reuse a healthy running installation without restarting its containers.
   For status-only verification of an existing connection, skip startup and
   configuration changes and proceed to the client status call.
   For setup against a running installation, use the existing
   `./bin/self-serve-doctor.sh` once to establish authenticated readiness before
   editing client settings, unless authenticated readiness for the current
   endpoint and effective credential has already been proved during this setup.
   Historical success or container health alone is insufficient.

   For first setup or a requested restart, run `./bin/bootstrap-local.sh --start`
   from the same checkout. Require the compatibility check above immediately
   before each attempt. If the user requests GitHub Container Registry (GHCR),
   include `--ghcr` on the first attempt. Only use this flag if the verified
   `./bin/bootstrap-local.sh --help` lists it. The published `v0.19.0` installer
   lacks it. Report an unsupported request instead of changing registries.

   If the user has no registry preference, retry **once** with
   `./bin/bootstrap-local.sh --start --ghcr` only when the flag is supported
   and an MCP or ZAP pull from Docker Hub clearly hit a rate limit (HTTP 429)
   or timed out at Docker Hub. This selects GHCR for both images for this run
   only. Never switch for authentication failures, health or readiness
   timeouts, or an unclear error. Stop if the retry fails.

   Bootstrap runs the authenticated MCP doctor. Continue to client configuration
   only after it succeeds. Do not repeat doctor checks after success.
   On failure, leave client settings unchanged. Make one focused diagnostic pass
   using the reported error, container state and private logs. Report setup
   incomplete with the cause and next step. Empty logs or an unexplained exit do
   not establish a cause; keep an unknown cause explicitly unknown. Retry only
   after an identified problem has been corrected within the authorized scope.

   The standard Compose setup uses fixed host ports, documented in its Compose
   file. For a conflict, identify the occupied port and stop setup. Do not stop
   unrelated applications, invent port settings or weaken target restrictions.
   Let the user choose whether to free the port or use a separately configured
   deployment. Do not edit client settings to work around failed readiness.
2. Use a private MCP connection to `http://127.0.0.1:7456/mcp` with `X-API-Key`
   from this checkout's `.env` `MCP_API_KEY`. The ZAP API is internal to the default
   Compose stack. Use the registered MCP tools for scanner access. Read and transform secrets inside a local
   operation without printing them. Do not source an existing `.env` as shell
   code. Do not use OAuth login commands; this connection uses an API-key header.
   If a configured deployment differs from the documented API-key setup, use its
   existing authentication instructions rather than silently changing them.
3. Merge the entry into the requested client's private user configuration, preserving
   unrelated settings and formatting. If a separate installation would replace
   another scanner's credentials, ask before switching, even at the same URL.
   Reuse the alias of an existing scanner
   connection to the same endpoint, including `localhost`/`127.0.0.1`
   equivalents. Keep its enabled state and tool restrictions. Update only the
   transport, URL and authentication fields. If a scanner entry uses a different
   endpoint, clarify which to keep before replacing it.

   - **Codex:** use its existing user configuration (`~/.codex/config.toml`, or
     its configured `CODEX_HOME`) and `mcp_servers.<alias>.url` with
     `http_headers` containing `X-API-Key`. Remove a stale `env_http_headers`
     mapping for that header and conflicting bearer/Authorization credentials
     only from this scanner entry.
   - **Cursor:** use `~/.cursor/mcp.json`, with `mcpServers.<alias>.url` and
     `headers` containing `X-API-Key`. Preserve unrelated servers, headers and
     client approval settings; remove conflicting Authorization credentials only
     from this scanner entry. If a project `.cursor/mcp.json` entry shadows or
     duplicates it, stop and clarify which connection to use before editing
     configuration; preserve the project file. Never
     write a literal key into a shared project file. HTTP connections do not
     load `.env` via `envFile`; `${env:MCP_API_KEY}` works only when Cursor
     inherits that variable. Use the private user header when that environment
     has not been established. Do not configure OAuth login for API-key mode.
     See [Cursor MCP configuration](https://cursor.com/docs/mcp#using-mcpjson).
   - **Claude Code:** use its private user MCP configuration (normally
     `~/.claude.json`), with `mcpServers.<alias>.type` set to `"http"`, `url`
     set to the endpoint above and `headers` containing `X-API-Key`. An HTTP
     entry requires the explicit `type`; a URL alone is treated as stdio.
     Resolve any `CLAUDE_CONFIG_DIR` override using the installed client's
     documented configuration location before editing; do not create a parallel
     default configuration. Inspect the active Claude project, which may differ
     from the scanner checkout: its shared `.mcp.json` and private local-scope
     entries in `projects.<project-path>.mcpServers` can shadow a user entry.
     Reuse a matching private local-scope connection in its existing scope;
     otherwise add a user-scope entry. If a shared or managed definition
     conflicts or duplicates the scanner, stop and clarify which connection to
     use. Preserve project files, disabled-server choices and tool permissions.
     Never enable a disabled connection or widen approvals automatically.
     Read and merge the key inside a local operation; do not pass it in
     `claude mcp add --header` or `add-json` arguments. `${MCP_API_KEY}` in
     `headers` works only if the Claude process inherits that variable; the
     scanner's `.env` is not loaded by an HTTP entry. When inheritance has not
     been established, store the header only in the private configuration.
     See [Claude Code MCP configuration](https://code.claude.com/docs/en/mcp).
   - **Gemini CLI:** use its private user configuration (`~/.gemini/settings.json`),
     with `mcpServers.<alias>.httpUrl` (not `url`, which selects SSE) set to the
     endpoint above and `headers` containing `X-API-Key`. Inspect any active
     project `.gemini/settings.json` for shadowing or duplicate entries; stop and
     clarify before changing anything and never write literal keys into a shared
     project file. Read and merge the key inside a local operation; do not pass
     it in `gemini mcp add -H` arguments. Preserve unrelated servers, trust flags
     and tool include/exclude lists.
   - **Antigravity:** use its private global MCP configuration
     (`~/.gemini/config/mcp_config.json`), with `mcpServers.<alias>.url` (legacy
     `serverUrl` is also accepted) set to the endpoint above and `headers`
     containing `X-API-Key`. Never hand-edit `~/.gemini/config/config.json`;
     preserve unrelated servers, plugin enablement and user settings.

   Before changing an existing file, make a private backup. Reject linked
   configuration paths, restrict secret files to the current user, and validate
   the resulting TOML or JSON using an available local tool before replacement. Preserve
   all unrelated credentials. Remove temporary secret files when finished.
   Do not install another runtime just to edit settings.
4. Written configuration is not proof that the requested client loaded it.
   Check the tools available in that client's own session. A call from the
   command host's different client is not proof of the requested connection.
   If tools are missing, use only supported client controls and ask before
   restarting the user's app.
   In Codex, look for `zap_passive_scan_status` on the scanner connection
   you just registered. If it is available, call it as described in step 5.
   If it is missing in the **Codex CLI**, check the startup error first.
   On HTTP 401, stop and report the authentication failure. Preserve the keys.
   Normally use `codex resume`. If a confirmed `MODERN` server (`2026-07-28`)
   rejects the handshake with `Missing required header: Mcp-Method`, check
   `codex features list`. If `mcp_2026_07_28` is available and disabled,
   offer `codex resume --enable mcp_2026_07_28` for this session only.
   If the flag is absent or already enabled, stop and report the handshake error.
   Ask the user to exit Codex, run the chosen command in the same directory,
   select this setup conversation and type `continue`. Wait for that reply
   without creating or running a proxy helper. In the resumed chat, retry
   `zap_passive_scan_status` once through the connection just registered.
   On **Codex desktop**, use the client's MCP refresh action if available.
   If the user needs to refresh, ask them to select **Restart** in
   **Settings → MCP servers** and reply `continue` in this chat. Then retry
   the same status tool. If the tool is still missing in either client,
   report the connection name and leave verification pending.
   In Cursor, check Customize → MCPs for the selected server. After a Docker
   restart, an existing session may show a connection error; open that server's
   configuration and use its Reload control when available, then repeat only
   the passive-status call. If that does not reconnect it, explain the remaining
   client step. Invoke the skill explicitly with `/setup-local-scanner`;
   OpenAI's plugin onboarding metadata does not establish Cursor skill activation.
   In Claude Code, look for `zap_passive_scan_status` on the scanner connection
   just registered. If it is available, proceed directly to step 5. If it is
   missing, ask the user to type `/reload-plugins` in this same Claude Code chat
   and tell you when to continue. Wait for their reply, then look for the tool again.
   If it is still missing, leave verification pending and use `/mcp` to inspect
   the selected connection and reconnect it if the panel offers that option.
   If needed, the user can exit and run
   `claude --continue` from the same directory to resume the conversation.
   In Gemini CLI, look for `zap_passive_scan_status` on the scanner connection
   just registered. If it is missing, ask the user to run `/mcp refresh` (or
   inspect `/mcp`) in the same session and reply `continue`; if needed, they can
   exit and run `gemini --resume` from the same directory.
   In Antigravity, check **Additional Options (`...`) > MCP Servers** (or `/mcp`
   in the `agy` CLI) to verify or refresh the registered server connection, then
   retry `zap_passive_scan_status` once.
5. Once tools are loaded, call `zap_passive_scan_status` through the scanner
   connection just configured, not another preexisting connection. The launcher's
   doctor proves server readiness, not this client's connection. Report setup
   complete only when the MCP call returns the passive scan status. If it fails,
   report the error and leave verification pending. Do not run a scan during setup.
   If the call is denied for insufficient scope,
   explain the missing permission and the operator's scope guide. Do not add
   wildcard grants, widen permissions or change client credentials as an
   automatic connection repair.

## Stop, restart and report

Containers should remain usable after the startup command returns. If the command
host cannot keep them running, report that limitation and leave setup incomplete.

When asked to stop, use the same project directory, `.env` and explicit
`docker-compose.yml` selection as the bootstrap, after confirming the selected
containers belong to this installation. From the checkout, run
`docker compose --project-directory "$PWD" --env-file "$PWD/.env" -f "$PWD/docker-compose.yml" stop`.
Do not let an inherited `COMPOSE_FILE` select another configuration.
Restart with the existing bootstrap
command. Preserve reports and settings. Do not use `--force` for recovery: it
rotates API keys. Do not remove volumes or prune unrelated Docker resources.

Do not print raw `docker compose config` or `config --environment`; they can
contain credentials. Inspect only the fields needed for diagnosis privately.

Report the release and client versions, server readiness, configuration changes
and actual client connection separately. State any remaining user step. Keep
private diagnostics local; share only redacted errors and version information.
Local installation evidence does not establish public-directory approval.
Scans require the user's target and intended workflow; active scanning is never
a setup check.

## Hand off later scan requests

For every new local crawl or scan request after setup, use the sibling
`scan-local-target` skill. Installation success, a previous status response and
container restart policies do not establish current readiness. That skill checks
the selected installation without changing it and verifies the selected client's
connection before starting the requested workflow. In Codex select
`scan-local-target` from `/skills`; in Cursor invoke `/scan-local-target`; in
Claude Code invoke `/mcp-zap-connect:scan-local-target`; in Gemini CLI or
Antigravity select `scan-local-target` from skills or ask to run it explicitly.

A scan request does not authorize Docker startup, scanner recovery, credential
replacement or client-setting changes. Explain and obtain approval for a required
recovery action, preserve the original target and workflow, then recheck readiness.
For a pure status-only request, keep using the client's passive-status call
directly without running setup or the scan preflight.

## Offer the first demo workflow

After a setup request finishes with a verified client connection, offer one
ready-to-copy prompt for the local Juice Shop demo. If the demo is optional,
link to [Optional Demo Applications](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#optional-demo-applications).
Do not download or start optional demos as part of setup. Run the workflow
only after a separate user request. Omit this offer for status-only verification,
troubleshooting or stop requests; leave it pending if client verification is
incomplete.

```text
Use the scan-local-target skill to check the existing scanner and this client's
connection first. If recovery is needed, explain it and wait for my approval.
Run only an HTTP crawl against http://juice-shop:3000.
Follow the server's Next Actions and poll until the crawl is complete.
Wait for passive analysis to finish, summarize findings for this target,
generate an HTML report scoped to that target, and retrieve the complete
report through MCP.
Do not start an active scan.
```
