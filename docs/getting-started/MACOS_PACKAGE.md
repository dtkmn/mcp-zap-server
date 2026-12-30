# Headless macOS package

This guide covers the **v0.19.0 Apple Silicon local preview**. Use the
[matching v0.19.0 sources](https://github.com/dtkmn/mcp-zap-server/tree/v0.19.0/packaging/macos)
for these instructions. For v0.20.0, use the
[PostgreSQL source build](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#source-development).

The v0.19.0 macOS package bundles MCP ZAP
Server, ZAP and a private Java runtime. Its launcher needs no Docker, system
Java, Git, Gradle, Python or source compilation. Connect an existing MCP client;
the package does not include a chat UI or model.

Use a maintainer-supplied archive or [build the preview locally](#build-and-release-instructions).
The preview is unsigned. Follow macOS's normal security controls when opening it.
The separately released [Claude Desktop MCPB](https://danieltse.org/mcp-zap-server/getting-started/mcp-client-authentication/#claude-desktop)
is a client adapter for a Docker-based scanner, not this native package.

## Install and run a preview supplied by a maintainer

In the download folder, verify the supplied archive using its matching checksum
file before unpacking it. Replace `VERSION` with the supplied version:

```bash
shasum -a 256 -c mcp-zap-server-VERSION-macos-arm64-preview.tar.gz.sha256
```

Unpack the archive into a writable location and open a terminal in its extracted
directory:

```bash
./bin/mcp-zap start
```

If startup fails, stop setup and leave existing MCP client settings unchanged.
Configure the client only after `start` succeeds and confirms authenticated
readiness. Retry after resolving the reported cause, rather than repeatedly
starting the same failing installation.

macOS may block this unsigned preview because Apple cannot verify its developer
or notarization. A matching archive checksum or the bundled Java vendor's
signature does not sign or notarize the complete package. Follow macOS's normal
per-app approval process when available; do not remove quarantine or disable
security checks. If no approval option is available, leave setup incomplete and
use a signed/notarized distribution when supplied. See
[Apple's guidance on opening downloaded software](https://support.apple.com/en-au/102445).

The launcher starts only its bundled Java, binds the MCP and ZAP listeners to
`127.0.0.1`, waits for readiness, and checks authenticated MCP initialization,
tool discovery and a harmless passive-status call. A failed start stops its
owned processes and returns an error. Other applications using the requested
ports are not stopped. Do not interpret a running process as a ready server.

Run `status` to check whether the services are running, or `doctor` to diagnose
an existing connection. A successful `start` already performs the authenticated
readiness checks.

Start from a logged-in macOS desktop session. The launcher uses macOS's built-in
service manager for both processes, so they keep running when the terminal or
agent setup command finishes. They stop when you run `stop` or log out. The
package does not install login items or automatically restart a crashed service.
Use `status` and the private logs to diagnose a crash, then `stop` and `start`
to retry.

Default endpoint: `http://127.0.0.1:7456/mcp`. ZAP's private API uses port `8090`;
its OAST callback, if started by ZAP, uses an ephemeral loopback port.

On first start, the launcher generates separate API keys for local MCP clients,
the optional ChatGPT tunnel and ZAP. To configure a local client with custom
HTTP headers, run:

```bash
./bin/mcp-zap client-config
```

**This command displays the MCP key.** Copy it only into private client settings.
Do not paste it into a conversation or share its output. See
[MCP Client Authentication](https://danieltse.org/mcp-zap-server/getting-started/mcp-client-authentication/)
for client-specific configuration. A client must support Streamable HTTP,
the `X-API-Key` header and MCP sessions.

For Codex on the same Mac, generate its configuration directly:

```bash
./bin/mcp-zap client-config codex
```

Merge the printed TOML entry into your private `~/.codex/config.toml`, preserving
other entries. Replace an existing `mcp-zap-server` entry rather than adding a
duplicate. **This output includes the MCP key.** Keep it out of prompts and
public files, restrict the configuration file to your user, and restart Codex.
No OpenAI tunnel or separate tunnel runtime credential is required for this
direct local connection. Approve only tool calls for your authorized target
and intended workflow; client tool approvals are separate from MCP authentication.

To connect ChatGPT, use the bundled [tunnel helper](CHATGPT_LOCAL_TUNNEL.md)
with the separately installed OpenAI tunnel client. The helper uses its own
MCP key and shares the local workspace and operator permissions. The Docker
Compose setup skill does not install this preview.

## Settings, reports and resources

The launcher stores its private state in
`~/Library/Application Support/MCP ZAP Server/`:

| Location | Purpose |
| --- | --- |
| `settings.conf` | Ports, heap limits, startup deadline and allowed-target settings |
| `credentials.env` | Local MCP, ChatGPT MCP and ZAP API keys plus the Operation ID signing secret. Never source this file as shell code. |
| `reports/` | Report workspaces and automation storage |
| `zap-home/` | ZAP configuration and local state |
| `logs/` | Private process diagnostics; treat them as potentially sensitive |
| `run/` | Launcher ownership, private service definitions and temporary configuration |
| `tunnel/` | Optional private ChatGPT connection profile |

To move launcher-managed state, set `MCP_ZAP_DATA_DIR` to an absolute directory
before each command. Do not point it at a shared or linked directory. Keep the same state
directory during ordinary upgrades. Credentials, settings and reports survive
stop and replacement of the package. Builds with SQLite retain queue records and report history in
`~/.mcp-zap/data/scan-jobs.sqlite`. Preserve that private
directory separately from `MCP_ZAP_DATA_DIR`; it is shared by launches under
the same macOS account.

When replacing a package that used the in-memory queue, finish or stop
outstanding jobs and confirm their outcomes. Stop the old package and keep
`~/.mcp-zap/scan-launch-safety` intact. The new queue starts empty.
Old launch receipts and queued jobs do not transfer.

Before starting the new package, check the private `credentials.env` for
`MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET`. Keep its existing value. If it
is missing, add it once with a separate random 32-byte value encoded as
64 hexadecimal characters. The launcher preserves older credentials files.
Without a persistent signing secret, Operation IDs expire at the next restart.

After moving or replacing the package, regenerate the private Codex entry if
you changed ports or rotated the MCP key. Its URL/header configuration does not
depend on the package's extracted folder location.

Stop before changing `settings.conf`, then start again. The defaults allocate
up to 512 MiB to MCP and 2 GiB to ZAP's Java heaps, plus native memory. Leave
additional free memory for macOS and the chosen client. These are preview
defaults, not a measured concurrency or enterprise capacity recommendation.
The default startup deadline is 180 seconds.

Local/private-network targets are blocked by default. For an authorized local
test, explicitly change the two `ZAP_ALLOW_*` settings and use
`ZAP_URL_WHITELIST` to restrict permitted hosts. An allowlist does not establish
target ownership or restrict the underlying engine's network access. Use only
targets you are authorized to test.

## Capabilities and limitations

The preview supports HTTP crawling, passive analysis and standard report
creation/readback. Browser/AJAX crawling and browser-login workflows are
unavailable. Inspect `COMPONENTS.json` for the included component versions.
A tool appearing in discovery does not establish that its engine feature is
installed in this package.

Packages with MCP ZAP Server versions before `v0.16.0` can omit root-origin
findings from target-scoped HTML reports; see
[issue #294](https://github.com/dtkmn/mcp-zap-server/issues/294). This was fixed in
`v0.16.0`; check `server_version` in your package's `COMPONENTS.json`.
Complete report retrieval does not establish finding-count parity.

HAR, packet-capture and ModSecurity import/export are also unavailable. Use the
Docker distribution for OpenAPI import and explicitly authorized active
scanning. The current MCP tools do not expose Automation Framework plans;
automation storage in the native package does not imply an MCP plan-running tool.

Automatic ZAP/add-on downloads are disabled. Update through a new verified
package rather than enabling additional add-ons independently.

## Stop, upgrade and remove

```bash
./bin/mcp-zap stop
```

Stop before replacing or moving the extracted package. Stop removes the registered
services as well as their owned processes. Unpack the replacement separately,
keep the same data directory and start it. Back up
settings and reports before upgrades; compatibility must be checked when ZAP
or application versions change.

Removal means stopping the services and deleting the extracted package. User
state is retained. Removing the state directory is a separate, destructive
choice that deletes keys, reports and ZAP state; it is never part of ordinary
stop or upgrade. Stop an optional foreground tunnel client before removal.

## Troubleshooting

If startup fails, read private logs locally rather than posting them unredacted.
For a port conflict, choose two distinct unprivileged ports in `settings.conf`.
If one owned service remains after interruption, use stop and retry. Doctor
does not bypass authentication or repair target permissions. Changing the MCP
key also requires updating every client that uses it.

If the service manager cannot register a process, confirm you are logged into
the Mac's desktop and the extracted package is still at its original location.
An SSH session without a logged-in desktop is not supported by this preview.

## Build and release instructions

Contributors can use the [macOS maintainer guide](https://github.com/dtkmn/mcp-zap-server/blob/v0.19.0/packaging/macos/README.md)
for local builds and manual GitHub Actions preview downloads. Keep the
package's matching source-delivery materials and dependency notices together
when building or redistributing it.
