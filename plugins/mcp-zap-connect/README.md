# MCP ZAP Connect

A skills-only plugin by [Daniel Tse](https://github.com/dtkmn) that guides local
MCP ZAP Server setup in Codex, Cursor, Claude Code or Antigravity using the project's Docker
Compose release images. It starts or reconnects the same scanner when requested,
configures the selected client's private MCP connection and verifies status
without starting a scan. Installing the plugin alone does not start Docker or
register MCP tools.

Claude Desktop Chat uses the separate [MCPB preview](../../packaging/claude-desktop/README.md)
with local agent-callable setup tools. It reuses the same Docker scripts and
scanner. Install the `.mcpb` in Desktop Chat; use the plugin below for Claude Code.

## Versions and Release Pins

Choose a tag from [GitHub Releases](https://github.com/dtkmn/mcp-zap-server/releases).
Starting with `0.18.0`, fresh scanner setup uses the same release as the plugin.

| Release tag | Plugin version | Scanner checkout and image for fresh setup |
| --- | --- | --- |
| `v0.20.0` (when published) | `0.20.0` | `v0.20.0` |
| `v0.19.0` | `0.19.0` | `v0.19.0` |
| `v0.18.0` | `0.18.0` | `v0.18.0` |
| `v0.17.1` | `0.5.0` | `v0.17.1` |

Use the commands below only after the `v0.20.0` tag and image are available.
This plugin requires the unified operation tools. For an existing `v0.19.0`
scanner, keep the [matching v0.19.0 plugin and instructions](https://github.com/dtkmn/mcp-zap-server/blob/v0.19.0/plugins/mcp-zap-connect/README.md).
For development, [build the scanner from source](https://github.com/dtkmn/mcp-zap-server/blob/main/CONTRIBUTING.md#local-stack)
and connect manually. The release checker deliberately excludes local builds.

## Requirements

- A local Codex, Cursor, Claude Code or Antigravity session with permission to execute
  commands on the scanner's machine.
- The selected client's installation tools. Codex commands below require the
  Codex CLI; its desktop app's bundled CLI can be used without another copy.
  Claude Code commands require `claude`.
- Docker with its engine running and Compose supporting `--wait` and
  `--wait-timeout`.
- Bash and Git. The first verification of each scanner release also requires curl and HTTPS access to `api.github.com`.

Java and ZAP run in containers, so a separate Java installation is unnecessary.
Web-only chats cannot reach the local scanner.

After plugin installation, the setup skill can help install missing scanner
prerequisites with your approval, then recheck and continue. Codex CLI and Git
must be available for the direct GitHub installation commands below; the CLI
is not an additional requirement once the Desktop skill is loaded.

## Install

Install the plugin locally in Codex using the steps below.
After installation, ask its setup skill to check prerequisites, start or reuse
the Docker stack, and configure your private client connection. You normally do
not need to edit the client's configuration yourself. Review any permissions
requested by the client; scans require a separate request.

### Check The Codex CLI

The installation commands use the Codex CLI (`codex`). On macOS, run this in
your terminal, or ask your desktop agent to run it before installing the plugin.
It keeps an existing `codex` command and checks common desktop-app locations
only when the command is missing:

```bash
if ! command -v codex >/dev/null 2>&1; then
  for codex_dir in \
    "/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS" \
    "/Applications/Codex.app/Contents/Resources" \
    "$HOME/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS" \
    "$HOME/Applications/Codex.app/Contents/Resources"
  do
    if [ -x "$codex_dir/codex" ]; then
      export PATH="$codex_dir:$PATH"
      break
    fi
  done
fi
codex --version
command -v codex
```

The PATH change lasts only for this terminal session; use the same terminal
for the installation commands below. The block prints the version and CLI path.
An agent using separate command sessions should use that executable's full path
for subsequent commands, since a PATH change does not carry between shells.
It does not edit shell startup files, Codex connections or Docker settings.
For an app installed elsewhere, use its bundled CLI directory instead. OpenAI's
[bundled CLI documentation](https://learn.chatgpt.com/docs/reference/troubleshooting#feature-is-working-in-the-codex-cli-but-not-in-the-chatgpt-desktop-app)
also describes the older `Codex.app` location.

If `codex` is still missing, follow OpenAI's
[CLI installation instructions](https://learn.chatgpt.com/docs/codex/cli#getting-started)
to install it, then open a new terminal and run `codex --version` again.
Continue only after it prints a version. If your CLI does not recognize the
plugin commands below, update the desktop app or standalone CLI using OpenAI's
instructions and retry. This prerequisite comes before plugin installation;
the plugin's setup skill is not available to help until it is installed.

### Codex Local Installation

First run `codex --version`. If the command is missing, follow
[Check The Codex CLI](#check-the-codex-cli)
before continuing. It checks the macOS desktop app's bundled CLI before directing
you to OpenAI's installation instructions. You can ask your desktop agent to
help with this prerequisite before the plugin is installed. Keep the same
terminal open if you use the temporary PATH adjustment. If your CLI does not
recognize the plugin commands below, update the app or CLI as described there.

Run these commands in your terminal.

```bash
cd "$HOME"
codex plugin marketplace add dtkmn/mcp-zap-server --ref v0.20.0
codex plugin add mcp-zap-connect@mcp-zap-local-preview
```

Codex downloads the repository and installs the plugin in its managed cache;
you do not need to clone the repository manually. `mcp-zap-local-preview` is the
existing marketplace identifier; the installed plugin is **MCP ZAP Connect**.
See OpenAI's [Git-backed marketplace instructions](https://developers.openai.com/plugins/build/plugins#add-a-marketplace-from-the-cli).

This pins the marketplace and its relative plugin files to the release.
Existing marketplace users should follow [Updates](#updates) instead of
removing a marketplace or overwriting client settings. Installing the plugin
alone does not start the scanner. This GitHub installation does not require a
public-directory listing.

### Prepare a Pinned Scanner Checkout

For a fresh installation, ask the setup skill to clone `v0.20.0` into
`~/mcp-zap-local`. Keep that directory across upgrades. If you already have a
development checkout, leave it in place and choose a separate, unused directory
for the release. To prepare the checkout yourself, run the following command
and give the skill that directory.

```bash
git clone --branch v0.20.0 --single-branch \
  https://github.com/dtkmn/mcp-zap-server.git \
  "$HOME/mcp-zap-local"
```

The plugin looks up the official GitHub tag on the first check of each release.
After the checkout, setup files, and Docker installation pass, it saves the verified
commit in `$XDG_CACHE_HOME/mcp-zap-connect/` (default `~/.cache/mcp-zap-connect/`).
Later checks use that commit locally and still confirm that Compose selects
the matching release image. Removing a release's `.commit` file makes its
next check contact GitHub again.
Setup finishes by checking readiness and making an authenticated status call through the selected client.

The installer uses Docker Hub by default. It starts PostgreSQL, installs the
companion and starts ZAP and MCP. Only MCP publishes a host port by default.
If `./bin/bootstrap-local.sh --help` lists `--ghcr`, the setup skill can
retry once with `./bin/bootstrap-local.sh --start --ghcr` when Docker Hub
rate-limits an MCP or ZAP download or the registry times out. Both images
use GitHub Container Registry for that run only.

Keep port `7456` available. Start [optional demo applications](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#optional-demo-applications)
separately before using examples that require them.

For an existing scanner, reuse its directory, settings and data volume.
If the version differs, setup stops. Choose a separate installation or
follow the upgrade instructions for the selected
[scanner release](https://github.com/dtkmn/mcp-zap-server/releases).
Separate installations still need the same host ports by default. Run only
one standard stack at a time.
You can still request status through an existing MCP connection.

## Use In Codex

- **Codex CLI** — Run `codex`, confirm **MCP ZAP Connect** is enabled in
  `/plugins`, then select `setup-local-scanner` in `/skills`. Press Enter to
  send the selected skill. No extra prompt is required.
- **Codex desktop** — Open **Plugins → MCP ZAP Connect**, confirm it is enabled,
  select **Try now** and send the setup request in a local chat. If the skill
  is missing, restart the app and open a new local chat.

If you have a development checkout, you can add this to the skill before sending.

```text
Install v0.20.0 separately in ~/mcp-zap-local. Leave my development checkout
untouched. Verify with zap_passive_scan_status only. Do not run a scan.
```

If Codex blocks the GitHub release check or Docker socket access, review the
specific request (`/permissions` shows settings when available) without granting
blanket access, changing policy or skipping verification.

Setup is complete when `zap_passive_scan_status` returns through the newly
registered connection in Codex. If the tool is missing after registration,
follow the prompt for your client.

- **CLI** — Exit Codex, run `codex resume` in the same directory, select this
  setup conversation and type `continue` to retry the status call.
- **Desktop** — Select **Restart** in **Settings → MCP servers** and reply
  `continue` in the setup conversation.

The skill preserves unrelated settings and keeps keys in private local
configuration. Scanning requires a separate request identifying your authorized
target and intended workflow. The packaged local client uses the `*` grant,
which covers active scans, authentication setup and API imports. Run only the
requested workflow.
Fresh personal setup also lets you ask
the client to release a tracking-lost job once you have verified the original
scan stopped. Reconnecting to an existing installation preserves its grants.
See [Quick-Start Permissions](https://danieltse.org/mcp-zap-server/getting-started/tool-scope-authorization/#quick-start-permissions)
for optional per-client restrictions. Crawling still sends target traffic.
See the [first-report guide](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#3-generate-your-first-report)
for the first demo scan after setup.

## Check Readiness Before A Crawl Or Scan

For each new scan workflow, select **scan-local-target** from Codex's `/skills`,
invoke `/scan-local-target` in Cursor, invoke
`/mcp-zap-connect:scan-local-target` in Claude Code, or select
`scan-local-target` in Antigravity. Supply your authorized target
and intended workflow. For example:

```text
Check my existing local scanner and this client's connection before starting.
If recovery is needed, explain the required action and wait for my approval.
Run only an HTTP crawl against http://juice-shop:3000, wait for passive
analysis, summarize this target's findings, and return its complete HTML report.
Do not start an active attack or change client settings or target restrictions.
```

Starting with version 0.18.0 of the plugin, you can request a crawl in plain language:

| Ask the agent | What it runs |
| --- | --- |
| “Crawl this site.” | One HTTP Spider crawl of the authorized URL. |
| “Crawl this site thoroughly.” | An HTTP Spider crawl, then a Client Spider crawl of the same URL to explore pages rendered by JavaScript. The browser pass starts only after the HTTP pass confirms success. |

You can also request just HTTP, Client Spider or AJAX Spider. A thorough crawl
uses two operations. If you stop the first one or its outcome is uncertain,
the agent does not start the second one. For an authenticated site, each pass
needs a compatible authorized session. Neither example starts an active scan.

The skill runs `./bin/scanner-readiness.sh` from the selected scanner checkout,
then verifies the selected connection with one native passive-status call. If
Docker is unavailable, the scanner is stopped, ownership conflicts or
authentication fails, it stops before starting the requested workflow and
explains recovery. Starting Docker or the scanner requires your approval;
credentials and client settings are preserved. Recovery does not change Docker's
startup-at-login settings. After a successful approved recovery, the skill
rechecks readiness and resumes only your original request.

The agent runs these checks when you invoke the skill. The plugin cannot
intercept calls sent directly to a separately configured MCP server. Invoke
the scan skill to use this flow. A pure status-only request goes directly to
the selected client's status tool without setup or recovery.

## Claude Code Local Preview

Claude Code uses `.claude-plugin/plugin.json` in this plugin folder and the
same `skills/setup-local-scanner/SKILL.md` as Codex and Cursor. No MCP server is
bundled: the skill first checks the existing scanner's readiness, then configures
Claude's separate authenticated connection. Read Anthropic's
[plugin documentation](https://code.claude.com/docs/en/plugins) for supported
versions and client policy requirements. This flow requires local Claude Code;
Claude web chat and cloud coding sessions cannot reach your Mac's loopback server.

### Load From The Local Checkout

Check `claude --version` first. If it is unavailable, follow the official
[Claude Code setup instructions](https://code.claude.com/docs/en/setup) before
continuing. From the repository root, validate the plugin and marketplace, then
load the plugin for a local session:

```bash
claude plugin validate ./plugins/mcp-zap-connect
claude plugin validate .
claude --plugin-dir ./plugins/mcp-zap-connect
```

For a session in another project, pass the absolute path to the plugin folder
instead. Session loading does not register a marketplace or install the plugin
permanently. Inside Claude Code, invoke:

```text
/mcp-zap-connect:setup-local-scanner
```

Then ask:

```text
Set up MCP ZAP Server in Claude Code using Docker Compose.
Reuse any existing scanner installation and preserve my Codex and Cursor settings.
Verify the connection by calling zap_passive_scan_status through the scanner you
just registered. If the tool is missing, ask me to type /reload-plugins in this
same chat and wait for me to say “continue”. Then retry the status check.
Finish setup only after it returns the status. Do not run a scan.
```

The skill reuses healthy containers and existing API keys, checks for conflicting
Claude definitions and preserves unrelated settings and permissions. It uses an
HTTP entry with `type: "http"` in private Claude configuration, normally
`~/.claude.json`. It does not put credentials into shared `.mcp.json` files or
command arguments. If `CLAUDE_CONFIG_DIR` is set, use that active profile's global
configuration rather than creating a second default profile.

If the status tool is still missing after the reload, use `/mcp` to inspect the
selected scanner connection. You can also exit and run `claude --continue` in
the same directory to resume this conversation and retry the status check.
See [Claude Code MCP scopes and configuration](https://code.claude.com/docs/en/mcp).

### Install From A Marketplace

Install from the tagged GitHub marketplace.

```bash
claude plugin marketplace add 'dtkmn/mcp-zap-server#v0.20.0'
claude plugin install mcp-zap-connect@mcp-zap-connect --scope user
```

This selects plugin `0.20.0`. Its setup skill verifies the `v0.20.0` checkout
and scanner image. See the
[Claude Code ref syntax](https://code.claude.com/docs/en/plugins/cli-reference#plugin-marketplace-add).

For deliberate development from a local checkout instead, register that
checkout's root and install its plugin:

```bash
claude plugin marketplace add /absolute/path/to/mcp-zap-server
claude plugin install mcp-zap-connect@mcp-zap-connect --scope user
```

The local path uses the files in that checkout, including local edits.
Use the tagged marketplace above to pin a release.

The marketplace index at repository-root `.claude-plugin/marketplace.json`
points to this existing plugin folder. These commands describe distribution
through the project's own marketplace; they do not imply an Anthropic directory
listing.

## Updates

Plugin updates and scanner upgrades are separate decisions. Keep the existing
marketplace identity, selected scanner version, credentials, reports and client
settings. Do not uninstall a marketplace as an update shortcut: clients can
remove its installed plugins and saved plugin data.

1. Choose a published release and read its plugin/scanner compatibility notes.
   A pinned tag does not automatically advance to the next release when refreshed.
2. Follow [Select a Different Release for an Existing Marketplace](#select-a-different-release-for-an-existing-marketplace)
   to change the release ref and update MCP ZAP Connect in your client.
3. Reload the client when required and verify the selected marketplace ref and
   installed plugin version. A successful catalog refresh alone does not prove
   the installed files changed.
4. Reconnect to the existing scanner and check status. If setup compatibility
   differs, report it and plan the scanner upgrade separately; do not change
   its image, checkout or credentials automatically.

All four client manifests use the repository release version from
`build.gradle`, without the tag's leading `v`. Each repository release advances
the plugin version too, including server-only releases. A plugin-only fix ships
in a new repository release. Claude Code uses the manifest version for updates,
so changed files must not reuse a published version. See [Claude Code version management](https://code.claude.com/docs/en/plugins/host-marketplace#release-a-new-version).

Updating the plugin leaves your existing scanner in place. To upgrade the scanner as well,
follow the upgrade instructions for the selected [scanner release](https://github.com/dtkmn/mcp-zap-server/releases).

### Select a Different Release for an Existing Marketplace

Back up the client's private configuration first. Choose the
[release matching your scanner](#versions-and-release-pins).
Preserve unrelated entries, permissions and plugin enabled states. Managed or
project settings can override user configuration. Resolve those through the
deployment's existing administration process.

For **Codex**, update only `ref` in the existing marketplace table in its
effective user `config.toml` (normally `~/.codex/config.toml`, or the configured
Codex home). Retain its existing `source`, `source_type` and any other fields:

```toml
[marketplaces.mcp-zap-local-preview]
source_type = "git"
source = "https://github.com/dtkmn/mcp-zap-server.git"
ref = "v0.20.0"
```

Merge this into the existing table, then refresh that marketplace:

```bash
codex plugin marketplace upgrade mcp-zap-local-preview
```

See the [Codex marketplace configuration fields](https://learn.chatgpt.com/docs/config-file/config-reference).

For **Claude Code**, declare the selected ref in its private user settings
(normally `~/.claude/settings.json`, respecting any `CLAUDE_CONFIG_DIR`). This
is plugin configuration, not the scanner's MCP credential entry. Merge only
the named marketplace into `extraKnownMarketplaces`:

```json
{
  "extraKnownMarketplaces": {
    "mcp-zap-connect": {
      "source": {
        "source": "github",
        "repo": "dtkmn/mcp-zap-server",
        "ref": "v0.20.0"
      }
    }
  }
}
```

If it already has an equivalent `git` source, preserve that source object and
change only its `ref`. Keep other marketplace fields and all unrelated
settings. See [Claude Code marketplace source settings](https://code.claude.com/docs/en/plugins/marketplace-reference#source-objects-in-settings).
After selecting the ref, register the same marketplace at its new tag, refresh it,
and update the installed plugin. For an existing user-scoped installation, run:

```bash
claude plugin marketplace add 'dtkmn/mcp-zap-server#v0.20.0' --scope user
claude plugin marketplace update mcp-zap-connect
claude plugin update mcp-zap-connect@mcp-zap-connect --scope user
```

The first command refreshes the cached source for the existing marketplace.
Editing the ref alone can leave Claude Code unable to find the marketplace during
the update. Reload if prompted and verify the installed plugin version before setup.

<a id="cursor-preview-reference"></a>

## Cursor Desktop Free

Use a local Cursor Agent chat on the scanner's machine. Free accounts require
available Agent allowance; MCP access does not bypass model usage limits.

### Install From GitHub (Zero Manual Checkout)

Cursor can import the plugin marketplace directly from GitHub using the
repository-root `.cursor-plugin/marketplace.json` without cloning this
repository manually:

- **Cursor Desktop UI:** Open **Customize → Plugins → Browse Marketplace**,
  select **Add Marketplace → Import from GitHub**, and enter
  `https://github.com/dtkmn/mcp-zap-server`. Install **MCP ZAP Connect**, then
  check **Customize → Skills** for `setup-local-scanner` and `scan-local-target`.
- **Cursor Agent CLI:** Run `cursor-agent`, type `/plugin`, add the GitHub
  marketplace source under the **Marketplace** tab, and install **MCP ZAP Connect**.

If your Cursor build or organization policy shows an empty catalog for remote
GitHub imports, use the local copy route below instead.

### Cursor Local Preview

Copy the plugin from the checkout matching your scanner. Cursor's [local development instructions](https://cursor.com/docs/plugins#test-plugins-locally)
describe copying the complete `plugins/mcp-zap-connect` folder, including hidden
files, into `~/.cursor/plugins/local/mcp-zap-connect`. Preserve any existing copy.
Use **Developer: Reload Window**, check **Customize → Skills**, then invoke
`/setup-local-scanner` in a local Agent chat. Local imports must be allowed by
your policy; an installed marketplace plugin with the same name takes precedence.

After setup, follow the
[first-report guide](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#3-generate-your-first-report)
for the demo crawl and complete report.

### Cursor Import Limitations

Cursor repository imports use the repository-root
`.cursor-plugin/marketplace.json` to locate this folder and its
`.cursor-plugin/plugin.json` for Cursor metadata. The portable `plugin.json`
retains Codex metadata; both clients use the same `skills/` directory. Keep the
shared name, version and description aligned across all three client manifests.

If **From Local Repository**, **Import from Disk**, or **From GitHub Repository**
shows an empty catalogue, use the [local preview folder](#cursor-local-preview)
route above. Check **Customize → Skills** for `setup-local-scanner` and
`scan-local-target` before requesting setup or a new scan workflow.

### Cursor Connection Checks

For the Cursor preview, invoke `/setup-local-scanner` with:

```text
Set up MCP ZAP Server in Cursor using Docker Compose.
Reuse any existing installation and preserve my Codex and Claude settings.
Verify with a status call only; do not run a scan.
```

After a Docker restart in Cursor, open the scanner under **Customize → MCPs**,
select **Reload** if reconnection is needed, then verify with the status call.
Invoke `/scan-local-target` for each separately requested crawl or scan after
setup succeeds, following the
[first-report guide](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#3-generate-your-first-report).

## Antigravity Local Preview

Antigravity reads `.antigravity-plugin/plugin.json` directly inside this plugin
folder alongside the shared `skills/`, `scripts/`, and `assets/icon.svg`, keeping
the root `plugin.json` strictly compliant with the Agent Plugins 1.0 schema used
by Codex.

### Install From A Local Checkout

From the root of a matching checkout, install via the `agy` CLI (which copies
into `~/.gemini/config/plugins/mcp-zap-connect` and syncs across the Antigravity
App, CLI, and IDE) or copy the folder manually.

```bash
# Validate and install with the Antigravity CLI
agy plugin validate ./plugins/mcp-zap-connect
agy plugin install ./plugins/mcp-zap-connect
agy plugin list
```

If `agy` is unavailable, copy the plugin directory directly (rerun the same
commands to update an existing copy):

```bash
plugin_dir="$HOME/.gemini/config/plugins/mcp-zap-connect"
# For a workspace install, set plugin_dir to that workspace's plugin directory instead:
# plugin_dir="/path/to/your/workspace/.agents/plugins/mcp-zap-connect"

mkdir -p "$plugin_dir" && cp -R ./plugins/mcp-zap-connect/. "$plugin_dir/"
```

*(Once published to the Antigravity Marketplace or a root-level plugin mirror
repository, Antigravity also supports zero-checkout installation via
**Plugins → Marketplace** or `agy plugin install <url-or-plugin>`.)*

### Use In Antigravity

Confirm **MCP ZAP Connect** is enabled under **Plugins → Installed** (or via
`agy plugin list`), then run `/setup-local-scanner` or send:

```text
Set up MCP ZAP locally in Antigravity using Docker Compose.
Reuse any existing scanner installation and preserve my Codex, Cursor and Claude settings.
Verify with zap_passive_scan_status only; do not run a scan.
```

The setup skill merges the authenticated Streamable HTTP entry into
`~/.gemini/config/mcp_config.json` (using `url` and `headers` containing
`X-API-Key`; it never edits `~/.gemini/config/config.json`). Refresh or inspect
active tools under **Additional Options (`...`) > MCP Servers** (or `/mcp` in
`agy`), then confirm `zap_passive_scan_status` succeeds. For later crawls or
scans, invoke `/scan-local-target` with your authorized target and workflow.

## Privacy, terms, support and license

Settings, keys and reports remain in your installation; prompts and MCP results
are processed by your AI provider. Read the
[privacy policy](https://danieltse.org/mcp-zap-server/getting-started/mcp-zap-connect-privacy/).
The [terms of service](https://danieltse.org/mcp-zap-server/getting-started/mcp-zap-connect-terms/)
explain local use, authorized scanning, third-party services and community support.
Report problems through [GitHub issues](https://github.com/dtkmn/mcp-zap-server/issues)
with versions and a redacted error. Do not include keys, private configuration
or sensitive reports.

Licensed under [Apache-2.0](./LICENSE). This independent project is not affiliated
with or endorsed by ZAP, OpenAI, Cursor, Anthropic or Google.
