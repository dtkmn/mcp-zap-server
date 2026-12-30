# MCP ZAP Connect: Claude Desktop setup and first scan

Use Claude Desktop Chat on a Mac, including on the Free plan. This preview connects
Claude to a local Docker scanner and can guide its setup. You do not need
Claude Code, Node.js, npm, Git, or a repository checkout.

## 1. Get the extension

This guide targets **v0.20.0**. Before downloading, check [GitHub Releases](https://github.com/dtkmn/mcp-zap-server/releases)
for all four assets and [Docker Hub](https://hub.docker.com/r/dtkmn/mcp-zap-server/tags)
for `dtkmn/mcp-zap-server:v0.20.0` on your platform. If either is missing,
wait or use the [v0.19.0 bundle and guide](https://github.com/dtkmn/mcp-zap-server/releases/tag/v0.19.0)
with the v0.19.0 scanner. For source builds, run `./dev.sh` in a separate clean
checkout and connect an MCP client manually. Do not point the extension at
the source checkout.

Once available, download both files and their two `.sha256` files under **Assets**.

- `mcp-zap-connect-claude-desktop-0.20.0.mcpb` — the extension to install.
- `mcp-zap-connect-claude-desktop-0.20.0-setup.md` — this matching guide.

From `v0.18.0` onward, the bundle and guide use the scanner release number.
Get all four files from the same release and verify both checksums before
installation. Install the `.mcpb` file. Developers can also use the
[local build instructions](https://github.com/dtkmn/mcp-zap-server/blob/main/packaging/claude-desktop/README.md#build-and-check-the-bundle).

This is a macOS preview for Claude Desktop Chat, including Free accounts.
Claude usage limits apply. It is a custom extension, not an Anthropic directory
listing or endorsement.

## 2. Install the required apps

1. Install [Claude Desktop](https://claude.com/download) and sign in to your
   account. Use **Chat** for this guide.
2. Install [Docker Desktop for Mac](https://docs.docker.com/desktop/setup/install/mac-install/),
   choosing Apple Silicon or Intel to match your Mac. Open Docker Desktop and
   wait until its engine is running. Reuse an existing working installation.

Complete the installers, vendor terms and macOS permission prompts yourself.
Check Docker's terms for your organization. Leave Docker running while using
the scanner.

## 3. Install MCP ZAP Connect

If your Team or Enterprise workspace enforces a desktop extension allowlist,
Claude blocks manual `.mcpb` installs. Ask a workspace owner to add MCP ZAP
Connect to your organization's extension directory. Install it there, then
continue with step 3 below. [Anthropic's extension allowlist guide](https://support.claude.com/en/articles/12592343-enabling-and-using-the-desktop-extension-allowlist)

1. In Claude Desktop, open **Settings → Desktop app** and select **Manage** beside
   **Extensions** (or **Settings → Extensions** in older layouts). Under
   **Advanced settings**, find **Extension Developer** and select **Install Extension**.
2. Select the downloaded `.mcpb`, review the extension, and approve installation
   if you trust the release. This preview is unsigned and runs with your local
   user permissions; its tools use Docker and read the scanner's credential
   privately.
3. Leave **Scanner directory** and **Scanner API key override** blank. Ensure
   **MCP ZAP Connect** is enabled.
4. Start a fresh chat. Under **+ → Connectors**, check that **MCP ZAP Connect**
   is enabled for the chat.

You do not need to edit JSON settings or paste an API key into chat. Installing
the extension starts the connector; scanner setup and scanning are separate
requests. See [Claude's extension instructions](https://support.claude.com/en/articles/10949351-getting-started-with-local-mcp-servers-on-claude-desktop)
if the installation menu has changed.

If the extension is enabled but its tools are missing or a call times out,
fully quit Claude with **⌘Q**, reopen it, and try a new chat with the connector
enabled. This is a troubleshooting step, not a required restart after every
installation. Keep the existing tool-approval settings.

## 4. Ask Claude to set up and verify the scanner

Send this message in a new chat.

```text
Help me set up MCP ZAP Connect.
Check prerequisites first, explain the required changes, and ask for
approval before setup.

For a new installation, use the bundled standard scanner setup.
Reuse any healthy existing scanner without starting, restarting or
recreating its containers. Preserve its credentials, reports, target
restrictions, and all Codex and Cursor settings.

After I approve setup, use scanner_setup with confirm=true as needed.
If setup returns SCANNER_STARTED, report success and stop. Setup already checked
the scanner's passive status.
If setup returns SCANNER_REUSED, call zap_passive_scan_status once, then stop.
Do not crawl, scan, wait for passive analysis, or generate reports yet.
```

1. When Claude asks to run **Scanner check prerequisites**, choose **Allow once**.
2. Review the proposed changes. If you want to proceed, approve setup in chat.
3. When Claude asks to run **Scanner setup**, choose **Allow once** again.

After approval, fresh setup checks the exact scanner image locally and
downloads it from Docker Hub only if missing. If you see
`SCANNER_IMAGE_UNAVAILABLE`, setup stopped before creating the installation
directory. Check availability and Docker access before approving another attempt.

The v0.20.0 bundle uses `~/.mcp-zap-server` for a fresh installation. It starts
PostgreSQL, runs the database bootstrap and starts ZAP and MCP. The demo apps
are optional. Keep the PostgreSQL volume, workspace and private `.env` together.

A new installation generates its own credentials. Other clients' settings are
left unchanged; this does not connect Codex or Cursor to a replacement scanner
with a different key. Reuse the existing scanner when you want to keep those
connections working without reconfiguration.

Reusing a healthy scanner preserves its version, credentials and settings.
Before changing an existing installation, read the
[PostgreSQL upgrade instructions](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#upgrading-postgresql-in-place).
[Earlier SQLite jobs](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#moving-to-postgresql)
do not transfer automatically. Finish existing work and save reports on the original installation before upgrading.

If a prerequisite is missing, resolve it and ask Claude to check again. If it
reports conflicting ports, credentials, ownership, or customized startup files,
ask it to explain the conflict before making changes. Do not delete an existing
Docker stack merely to get through setup.

A successful `zap_passive_scan_status` response confirms the connection. It
does not start a scan or establish that any website is secure.

For v0.20.0, use the matching connector and server together. Check that both
`zap_operation_status` and `zap_operation_stop` appear before starting work.
If either is missing, verify the versions and refresh the tool list. A scanner
health check cannot tell you the state of an individual job. Use its original
Operation ID with `zap_operation_status`. See the
[client migration guide](https://danieltse.org/mcp-zap-server/getting-started/tool-migration/#status-and-stop-in-v0200).

## 5. Run the first demo scan

This example needs OWASP Juice Shop, a deliberately vulnerable local demo.
Follow the [demo startup instructions](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#optional-demo-applications)
from the scanner directory (`~/.mcp-zap-server` for a fresh installation).
Once Juice Shop is running, send a separate message.

```text
Check scanner_check_readiness first, then verify this connection with one
zap_passive_scan_status call. If recovery is needed, explain it and wait for
my approval before starting Docker or containers. Preserve all client settings.
Run only an HTTP crawl against http://juice-shop:3000.
Follow the server's Next Actions and poll until the crawl is complete.
Wait for passive analysis to finish and summarize findings for this target.
Generate an HTML report scoped to this target and read the complete report
through MCP, including all chunks if paginated.
Do not start an active scan or change target restrictions.
```

Approve the relevant tool requests. **Allow once** is sufficient. This starts
an HTTP crawl and passive vulnerability analysis; active attack testing is a
separate workflow.

Use `http://juice-shop:3000` as the scan target. The scanner reaches that name
inside Docker. You can preview the demo in your Mac's browser at
`http://localhost:3001`; that host URL is not the scanner's target URL.

An existing scanner may not have the demo running. If the target is unavailable,
ask Claude to diagnose it and explain what is needed before changing containers.

### If Docker Or The Scanner Has Changed

The connector checks readiness before forwarding a new crawl or scan start.
When blocked, it returns recovery guidance instead of starting that workflow.
It does not open Docker, restart containers or repair settings automatically.

- If Docker is stopped, open your existing Docker Desktop and wait for its
  engine. Ask Claude to check readiness again. Your Docker startup-at-login
  preferences stay unchanged.
- If the known scanner's containers are stopped or removed and its private
  settings remain, ask Claude to explain the recovery and approve
  `scanner_setup` with `confirm=true` to start that installation. Keep its keys,
  reports and target restrictions. Do not remove the installation or request
  fresh credentials.
- If settings are missing, ownership or ports conflict, or credentials differ,
  stop and resolve the reported issue. Starting a different installation or
  replacing client credentials requires a separate, specific decision.
- If a customized installation needs manual startup, use its own documented
  procedure, then ask Claude to check readiness again.
- After a connector update, a healthy scanner can keep its existing scripts.
  The extension runs its own bundled doctor to check readiness.
- To start or resume a scanner, the installed scripts and Compose file must
  match the copies in the extension.
  If you see `SCRIPT_MISMATCH` or `START_MANUALLY`, review the differences
  before following the installation's own startup instructions. Preserve
  your settings and keys, then ask Claude to check readiness again.

After recovery, verify this Claude connection with one passive-status call
before resuming the same target and requested workflow. If a crawl or scan
start loses its connection, do not immediately repeat it: the first request
may have been accepted. Ask Claude to check the current state first.

## 6. Read the result and scan your own application

Expect a completed crawl, finished passive analysis, a target-scoped findings
summary, and the complete HTML report returned through MCP. Finding counts vary;
an empty result alone does not demonstrate complete application coverage.

For a site you own or are authorized to test, ask Claude to confirm that the
scanner can reach it and that it is within the configured target restrictions.
Then repeat the prompt with that exact URL. Keep active testing as a separate,
explicit request. The [scan-to-evidence guide](https://danieltse.org/mcp-zap-server/scanning/mcp-client-scan-to-evidence/)
covers additional workflows.

## Support and removal

For help, open a [GitHub issue](https://github.com/dtkmn/mcp-zap-server/issues)
with your extension version, Claude Desktop version, operating system and the
step that failed. Remove secrets from any error details. Do not upload `.env`,
API keys or private reports.

Remove the extension through **Settings → Extensions**. Removal does not stop
or delete the scanner or remove other clients' connections.
