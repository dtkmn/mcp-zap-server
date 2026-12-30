# MCP ZAP Connect for Claude Desktop

This checkout targets **version 0.20.0** of the macOS Claude Desktop MCP
Bundle (`.mcpb`). It gives Claude local prerequisite, setup and readiness tools,
then connects to the existing MCP ZAP Server tools over authenticated local HTTP.
The setup tools remain available when the scanner is offline.

Before downloading, check that [GitHub Releases](https://github.com/dtkmn/mcp-zap-server/releases)
lists the four v0.20.0 assets and [Docker Hub](https://hub.docker.com/r/dtkmn/mcp-zap-server/tags)
lists the matching scanner image for your platform. Until both are available,
keep using the [v0.19.0 bundle and guide](https://github.com/dtkmn/mcp-zap-server/releases/tag/v0.19.0)
with the v0.19.0 scanner. For a source build, run `./dev.sh` from a separate
clean checkout and connect an MCP client manually. Keep the extension's
**Scanner directory** separate from that checkout.

New users should follow the [download, setup and first-scan guide](./SETUP.md).
It covers Claude Desktop Free, Docker Desktop, extension installation, two chat
prompts, and the first demo report. No repository checkout or host Node/npm is
required to use a published bundle.

Install the `.mcpb` in Claude Desktop. For Claude Code, use the
[Claude Code skills plugin](https://github.com/dtkmn/mcp-zap-server/blob/main/plugins/mcp-zap-connect/README.md#claude-code-local-preview).
Starting with `0.18.0`, the Desktop bundle, Codex and Claude Code plugins, and scanner use the same release number.

## Install the local preview

If your Team or Enterprise workspace enforces a desktop extension allowlist,
Claude blocks manual `.mcpb` installs. Ask a workspace owner to add MCP ZAP
Connect to your organization's extension directory. Install it there, then
continue with step 3 below. [Anthropic's extension allowlist guide](https://support.claude.com/en/articles/12592343-enabling-and-using-the-desktop-extension-allowlist)

1. Download the `.mcpb` bundle, setup guide and both `.sha256` files from
   the same [scanner release](https://github.com/dtkmn/mcp-zap-server/releases).
   Follow the [download instructions](./SETUP.md#1-get-the-extension) to
   select the matching files and verify both checksums before installation.
2. In Claude Desktop, open **Settings → Desktop app** and select **Manage** beside
   **Extensions** (or **Settings → Extensions** in older layouts). Under
   **Advanced settings**, find **Extension Developer**, select **Install Extension**
   and choose the `.mcpb` file. Review the extension and complete the installation prompts.
3. Leave **Scanner directory** and **Scanner API key override** blank for the
   normal setup. The connector detects an existing Docker installation and reads
   its effective credential privately. You do not need to copy an API key into a
   chat, terminal command or another client's configuration.
4. Start a local Claude Desktop chat with the extension enabled. Use one of the
   prompts below.

An explicit scanner directory, when needed, must be an absolute path owned by
you. The optional API-key override must match the selected scanner; sensitive
extension configuration is handled by Claude Desktop. Do not enter target website
passwords or unrelated credentials in either field.

Installing the extension starts its local connector, but does not authorize
scanner setup, Docker startup or a scan. Users do not need to install Node.js or
npm: the Node extension uses Claude Desktop's bundled runtime. The bundle
requires Node.js `>=20.18.1`.

If the extension is installed but a tool call stalls or its approval prompt does
not appear, fully quit and reopen Claude Desktop, then retry one status-only
request in a new chat. Restarting is a troubleshooting step, not a required
installation step.

## Ask Claude to set up the scanner

Send this as one message, so the preservation and verification constraints apply
from the beginning:

```text
Help me set up or reconnect my local MCP ZAP scanner using this extension.
Check prerequisites first and explain any required changes before asking for approval.
Reuse any healthy existing scanner without starting, restarting or recreating its containers.
Preserve its keys, reports, target restrictions, and all Codex and Cursor settings.
Only call scanner_setup with confirm=true after I have requested and approved setup.
If setup returns SCANNER_STARTED, report success and stop. Setup already checked
the scanner's passive status.
If setup returns SCANNER_REUSED, call zap_passive_scan_status once, then stop.
Do not crawl, scan, wait for passive analysis, or generate reports.
```

When Claude asks to run **Scanner check prerequisites**, choose **Allow once**.
Review the proposed changes and approve setup in chat if you want to proceed.
When Claude asks to run **Scanner setup**, choose **Allow once** again.

Claude uses these local tools during setup and verification.

| Tool | Purpose |
| --- | --- |
| `scanner_check_prerequisites` | Check required software, Docker access and existing scanner ownership without changing the installation. |
| `scanner_setup` | After your explicit setup request and approval, call with `{"confirm":true}` to reuse a healthy scanner or prepare and start the standard release stack. |
| `scanner_check_readiness` | Run the extension’s bundled doctor against the local installation. It does not start containers or call a scanner tool. |

After you approve a fresh installation, setup checks for the pinned scanner
image locally and pulls it only if missing. If Docker cannot obtain the image,
setup returns `SCANNER_IMAGE_UNAVAILABLE` before creating the installation
directory. Check release availability and Docker access before approving another attempt.

Setup copies the packaged Compose file, environment template and scripts to
the private `~/.mcp-zap-server` directory. The v0.20.0 stack uses PostgreSQL
for jobs and history. Keep the original volume, workspace and private `.env`.
The extension reuses healthy installations without replacing settings or keys.

Fresh setup publishes only port `7456`. Optional
[demo applications](https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/#optional-demo-applications)
start separately. Run any demo commands from the selected scanner directory.

A fresh installation generates new scanner credentials. Preserving Codex/Cursor
settings does not reconnect those clients if they still hold another
installation's key. Reuse or restore their original scanner to retain those
connections without editing their settings; handle any credential migration
separately and explicitly.

Docker and the required host utilities still need to be available. If Docker is
missing, follow the [official Docker Desktop installation instructions](https://docs.docker.com/desktop/setup/install/mac-install/).
This preview uses the local Docker CLI to establish installation ownership and
read its effective key when connecting. The optional key field does not bypass
that requirement. The connector negotiates the MCP protocol with the scanner automatically.
Complete downloads, installation, license acceptance, sign-in and operating-system
permission prompts yourself as required. The extension does not silently install
software, approve OS prompts or bypass security controls. After resolving a
prerequisite, ask Claude to check it again before continuing.

For a healthy scanner, the extension runs its bundled doctor against the
verified installation. It leaves the installed scripts untouched, so you can
check readiness even if those scripts are from an earlier release.

Before starting or resuming a scanner, the extension verifies both installed
scripts and the Compose file against its packaged copies. If you see
`SCRIPT_MISMATCH` or `START_MANUALLY`, review the differences and follow
the installation's own startup instructions. Keep your settings and keys,
then ask Claude to check readiness again.

## Readiness Before A Crawl Or Scan

The connector checks readiness before forwarding a new crawl or scan start. If
Docker or the scanner is unavailable, it returns the blocker and recovery
guidance without forwarding that start request. It does not start Docker,
recover containers, generate credentials or change any client settings
automatically. A successful installation or earlier scan does not replace this
current-state check.

Ask Claude to run `scanner_check_readiness` and verify this connection with
`zap_passive_scan_status` before each new workflow. If Docker is stopped, open
the existing Docker application and wait for its engine, then recheck. If the
standard installation's containers are stopped or removed but its private
settings remain intact, review and approve `scanner_setup` with `confirm=true`
to start that same installation. The existing bootstrap may obtain missing
published images; it preserves keys and reports. Do not use recovery to create
a replacement installation or rotate credentials.

Ownership, port, Docker-context, configuration or credential conflicts require
diagnosis before recovery. Customized installations may need their documented
manual startup. After the identified repair, recheck readiness and the native
status, then resume only the original target and requested workflow. Preserve
Docker login-startup preferences, scanner restrictions and all client settings.

If a mutating start request fails after forwarding, do not automatically retry
it: the scanner may have accepted it before the connection failed. Establish
its current state before another start. A pure status-only request remains a
direct status call and does not trigger setup or recovery.

## Check an existing connection only

If your scanner is already running, send:

```text
Call zap_passive_scan_status through MCP ZAP Connect once with empty arguments, then stop.
This is a status-only request. Do not call scanner_setup, start or restart containers,
crawl, scan, wait for passive analysis, or generate reports.
Preserve my scanner and all client settings.
```

The connector forwards the scanner's available tools after connecting, including
`zap_passive_scan_status`. Those additional tools are for separately requested
work; exposing them is not permission to use them. A successful passive-status
response through Claude Desktop verifies that connection without starting a
scan. Missing credentials, unavailable tools or an authentication error leave
verification incomplete.

## Build and check the bundle

These commands are for developers with Node.js `>=20.18.1` and npm, run from
`packaging/claude-desktop`:

```bash
npm ci --ignore-scripts --no-audit --no-fund
npm test
npm run build
```

The build stages an explicit set of connector files, production dependencies and
scanner resources. It includes the public `.env.example` template, not a real
`.env`, credentials, scanner workspaces or reports. The scanner resources come
from this checkout; source hashes are included in the bundle. Building this
preview does not publish a release or rebuild the scanner images.

The four asset filenames use the repository release number from `build.gradle`.
Use that number in the Desktop manifest, package and lockfile. A change to the
bundle ships in a new repository release. For the older scanner `v0.17.1`, use
its original connector `0.1.0`.

Fresh installs use the bundled `.env.example` and Compose configuration
with `dtkmn/mcp-zap-server:v0.20.0` from Docker Hub. Existing installations
retain their own settings and selected image.

The output is:

```text
../../build/claude-desktop/mcp-zap-connect-claude-desktop-0.20.0.mcpb
../../build/claude-desktop/mcp-zap-connect-claude-desktop-0.20.0.mcpb.sha256
../../build/claude-desktop/mcp-zap-connect-claude-desktop-0.20.0-setup.md
../../build/claude-desktop/mcp-zap-connect-claude-desktop-0.20.0-setup.md.sha256
```

The setup guide is also inside the MCPB. The build checks package, manifest and
lockfile versions before packaging, then verifies the actual archive contains
the matching guide and unchanged shared scanner resources.

Zod is pinned to `4.6.7` across the runtime SDK and build dependency graph to
address `SNYK-JS-ZOD-20510278`. The explicit override is needed because MCPB
`2.1.2` still declares Zod 3. Tests cover the SDK's bounded-array parser and
the builder's manifest/record validation, packing and unpacking with Zod 4.
The build rejects affected Zod resolutions and checks the actual archive's
runtime version. Keep the override until the build tool supports a patched
dependency without it.

The build-only `tmp` dependency is overridden to `0.2.7` to address the path
traversal and symbolic-link advisories in older releases, including the
non-string path bypass in `0.2.6`. MCPB `2.1.2` still pulls an old `tmp` through
its editor prompt dependency. Tests check the resolved editor dependency,
hostile path options, and normal temporary-file read/write/cleanup behavior.
The build rejects affected root or nested lock resolutions and checks the
embedded archive lockfile. `tmp` and the builder CLI are excluded from the
production runtime.

## Prepare downloads for a normal scanner release

Use the **Claude Desktop MCPB** workflow. It builds preview assets automatically
only on relevant pushes to `main`, and can also be dispatched manually for an
explicit build or draft-release preparation. Ordinary CI runs connector and
security regression tests on dev pushes and pull requests without building
distribution assets. With no draft tag, the packaging workflow produces
maintainer-only Actions artifacts; those expire and are not the public download
route.

**Save a draft; do not publish after creating the tag.** Release packaging happens
before publication through the manual draft-release flow below. Publishing an
immutable release is not a packaging trigger; all assets must already be
attached when the user publishes it. Follow the
[scanner publishing procedure](../../docs/releases/PUBLISHING.md), including its
downloaded-file preflight immediately before publication.

Maintainers prepare the assets before publishing the normal scanner release:

1. Include the reviewed connector source and guide in the next normal scanner
   release commit on `main`. Set the Desktop package and plugin versions to the scanner version in
   `build.gradle`. Follow the [pre-tag check](https://danieltse.org/mcp-zap-server/releases/publishing/#1-create-the-tag-and-save-a-draft)
   to verify the intended tag against that commit.
2. Create the normal scanner tag, such as `v0.20.0`, and a **draft** GitHub
   release for that existing tag in this repository. The usual scanner
   prerelease tags are also supported; a stable release does not need to be
   marked as a prerelease merely because its connector is a macOS preview.
3. Dispatch **Claude Desktop MCPB** from `main`, setting `draft_release_tag` to
   that scanner tag. The workflow checks out the tag's source, requires the
   commit to be reachable from `main`, and validates that the scanner
   `build.gradle` version matches the tag. For releases starting with `v0.18.0`, it also checks the connector
   version against the scanner before building the MCPB.
4. Verify that the existing draft contains all four matching assets:

   ```text
   mcp-zap-connect-claude-desktop-0.20.0.mcpb
   mcp-zap-connect-claude-desktop-0.20.0.mcpb.sha256
   mcp-zap-connect-claude-desktop-0.20.0-setup.md
   mcp-zap-connect-claude-desktop-0.20.0-setup.md.sha256
   ```

   For later releases, substitute the repository version in all four filenames. Review the guide, check
   both downloaded checksums, and document user-relevant compatibility
   requirements and limitations in the normal scanner release notes. Keep
   internal validation records private. The workflow requires an existing mutable
   draft and refuses to overwrite assets; it does not create or publish a
   release. Resolve missing or conflicting assets while the release is still
   a draft before proceeding.
   A failed run can leave some files attached. Inspect the draft and remove
   conflicting files yourself before retrying; the workflow does no automatic
   cleanup or replacement.
5. Run the read-only preflight from the repository root with the approved full
   commit SHA; it must report `PASS`:

   ```bash
   python3 scripts/verify-release-draft.py --tag v0.20.0 --commit APPROVED_FULL_COMMIT_SHA
   ```

   It checks the existing mutable draft, tag/source/version and all four
   downloaded files and their checksums. Any `STOP` blocks publication. A passed
   build or an Actions artifact alone does not satisfy this gate.
6. Publish the normal scanner release only after reviewing all four assets and
   passing the preflight immediately beforehand. Use the guarded publication
   command in the [publishing procedure](../../docs/releases/PUBLISHING.md#4-publish-only-through-the-successful-preflight).
   Publication then triggers the existing scanner Docker release workflow.
   That workflow requires all four expected assets to be nonempty and uploaded
   before building images; this check does not validate downloaded bytes and
   cannot repair an incomplete release after immutable publication.
   Verify that workflow's image publication separately before claiming that
   the scanner images are available.

All four assets must be attached **before publication** because published
immutable releases cannot receive new assets. Use the normal scanner tag;
do not create `claude-desktop-v*` tags, separate plugin releases or another
repository for these downloads.

After publication, link users to that specific normal release and its asset
URLs. Do not promise `/releases/latest/download` until the published latest
release actually contains the expected assets; a prerelease does not become
the repository's latest stable release. Confirm the public downloaded checksums
before claiming distribution is complete. Local package tests do not establish
that GitHub attached the files or that public downloads work.

## Remove the extension

Remove MCP ZAP Connect through Claude Desktop's **Settings → Extensions**.
Removing the extension does not stop or delete the scanner, its private settings,
workspace or reports, and does not remove Codex or Cursor connections. Manage the
scanner separately through its existing installation when you want to stop or
remove it.

For support, share the extension and Claude Desktop versions and a redacted
description of the failing step in [GitHub issues](https://github.com/dtkmn/mcp-zap-server/issues).
Do not upload keys, `.env`, client configuration, raw private logs or sensitive
reports. The project is licensed under [Apache-2.0](https://github.com/dtkmn/mcp-zap-server/blob/main/LICENSE) and is not
affiliated with or endorsed by Anthropic, OpenAI, Cursor or ZAP.
