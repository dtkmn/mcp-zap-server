# Privacy Policy For MCP ZAP Connect

Updated 2 January 2027. This policy covers MCP ZAP Connect, maintained
by [Daniel Tse](https://github.com/dtkmn), and the local setup it guides. The plugin
contains setup instructions. The maintainer does not operate a hosted scanner
or collect setup telemetry through this plugin. Setup does not transmit local
credentials or reports to the maintainer. Support receives only information
you choose to submit. Do not include credentials or sensitive reports.

**Local data and purpose.** Setup checks installation paths, software versions,
container state and configuration to start and connect your scanner. API keys are
generated or reused locally for authentication and stored in private local
settings. Keep them out of chat and support reports. Settings, local
logs, configuration backups and any subsequently generated scan reports remain
in your installation. The v0.20.0 local stack stores jobs, history, prepared
authentication references and eligible saved reports in PostgreSQL. Treat
database backups and the private settings file as sensitive. Setup checks
status through MCP. Scanning requires a separate request. Scan data can contain URLs, HTTP traffic, application content
and findings from your chosen targets.

**Recipients and network access.** In v0.19.0 and v0.20.0, the plugin looks up
its release tag at `api.github.com` on the first release check. After verification
it stores the public commit ID in the user's cache. Checks for the same release
use that record locally until it is removed. Version `0.18.0` checks GitHub
before setup, recovery, or a new guided scan. The GitHub request contains the
public repository name and release tag. The checkout path, scanner credentials
and scan target stay out of that request. Setup downloads project files, container images
and any required ZAP add-ons from their publishers and hosting services. Those
services receive ordinary network request information, such as your IP address
and requested resource, under their own policies. An authorized scan sends
requests to your chosen targets. Your AI client/provider processes prompts,
selected command output and MCP responses under its own data policies. A report
retrieved through MCP can therefore reach that provider. Local storage does not
mean that information returned to an AI client stays on your machine. Review
your provider's settings before using sensitive targets or reports.

**Retention and controls.** In v0.20.0 the scanner automatically saves
eligible active-scan JSON on fresh PostgreSQL installations. Existing schemas
start with saving off. Saved JSON expires after seven days by default.
[Report settings](https://danieltse.org/mcp-zap-server/scanning/findings-and-reports/#storage-settings)
control saving and retention. The default 180-day
[history cleanup](https://danieltse.org/mcp-zap-server/operations/scan-history-ledger/#retention-and-export)
applies to ledger entries. Completed queue records and their duplicate-submission
keys have no automatic expiry. Report files and separate backups have their
own retention policies.

Stopping containers or uninstalling the plugin leaves local storage and
client registrations in place. To stop using the installation, stop its
containers and remove the connection from your MCP client. Review your
retention obligations before deleting settings, volumes, report files or
backups. Your AI provider and download services control how long they keep
the data they receive.

**Support information.** Information you submit in
[GitHub issues](https://github.com/dtkmn/mcp-zap-server/issues), including your
GitHub identity, versions and description, is public and used to investigate the
reported problem. Its retention and deletion controls follow GitHub's policies;
deletion cannot recall copies others have made. Share only redacted diagnostics.
For security concerns, use the project's
[private vulnerability reporting process](https://github.com/dtkmn/mcp-zap-server/security/policy).
Use GitHub issues for non-sensitive questions about this policy.
