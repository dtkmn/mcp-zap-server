# Install MCP ZAP Server for MCP clients

**v0.20.0 requires PostgreSQL 16 or later and the matching ZAP companion.**
Use [Docker Compose](#install-locally) for a self-contained local deployment.
Choose the [standalone OCI image](#standalone-oci-image-with-external-zap)
only if you administer both dependencies separately.

Check [GitHub Releases](https://github.com/dtkmn/mcp-zap-server/releases)
and your container registry for the matching tag and platform. Until both
are available, use a separate [source build](CONTRIBUTING.md#local-stack)
or stay on the [v0.19.0 installation instructions](https://github.com/dtkmn/mcp-zap-server/blob/v0.19.0/llms-install.md).
Keep the scanner, client package and installation files on the same version.

**Before upgrading**, follow the [v0.20.0 upgrade guide](docs/releases/RELEASE_NOTES_0.20.0.md).
Save the final status of legacy direct operations on the old release.
There is no automatic import of SQLite or in-memory jobs. A fresh database
cannot resolve the old IDs. An in-place PostgreSQL upgrade needs the original
records, credentials, signing key, client and workspace.

## What This Server Does

MCP clients connect to an authenticated Streamable HTTP endpoint for authorized
ZAP operations, status, findings, history and reports. Only the MCP server
connects to the managed ZAP API. Keep that API private. Setup and connection
checks require no target traffic.

## Install Locally

Follow [Self-Serve First Run](docs/getting-started/SELF_SERVE_FIRST_RUN.md)
for prerequisites, installation, restart and recovery. With the matching
v0.20.0 release image available, use `./bin/bootstrap-local.sh --start`
from the tagged checkout. For development, use `./dev.sh` from a separate
source checkout. Compose starts PostgreSQL, a one-time bootstrap service,
ZAP and MCP. Bootstrap installs the companion, prepares the database and
binds the writer. A successful bootstrap container exits.

- Preserve the user's existing checkout, private `.env`, project name, keys,
  database volume and workspace. Use a separate directory for a new installation.
  Never use `--force` to recover settings.
- Keep passwords, API keys, signing material, raw configurations and logs out
  of chat and tickets. Change only the requested client connection.
- Verify the connection through the actual client before reporting success.
  Starting a crawl or scan requires a separate authorized request.

## MCP Client Configuration

Configure the selected client for Streamable HTTP at
`http://localhost:7456/mcp` on the Docker host. Send the installation's
`MCP_API_KEY` as `X-API-Key`. In the Registry, the transport header and
server environment input must use the same key. Never send the ZAP key,
database password or Operation ID signing key as a client header.

See the [client setup guide](docs/src/content/docs/getting-started/mcp-client-authentication.md)
for supported configuration formats. A web-only client cannot reach this
loopback endpoint. The [Claude Desktop connector](packaging/claude-desktop/SETUP.md)
adapts the local stdio connection to the authenticated MCP endpoint.

## Standalone OCI Image With External ZAP

The [MCP Registry manifest](.mcp/server.json) offers the same configuration
for GHCR and Docker Hub. Each package starts the MCP process only. Complete
these steps before letting a client launch either package.

1. **Prepare PostgreSQL.** Use a dedicated schema in PostgreSQL 16+.
   Have the migration owner apply the bundled Flyway migrations through
   **V21**, including `beforeMigrate.sql`. Keep separate, non-superuser
   logins without `BYPASSRLS` for migrations, the MCP runtime and the
   companion writer. The Registry sets `SPRING_FLYWAY_ENABLED=false` so
   the restricted runtime does not run migrations.
2. **Prepare ZAP.** Use the matching companion from the MCP image. The
   image's `--install-companion` command installs the add-on and initializes
   or reuses the instance ID when run with the stopped engine's private
   home mounted at `/home/zap/.ZAP`. Keep that home across restarts.
   Give only the companion its dedicated writer credentials. Point both
   MCP and the companion at the same database and schema.
3. **Grant access.** Register the MCP runtime as a reader and bind the
   writer to the UUID in `mcpzap-state/instance-id` in that home.
   Apply the [reader, writer and probe grants](helm/mcp-zap-server/README.md#grant-access-and-bind-the-writer),
   [authentication and import grants](helm/mcp-zap-server/README.md#database-migrations-and-upgrade-commands)
   and [report permissions](docs/src/content/docs/scanning/findings-and-reports.md#postgresql-permissions).
   Report functions are required even when automatic saving is off.
   Keep administrator and migration credentials out of the MCP container.
4. **Restrict the network and storage.** The manifest expects a Docker
   network named `mcp-zap-network`. Restrict the ZAP listener to MCP and
   allow both services to reach PostgreSQL. Network membership alone does
   not enforce that boundary. Do not publish the ZAP or database port.
   Provide the `mcp-zap-wrk` volume at `/zap/wrk` for both services with
   read/write access for UID/GID `1000:1000`. Preserve this volume for
   file reports. Keep the ZAP home separate from the report volume.

### Registry inputs

| Input | How to supply it |
| --- | --- |
| `ZAP_SCAN_JOBS_STORE_POSTGRES_URL` | JDBC URL without credentials. The default is `jdbc:postgresql://mcp-zap-postgres:5432/mcp_zap`. |
| `ZAP_SCAN_JOBS_STORE_POSTGRES_USERNAME` and `ZAP_SCAN_JOBS_STORE_POSTGRES_PASSWORD` | Restricted MCP runtime login (default `mcp_runtime`) and its private password. |
| `ZAP_API_URL`, `ZAP_API_PORT` and `ZAP_API_KEY` | Private ZAP host (default `mcp-zap-zap`), port (default `8090`) and the configured server-side key. |
| `MCP_CLIENT_ID` and `MCP_API_KEY` | Client identity (default `default-client`) and a separate private API key. Keep the original identity on upgrade. |
| `MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET` | Required private signing key. For a new deployment, generate 32 random bytes once, encode them as hex and store the value securely. Reuse it on every restart and replica. |

The Registry requires persistent signing. A missing, blank or placeholder
key prevents startup in the supplied configuration. If you previously used `JWT_SECRET` as the signing
key, supply that same signing value via the required private input to
preserve existing IDs. Never generate a new value on each launch. Keep
these inputs in the operator's secret store, outside the repository.

### Equivalent manual launch

Use this example only after preparing the services, volume, private network
and secrets above. It assumes the default hostnames and database name.
Export the four secrets from a protected source. The command passes their
names to Docker and stops before launch if one is missing.

```bash
(
  set -eu
  : "${MCP_API_KEY:?missing MCP API key}"
  : "${ZAP_API_KEY:?missing ZAP API key}"
  : "${ZAP_SCAN_JOBS_STORE_POSTGRES_PASSWORD:?missing runtime password}"
  : "${MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET:?missing persistent signing key}"
  docker run --rm --name mcp-zap-server \
    --network mcp-zap-network --user 1000:1000 \
    -p 127.0.0.1:7456:7456 -v mcp-zap-wrk:/zap/wrk \
    -e SPRING_PROFILES_ACTIVE=postgres -e SPRING_FLYWAY_ENABLED=false \
    -e ZAP_SCAN_JOBS_STORE_POSTGRES_URL="${ZAP_SCAN_JOBS_STORE_POSTGRES_URL:-jdbc:postgresql://mcp-zap-postgres:5432/mcp_zap}" \
    -e ZAP_SCAN_JOBS_STORE_POSTGRES_USERNAME="${ZAP_SCAN_JOBS_STORE_POSTGRES_USERNAME:-mcp_runtime}" \
    -e ZAP_SCAN_JOBS_STORE_POSTGRES_PASSWORD \
    -e ZAP_API_URL="${ZAP_API_URL:-mcp-zap-zap}" -e ZAP_API_PORT="${ZAP_API_PORT:-8090}" -e ZAP_API_KEY \
    -e MCP_SECURITY_MODE=api-key -e MCP_SECURITY_ENABLED=true \
    -e MCP_SECURITY_ALLOW_PLACEHOLDER_API_KEY=false \
    -e MCP_CLIENT_ID="${MCP_CLIENT_ID:-default-client}" -e MCP_API_KEY \
    -e MCP_SERVER_GUIDED_REQUIRE_PERSISTENT_SIGNING=true \
    -e MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET \
    ghcr.io/dtkmn/mcp-zap-server:v0.20.0
)
```

For Docker Hub, substitute `docker.io/dtkmn/mcp-zap-server:v0.20.0`.
Use a private configuration with explicit per-client permissions for shared
access. Review [Quick Start Security](QUICK_START_SECURITY.md) before exposing
MCP beyond the local host.

## Safe First Test

Connect through MCP, refresh `tools/list` and call `zap_passive_scan_status`.
After a restart, use `zap_operation_status` with a known queued Operation ID
from the same client and workspace. A successful status check does not verify
the companion's database writer. If new work reports
`Companion observation writer unavailable`, check the
[instance binding and grants](docs/src/content/docs/operations/scan-queue-retry-policy.md#companion-progress-observations).
Preserve the database and keys during troubleshooting.

## Important Safety Notes

- Use only systems you own or are explicitly authorized to test.
- Keep credentials and sensitive report contents out of diagnostics.
- Review the [production readiness checklist](docs/src/content/docs/operations/production-checklist.md)
  before deploying for other users.
