# MCP ZAP Server Helm Chart

This Helm chart deploys the MCP ZAP Server (Model Context Protocol server for ZAP) on Kubernetes.

## Chart And Image Versions

This chart targets `ghcr.io/dtkmn/mcp-zap-server:v0.20.0`. The MCP server and
companion installer use the same image, even when the installer runs without
an MCP Deployment. Keep older releases on their matching chart.

Before the release image is available, use an image built from the same source
and accessible to each node. Set `mcp.image.repository` and `mcp.image.tag`
to that image. If you preload `mcp-zap-server:dev` on every node, set
`mcp.image.repository=mcp-zap-server`, `mcp.image.tag=dev` and
`mcp.image.pullPolicy=Never`. Verify the image architecture matches the nodes.

**Before upgrading to v0.20.0**, [migrate any ingress-nginx route](#migrate-from-ingress-nginx).
Provision a private ZAP home, the dedicated
PostgreSQL writer Secret and database access for both pods. Apply migrations
through V21, [bind the writer and grant probe access](#grant-access-and-bind-the-writer), and
grant the [report permissions](../../docs/src/content/docs/scanning/findings-and-reports.md#postgresql-permissions).
Use current values when upgrading from a release that disabled the home,
companion or observations. Existing databases stay opted out of automatic
report saving until you [enable it](#postgresql-reports).

**Plan a maintenance window for v0.20.0.** Stop all older MCP workers
sharing the engine or queue before starting the new version. Read the
[upgrade guide](../../docs/releases/RELEASE_NOTES_0.20.0.md) and follow the
[controller replacement procedure](#preserve-launch-ownership-before-replacing-controllers).

Versions `0.17.0` and `0.17.1` keep explicit operator target denies authoritative over local
and private-network allowances. Existing explicit deny lists remain binding;
remove only the restrictions you deliberately intend to lift.

For the behavior and requirements of `v0.16.0`, consult the
[0.16.0 upgrade notes](../../docs/releases/RELEASE_NOTES_0.16.0.md). Follow
[Migrating older clients](../../docs/src/content/docs/getting-started/tool-migration.md)
when adapting an older MCP integration.

Version `0.15.0` adds OpenAPI content import and complete report retrieval through
`zap_report_read_chunk`, corrects HTTP crawl depth, and reapplies mandatory ZAP
outbound settings after delayed startup or engine replacement. Content import
requires the single-writer storage configuration below. Review the
[0.15.0 upgrade notes](../../docs/releases/RELEASE_NOTES_0.15.0.md) before rollout.

Version `0.14.0` removes the legacy API-key property, makes PostgreSQL JWT
revocation fail closed, and corrects the empty-peer MCP ingress policy. Review
custom authentication configuration, upgrade every JWT replica and cleanup
process, and check explicit ingress peers before rollout. There is no new
database migration compared with `v0.13.0`; see the
[0.14.0 upgrade notes](../../docs/releases/RELEASE_NOTES_0.14.0.md).

Client Spider and browser authentication profiles were introduced in `0.13.0`.
Deployments upgrading from `0.12.0` must also upgrade all queue workers before
submitting Client Spider jobs and use a 60000 ms ZAP API read timeout for browser
login; see the [0.13.0 upgrade notes](../../docs/releases/RELEASE_NOTES_0.13.0.md).

Upgrading from `v0.11.1` requires V7/V8
migrations for PostgreSQL scan-job storage. See the [0.12.0 upgrade notes](../../docs/releases/RELEASE_NOTES_0.12.0.md)
for migration, findings snapshot, and timeout changes.

The chart pins ZAP 2.17.1 by its multi-platform digest. **When upgrading a
custom ZAP deployment**, set `zap.image.digest` to your image’s digest
(`sha256:` followed by 64 lowercase hexadecimal characters). The digest takes
precedence over `zap.image.tag`. To select a tag alone, explicitly set
`digest: ""` under `zap.image` or pass `--set-string zap.image.digest=`.
A persistent ZAP profile can still supply newer add-ons than the image contains.

## Architecture

This chart deploys two main components in **separate pods**:

1. **ZAP Proxy Pod** (1 replica, stateful)
   - ZAP security scanner
   - Handles all security scanning operations
   - Persistent storage for scan data
   - Resource-intensive (2-4GB RAM)

2. **MCP Server Pod(s)** (1 replica by default; 2+ require Postgres job state and session affinity)
   - REST API gateway to ZAP
   - Multiple replicas require shared durable state and streamable HTTP affinity
   - Lightweight (512MB-1GB RAM)
   - Auto-scaling is opt-in

The MCP image remains a Java 25 application and uses a distroless Java 25
runtime. It intentionally has no shell, `curl`, or package manager. The chart's
startup, readiness, and liveness checks use Kubernetes-native HTTP/TCP probes; they
do not execute commands inside the container.

## Prerequisites

- Kubernetes 1.36 or later
- Helm 4.3.3 or later, using a [supported Helm and Kubernetes pair](https://helm.sh/docs/topics/version_skew/)
- A private RWO or RWOP volume for the managed ZAP home, plus a workspace volume when using file reports or shared staging
- PostgreSQL 16+ database for shared job queue, history, and companion scan observations

These minimums apply to this chart for both single-instance and multi-replica
installations. Before upgrading from an older release, check `helm version --short`
and the server version in `kubectl version`. For example, Helm 4.3.3 supports
Kubernetes 1.36 and 1.37. Upgrade the cluster or Helm first if necessary.

For an offline compatibility check, pass the target cluster's version to
`helm template`. Replace `1.36.0` and `values.yaml` with your server version
and your installation values. This checks rendering without applying resources.

```sh
helm template mcp-zap ./helm/mcp-zap-server --kube-version 1.36.0 -f values.yaml >/dev/null
```

## Installation

Run the commands below from the repository root. They keep credentials in a
Kubernetes Secret and retain the default single MCP replica.

### Prepare Credentials

For a new local namespace, generate separate credentials:

```bash
kubectl create namespace mcp-zap
kubectl create secret generic mcp-zap-runtime --namespace mcp-zap \
  --from-literal=ZAP_API_KEY="$(openssl rand -hex 32)" \
  --from-literal=MCP_API_KEY="$(openssl rand -hex 32)" \
  --from-literal=JWT_SECRET="$(openssl rand -base64 32)"
```

For an existing environment, have your secret-management pipeline provision
`mcp-zap-runtime` in the release namespace with these three keys. Preserve
existing credentials during upgrades; replacing the signing secret invalidates
existing JWTs. Configure your MCP client with the generated MCP API key through
your normal secret-management process.

### Prepare PostgreSQL

For the local example, run Flyway through V21 as the dedicated migration
owner, including `beforeMigrate.sql` from `helm/mcp-zap-server/files/db/postgresql`.
Verify the migration history before proceeding. The [HA example](#examples)
uses the Helm migration Job instead. Both examples keep MCP disabled until
the database permissions and ZAP registration are in place.

Provision two additional Secrets in the release namespace for the local
example. Use different login roles and the same database and schema.

| Secret | Required keys |
| --- | --- |
| `mcp-zap-database` for MCP | `ZAP_SCAN_JOBS_STORE_POSTGRES_URL`, `ZAP_SCAN_JOBS_STORE_POSTGRES_USERNAME`, `ZAP_SCAN_JOBS_STORE_POSTGRES_PASSWORD` and a persistent `MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET` |
| `mcp-zap-observer` for the companion | `MCPZAP_OBSERVATION_POSTGRES_URL`, `MCPZAP_OBSERVATION_POSTGRES_USERNAME`, `MCPZAP_OBSERVATION_POSTGRES_PASSWORD` |

Give each instance its own writer login and Secret, including when multiple
releases share a namespace. Preserve the signing key and caller mappings on
upgrades. Generate a new key only for a new installation.

Save this example as `postgres-values.yaml` after replacing the example address
and port with the database destinations allowed by your network policy.
It assumes the database has already been migrated.

```yaml
zap:
  config:
    existingSecret:
      name: mcp-zap-runtime
mcp:
  security:
    existingSecret:
      name: mcp-zap-runtime
  zapClient:
    existingSecret:
      name: mcp-zap-runtime
  envFrom:
    - secretRef:
        name: mcp-zap-database
  env:
    - name: SPRING_FLYWAY_ENABLED
      value: "false"
networkPolicy:
  mcp:
    egress:
      extraEgress: &databaseEgress
        - to:
            - ipBlock:
                cidr: 192.0.2.1/32
          ports:
            - protocol: TCP
              port: 5432
  zap:
    egress:
      extraEgress: *databaseEgress
```

### Initialize the managed ZAP home

For a new single-instance release, first install ZAP with MCP disabled.
Use the same image and storage settings in both stages. For a source build,
set `mcp.image.repository` and `mcp.image.tag` in your values file to the
matching build for both the installer and the server. If using a custom
values file, include it in this step too.

```bash
helm install mcp-zap ./helm/mcp-zap-server \
  --namespace mcp-zap \
  --values postgres-values.yaml \
  --set mcp.enabled=false

kubectl logs -n mcp-zap deployment/mcp-zap-mcp-zap-server-zap -c install-companion-addon
```

For custom policies, mount each `.policy` file read-only with `subPath` under
the ZAP home's `policies/` directory (by default `/home/zap/.ZAP/policies`).
Keep the directory writable so ZAP can install its bundled policies.

If the installer reports a permissions error on a reused volume, have the
storage administrator grant the ZAP user (UID 1000 by default) read, write
and traversal access to that directory. Preserve the claim and existing files.
Once MCP is ready, check the policy name and enabled rules with
`zap_scan_policies_list` and `zap_scan_policy_view`.

### Grant access and bind the writer

The installer creates or reuses `mcpzap-state/instance-id` on the private
home volume. Use the `instanceId` UUID logged by `install-companion-addon`.
If the log has expired, an authorized storage administrator can read that
file on the private home volume without modifying it. Confirm the intended
database is at V21. Flyway applies the schema only.

As the migration owner, grant the runtime and companion logins access as
shown below. Replace the example names with the actual PostgreSQL login
names. Both logins need database connection access, `NOSUPERUSER` and
`NOBYPASSRLS`. Keep schema ownership and creation rights with the migrator.

```sql
GRANT USAGE ON SCHEMA public TO mcp_runtime, mcp_zap_observer;
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.scan_jobs,
    public.scan_history_entries TO mcp_runtime;
GRANT SELECT ON TABLE public.scan_engine_observations TO mcp_runtime;
GRANT SELECT, INSERT, UPDATE ON TABLE public.scan_engine_observations TO mcp_zap_observer;
GRANT EXECUTE ON FUNCTION public.mcp_zap_publish_observation_probe(text, text, text) TO mcp_zap_observer;
GRANT EXECUTE ON FUNCTION public.mcp_zap_consume_observation_probe(text, text, text, regclass) TO mcp_runtime;
-- Only for PostgreSQL JWT revocation, including the HA preset.
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.jwt_token_revocation TO mcp_runtime;
```

MCP refuses new queued jobs if the matching companion cannot publish a
one-time check to the same database and schema. Verify the two function
grants, instance binding and writer connection if you see
`Companion observation writer unavailable`. Existing authorized reads remain
available when only the writer is offline. Keep probe table access private
to the migration owner.

Apply the [authentication and import grants](#database-migrations-and-upgrade-commands)
for the features you use. Apply the [V19 report permissions](../../docs/src/content/docs/scanning/findings-and-reports.md#postgresql-permissions)
for both logins. MCP needs `EXECUTE` on `mcp_zap_configure_reports` at
startup even when you opt out of automatic saving.

For new registrations, replace `<instance-uuid>` with the logged UUID.
For existing installations, verify the reader and writer mappings and add
only missing rows. Resolve any conflicting roles or UUIDs before continuing.

```sql
INSERT INTO public.scan_engine_observation_readers (reader_role)
VALUES ('mcp_runtime');
INSERT INTO public.scan_engine_observation_writers (writer_role, instance_id)
VALUES ('mcp_zap_observer', '<instance-uuid>');
```

The [observation permissions](../../docs/src/content/docs/operations/scan-queue-retry-policy.md#companion-progress-observations)
use the actual login role. Keep writer and reader registration tables private
to the migration owner. Once these steps are complete, choose **one** of
the following MCP configurations for the staged release.

### Quick Start (Local Development - kind/minikube)

```bash
helm upgrade mcp-zap ./helm/mcp-zap-server \
  --namespace mcp-zap \
  --values postgres-values.yaml \
  --set mcp.enabled=true

kubectl port-forward -n mcp-zap svc/mcp-zap-mcp-zap-server-mcp 7456:7456
```

Connect to `http://localhost:7456/mcp` with the `X-API-Key` header. The example
allows ZAP DNS and database traffic. Before scanning, configure the
authorized target CIDRs and ports under `networkPolicy.zap.egress.extraEgress`;
private targets also need the matching URL-validation settings.

### HTTP Crawl Limits

The v0.20.0 chart raises the HTTP Spider default from 10 to 1,000 children
per node in ZAP's Sites tree. The default depth stays at 10.

```yaml
mcp:
  scan:
    limits:
      spiderMaxDepth: 10
      spiderMaxChildren: 1000
```

Check saved values before upgrading. An explicit `spiderMaxChildren: 10`
keeps the earlier limit. The new default can increase traffic and memory
use on pages with many links. It does not cap total requests or request rate.
Both settings apply to authenticated and anonymous HTTP crawls. A value of
`0` disables the corresponding limit. Client Spider uses only `spiderMaxDepth`.

MCP `v0.15.0` applies HTTP depth and child limits independently. The `v0.14.0`
image maps HTTP depth to child count and does not recognize the child setting.
Helm values alone cannot correct that older image. Keep depth settings consistent
across MCP replicas sharing one ZAP engine. See the [crawl limits reference](https://danieltse.org/mcp-zap-server/scanning/scan-execution-modes/#http-crawl-limits).

### JWT Deployment

After [granting access and binding the writer](#grant-access-and-bind-the-writer),
enable JWT with the following settings.

```bash
helm upgrade mcp-zap ./helm/mcp-zap-server \
  --namespace mcp-zap \
  --values postgres-values.yaml \
  --set mcp.enabled=true \
  --set mcp.security.mode=jwt \
  --set mcp.security.jwt.enabled=true
```

The JWT example keeps the service on `ClusterIP`. For production, configure
a controlled TLS ingress, allowed ingress sources and scan-target egress,
then complete the
[production checklist](../../docs/src/content/docs/operations/production-checklist.md).

### Custom Values File

For an optional single-replica TLS Ingress, save the following as
`custom-values.yaml`. Apply it alongside `postgres-values.yaml`. Replace
`edge` with the IngressClass of your maintained controller, and set the
hostname, TLS Secret and controller namespace for your cluster.

```yaml
mcp:
  replicaCount: 1
  security:
    mode: api-key
    allowPlaceholderApiKey: false
    existingSecret:
      name: mcp-zap-runtime
  zapClient:
    existingSecret:
      name: mcp-zap-runtime

  ingress:
    enabled: true
    className: edge
    hosts:
      - host: mcp-zap.example.com
        paths:
          - path: /mcp
            pathType: Prefix
    tls:
      - secretName: mcp-zap-tls
        hosts:
          - mcp-zap.example.com

zap:
  config:
    existingSecret:
      name: mcp-zap-runtime
  persistence:
    size: 20Gi

networkPolicy:
  mcp:
    extraIngress:
      - namespaceSelector:
          matchLabels:
            kubernetes.io/metadata.name: edge-system
```

This API-key example exposes only `/mcp`. Configure HTTPS-only access on
the controller and verify the certificate before sending credentials.
The chart passes through `mcp.ingress.annotations` for your controller.
If clients use JWT, also route the required `/auth` endpoints to MCP.
Allow only the intended sources in `networkPolicy.mcp.extraIngress` and
add approved scan-target egress separately.

After [granting access and binding the writer](#grant-access-and-bind-the-writer),
enable MCP with the same custom values.

```bash
helm upgrade mcp-zap ./helm/mcp-zap-server \
  --namespace mcp-zap \
  --values postgres-values.yaml \
  --values custom-values.yaml \
  --set mcp.enabled=true
```

## Configuration

### Key Configuration Options

| Parameter | Description | Default |
|-----------|-------------|---------|
| `mcp.replicaCount` | Number of MCP server replicas | `1` |
| `mcp.recordedRuns.existingClaim` | Dedicated shared PVC mounted read-only on MCP replicas for operator-published run status and reports | `""` |
| `mcp.security.mode` | Authentication mode (none/api-key/jwt) | `api-key` |
| `mcp.security.apiKey` | MCP API key when not using `mcp.security.existingSecret` | `""` |
| `mcp.service.type` | Kubernetes service type | `ClusterIP` |
| `mcp.autoscaling.enabled` | Enable horizontal pod autoscaler | `false` |
| `mcp.autoscaling.maxReplicas` | Maximum replicas for autoscaling | `1` |
| `mcp.security.allowPlaceholderApiKey` | Opt in to placeholder MCP API keys; from `v0.15.0`, requires nonempty active Spring profiles all among `local`, `dev`, and `test` | `false` |
| `mcp.ingress.enabled` | Create a TLS Ingress for MCP using a controller you manage | `false` |
| `mcp.ingress.className` | Explicit IngressClass required when Ingress is enabled | `""` |
| `mcp.streamableHttp.sessionAffinity.provider` | Affinity preset for multi-replica Streamable HTTP (`aws-nlb` or `service-client-ip`) | `""` |
| `mcp.terminationGracePeriodSeconds` | Total time for the pre-stop delay and shutdown | `60` |
| `mcp.preStopSleepSeconds` | [Delay before MCP shutdown](#rolling-mcp-pod-replacement) in seconds. Set `0` to disable. | `null` (automatic) |
| `zap.service.type` | Managed ZAP requires an internal Service. Expose the MCP Service to clients. | `ClusterIP` |
| `networkPolicy.zap.enabled` | Required for managed ZAP. The cluster network must enforce NetworkPolicy. | `true` |
| `networkPolicy.mcp.enabled` | Enable MCP ingress and egress NetworkPolicy boundary | `true` |
| `networkPolicy.mcp.egress.extraEgress` | Operator-approved MCP egress rules for Postgres, JWKS, or other dependencies | `[]` |
| `mcp.image.tag` | MCP image tag | chart `appVersion` |
| `mcp.zapClient.url` | ZAP API hostname/service | chart-managed service (`<release>-mcp-zap-server-zap`) |
| `mcp.zapClient.connectTimeoutMs` | MCP to ZAP API connection timeout in milliseconds; must be positive | `5000` |
| `mcp.zapClient.readTimeoutMs` | ZAP API response read inactivity timeout in milliseconds; must be positive | `10000` |
| `mcp.security.existingSecret.name` | Existing Secret for MCP API key / JWT secret | `""` |
| `mcp.zapClient.existingSecret.name` | Existing Secret for the ZAP API key used by MCP | `""` |
| `mcp.zapClient.apiKey` | ZAP API key override used by MCP when not using `mcp.zapClient.existingSecret` | `""` |
| `zap.replicaCount` | Number of ZAP replicas | `1` |
| `zap.image.tag` | ZAP image tag used when the digest is empty | `2.17.1` |
| `zap.image.digest` | Multi-platform digest that overrides `zap.image.tag` | [ZAP 2.17.1 digest](values.yaml) |
| `zap.config.apiKey` | ZAP API key | `""` |
| `zap.config.existingSecret.name` | Existing Secret for the ZAP API key | `""` |
| `zap.config.api.allowedAddrRegex` | ZAP API source and Host allowlist regex; custom values must allow both | loopback + RFC1918 + `zap` + chart ZAP service hostname |
| `zap.persistence.enabled` | Enable persistent storage for ZAP | `true` |
| `zap.persistence.size` | Size of chart-managed persistent volume | `10Gi` |
| `zap.persistence.existingClaim` | Reuse an existing workspace PVC | `""` |
| `zap.persistence.storageClass` | Workspace StorageClass; empty uses the cluster default | `""` |
| `mcp.profiles` | Active Spring profiles for MCP (`postgres` is required and added automatically if omitted; `sqlite` was removed in v0.20.0). | `[postgres]` |
| `zap.persistence.shareWithMcp` | Share file reports and operator-managed automation files with MCP | `true` |
| `zap.persistence.home.enabled` | Private persistent identity volume required for managed ZAP | `true` |
| `zap.companionAddon.enabled` | Install the companion from the MCP image for managed ZAP | `true` |
| `zap.observations.enabled` | Publish progress and eligible reports from managed ZAP | `true` |
| `zap.observations.postgres.existingSecret.name` | Dedicated writer Secret for this instance | `mcp-zap-observer` |
| `mcp.reports.autoSave` | Keep the stored policy or explicitly select `true` or `false` | `auto` |
| `mcp.reports.retentionDays` | Days from the first successful save. Blank keeps the stored value | Initially `7` |
| `mcp.reports.storageBudgetMiB` | Shared payload budget across all workspaces and replicas. Blank keeps the stored value | Initially `1024` |
| `mcp.reports.retainedEnabled` | Separate on-demand file export requiring a shared workspace | `false` |
| `zap.persistence.retainOnDelete` | Retain chart-managed PVC on Helm uninstall | `true` |
| `zap.persistence.workspaceSubPath` | Optional PVC directory for reports and automation; migrate existing root-layout files before changing it | `""` |
| `zap.persistence.automationSubdirectory` | Automation directory relative to the shared mount | `automation` |
| `zap.persistence.contentImport.enabled` | Enable shared OpenAPI content staging with one MCP writer and `Recreate` rollouts | `false` |
| `zap.persistence.contentImport.subPath` | Staging directory within the PVC, separate from `workspaceSubPath` | `content-imports` |
| `zap.persistence.contentImport.mountPath` | Dedicated staging mount in both containers, read-only in ZAP | `/zap/imports` |
| `mcp.security.jwt.revocation.backend` | Token invalidation storage; multiple JWT replicas require `postgres` | `in-memory` |
| `mcp.security.jwt.revocation.postgres.url` | Shared revocation JDBC URL | `""` |
| `mcp.security.jwt.revocation.postgres.existingSecret.name` | Optional PostgreSQL credential Secret | `""` |

See [values.yaml](values.yaml) for all available options.
[values-aws.yaml](values-aws.yaml) is a private, single-MCP EKS baseline; use an encrypted tunnel or configure TLS ingress before remote access.
[values-gcp.yaml](values-gcp.yaml) is a private single-MCP GKE reference.
[values-ha.yaml](values-ha.yaml) uses a private MCP Service, shared PostgreSQL
and MCP autoscaling. Supply the database, storage and any external TLS route.
Before exposing the service broadly, run the [production checklist](../../docs/src/content/docs/operations/production-checklist.md).

### PostgreSQL Reports

With `mcp.reports.autoSave: auto`, a fresh MCP schema starts with automatic
saving enabled. An upgrade or an installation pointing at an existing schema
starts disabled unless already configured. An explicit `true` or `false`
updates the database policy. Returning to `auto` preserves that decision
across restarts. Blank retention and budget fields also preserve prior values.
Use consistent settings on all replicas. Opting out preserves unexpired
reports and keeps progress observations active.

For a completed active scan, check `zap_operation_status` with the original
Operation ID. When the report is available, supply that same ID to
`zap_report_read` or `zap_report_read_chunk` through any authorized MCP pod.
This works after a ZAP restart once the companion has saved the run's JSON.
No shared report volume or manual export is required. File reports remain in
place and are never copied automatically.

Each report is limited to 50 MiB. The application warns when usage reaches
80% of the shared limit. If a report cannot fit after expiry cleanup, only
that save fails. The completed scan and other unexpired reports remain
available. Plan separately for database overhead, logs and backup retention.

Set `zap.observations.postgres.url` to a credential-free PostgreSQL JDBC URL
or leave it blank. The chart reuses a literal `ZAP_SCAN_JOBS_STORE_POSTGRES_URL`
from `mcp.env` for a single host and database with optional `sslmode` and
`currentSchema`. If supplied in both places, simple URLs must match. For
indirect or more complex URLs, use the writer Secret's `urlKey`. Keep the
writer login separate from MCP and migration credentials. With an external
engine, set `zap.enabled=false` and `zap.persistence.shareWithMcp=false`.
Install the matching companion and configure its writer on that engine.

### Shared Report Storage

By default, both pods mount the ZAP PVC at `zap.persistence.mountPath` (`/zap/wrk`).
An empty `zap.persistence.workspaceSubPath` preserves the existing PVC-root
layout. A nonempty value mounts that directory instead; this changes which files
are visible and requires a planned migration for an existing workspace.
The chart supplies matching directory settings to MCP and ZAP so MCP can read
reports generated by ZAP. Matching directory names without a shared mount would
not provide that flow.

Report reads stay inside the authenticated caller's report workspace. A configured
workspace identity or extension report boundary can change that workspace.
Keep this read boundary in place rather than broadening access to the whole
shared mount. See [Findings and Reports](../../docs/src/content/docs/scanning/findings-and-reports.md).

The automation storage settings configure operator-managed native ZAP files
separately from the MCP scan workflow. See the [native plan boundary](../../docs/src/content/docs/getting-started/tool-migration.md#automation-framework).
The default automation directory remains `<shared-mount>/automation`.
`zap.persistence.automationSubdirectory` must be a nonempty relative directory
using letters, digits, dots, underscores, hyphens and `/` separators; absolute
paths and `.` or `..` segments are rejected. Changing `zap.persistence.mountPath`
updates both containers' views of the same claim and both automation paths.
The automation directory is process-wide and does not provide isolation between
clients. Use separate deployments for independent operator-managed workflows.
Keep automation roots separate from content-import staging and private launch
journals; those directory safeguards remain in effect without MCP plan tools.

With default `ReadWriteOnce` storage, both MCP and ZAP carry the chart-owned
`mcp-zap-server.io/workspace` label and required pod self-affinity on
`kubernetes.io/hostname`. Kubernetes permits the first matching workspace pod to
bootstrap when no peer exists; subsequent pods share its node. A replacement
ZAP pod follows a surviving MCP workspace pod, keeping it with the mounted claim.
Multiple MCP replicas with shared storage require `ReadWriteMany` storage.
The HA example references an existing `mcp-zap-workspace` claim; provision a
suitable shared filesystem, such as EFS with its CSI driver, in the release
namespace before installing. The chart does not provision EFS or its driver.
Set `zap.persistence.existingClaim` to reuse your claim and declare its actual
access mode. Verify both UID/GID 1000 processes can read and write the filesystem.
`ReadWriteOncePod` cannot support this two-pod sharing design.

Set `zap.persistence.shareWithMcp=false` if you only need PostgreSQL reports
and no other shared files. Reading a generated file from another pod still
requires access to that file. Do not override the chart's shared-directory variables
through `mcp.env`; configure `zap.persistence.mountPath` and
`zap.persistence.automationSubdirectory` instead.

The chart disables ZAP startup update checks. The default image includes
`spiderAjax`, `client`, `graphql`, `soap` and `automation`. When upgrading,
remove `zap.config.addons` from your values. The chart no longer uses that list.
If you relied on additional add-ons, include them and their dependencies in
your image before upgrading. Review `zap.config.extraArgs` for custom install
or update commands that would still run on every start.

### Scan Launch Safety Storage

PostgreSQL is the sole runtime database for scan jobs, history, and companion observations (SQLite support was removed in v0.20.0).

Set `mcp.profiles: [prod, postgres]` (default `[postgres]`). The chart passes the profile list to MCP as a startup argument and ensures `postgres` is active; passing `sqlite` fails chart rendering. On upgrade, remove any legacy `mcp.scan.jobs.store.backend` or `mcp.launchSafety.persistence` settings and configure PostgreSQL credentials via `mcp.env` / `mcp.envFrom` and `migrations`. Keep profile settings out of imported Secrets, ConfigMaps and JVM options.

### Preserve Operation IDs

Starting with v0.20.0, the chart requires a persistent Operation ID signing
key at MCP startup, even with one replica. All pods must use the same value.
Helm cannot inspect keys imported from Secrets. A missing, blank or known
placeholder signing value prevents the new MCP pod from becoming ready.

For an upgrade, keep the signing value used to issue the original IDs.
The HA preset supplies `JWT_SECRET` to each replica. If that is your current
signing key, leave `MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET` unset.
Setting it to an empty string disables the JWT fallback. For API-key mode
with JWT disabled, use the dedicated key as in [Prepare PostgreSQL](#prepare-postgresql).

For a fresh installation, generate a key once with `openssl rand -hex 32` and
store it in a Kubernetes Secret. You can import the dedicated key through
`mcp.envFrom` or append the following entry to the existing `mcp.env` list.
Keep the other entries when editing the list, including any queue settings.

```yaml
mcp:
  env:
    - name: MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET
      valueFrom:
        secretKeyRef:
          name: mcp-zap-runtime
          key: OPERATION_SIGNING_SECRET
```

Changing the key invalidates existing [Operation IDs](../../docs/src/content/docs/operations/scan-queue-retry-policy.md#operation-id-signing).
If a replacement pod fails the signing check, restore the original Secret
reference and restart the rollout. A key generated inside an older process
cannot be recovered from PostgreSQL after the process exits.

Preserve the job database across replacement and reinstallation.
If the ZAP container restarts within the same pod, the companion can
[confirm interrupted runs](../../docs/src/content/docs/operations/scan-queue-retry-policy.md#zap-container-restart-in-the-same-pod)
from the previous container. MCP releases their slots automatically.
A pod-local `emptyDir` at `/run/mcpzap` holds the boot ID. Keep that path
and the `zap-boot` volume name reserved for the chart. A replacement pod
does not inherit this evidence.
An uncertain launch keeps its slot. Only a `TRACKING_LOST` or unprojected `START_OUTCOME_UNKNOWN` job is eligible for
[operator reconciliation](../../docs/src/content/docs/operations/scan-queue-retry-policy.md#operator-reconciliation)
after independently confirming the original execution stopped. Never discard
recovery state to bypass a hold.

### OpenAPI Content Import Storage

MCP `v0.15.0` and chart `0.15.0` support OpenAPI content import. The older
`v0.14.0` image does not provide it. See the [API import guide](../../docs/src/content/docs/scanning/api-schema-imports.md)
for accepted definitions, target validation and retention limits.

For a **new** single-writer deployment, use a local POSIX filesystem with OS
file locking. During the [managed home step](#initialize-the-managed-zap-home),
set `zap.persistence.workspaceSubPath=workspace` and leave
`zap.persistence.contentImport.enabled=false` while MCP is disabled.
After verifying the writer binding, enable MCP and merge these values
with the same database, Secret and storage settings.

```yaml
zap:
  persistence:
    enabled: true
    shareWithMcp: true
    workspaceSubPath: workspace
    contentImport:
      enabled: true
      subPath: content-imports
      mountPath: /zap/imports

mcp:
  replicaCount: 1
  deploymentStrategy:
    type: Recreate
  autoscaling:
    enabled: false
```

The PVC contains sibling `workspace` and `content-imports` directories. Both
pods mount `workspace` at `/zap/wrk`. MCP mounts `content-imports` read/write at
`/zap/imports`; ZAP sees the same files through a read-only mount. The staging
directory is outside the report and automation mounts. The chart supplies the
content enablement and directory environment variables; do not duplicate them
through `mcp.env`, Spring JSON or JVM options.

Nonroot init containers create the directories before application startup,
require staging ownership `1000:1000`, reject symlinks and set staging mode
`0750`. Keep the supported pod/container UID and GID at `1000`, `fsGroup: 1000`
and `fsGroupChangePolicy: OnRootMismatch`; staged files use mode `0640`.
The two subPaths must be distinct single directory names, and the container
mounts must be separate, without nesting. Custom identities are not supported by
this chart preset.

Content staging supports **one MCP writer**. `Recreate` stops the old MCP pod
before starting its replacement, avoiding overlap with the staging writer lock;
expect an MCP service interruption during upgrades. This preset does not establish
multi-writer or NFS/EFS support. Disabling the feature does not delete retained
staging files; apply the documented retention and cleanup policy before removing
its storage.

For an **existing PVC**, do not simply enable this block. Stop all writers and
prevent their controllers from restarting them, back up the workspace and verify
restore, then move the required report and automation files from the PVC root
into the chosen `workspaceSubPath`. Preserve their ownership and permissions;
create a separate staging directory owned by `1000:1000` with mode `0750`.
After the upgrade, verify existing report readback, a fresh report and a content
import before resuming traffic. If you retain operator-managed native automation
files, verify their preservation and access through that separate workflow.
Retain the backup for rollback; changing the values does not move existing
files. Use the
[workspace preservation procedure](#preserve-the-workspace-before-changing-claims)
when also changing claims or storage providers.

## Secret Management

Production deployments should use secret references instead of committing runtime credentials in values files.

The chart fails to render when required keys or Secret references are absent;
it also rejects recognized placeholder values and short JWT secrets supplied
directly in values. Rendering does not verify the contents of an existing
Secret. Provision generated credentials before starting the pods.

```yaml
zap:
  config:
    existingSecret:
      name: mcp-zap-runtime
      apiKeyKey: ZAP_API_KEY

mcp:
  zapClient:
    existingSecret:
      name: mcp-zap-runtime
      apiKeyKey: ZAP_API_KEY
  security:
    existingSecret:
      name: mcp-zap-runtime
      apiKeyKey: MCP_API_KEY
      jwtSecretKey: JWT_SECRET
```

Your deployment pipeline should create `mcp-zap-runtime` before deployment and consume it through these references.

## Network Policy

Managed ZAP uses a private `ClusterIP` Service. Its ingress rule admits only
pods in the same namespace with this release's MCP name, release label and
`mcp-zap-server.io/zap-client: "true"` marker. During staged installation
with `mcp.enabled=false`, the policy allows no pod ingress to ZAP.

**Upgrading to v0.20.0.** Drain work and stop older MCP workers before
applying the new policy. Older pods lack the client marker and can lose
access during an overlapping upgrade. Remove any `networkPolicy.zap.extraIngress`
peers, keep `networkPolicy.zap.enabled=true` and set `zap.service.type=ClusterIP`.
Remove `app.kubernetes.io/name`, `app.kubernetes.io/instance` and the client
marker from custom `podLabels`. The chart manages those labels.

Use a trusted release namespace. Restrict permission to create or relabel
workloads, modify policies, access Secrets and forward ports. Anyone who can
assign the matching labels in that namespace can satisfy a pod selector.
Keep ZAP API key authentication enabled. Route clients through MCP.

By default ZAP can resolve DNS and MCP can reach ZAP and DNS. Allow PostgreSQL
for both workloads as shown in [Prepare PostgreSQL](#prepare-postgresql).
Add authorized target destinations under `networkPolicy.zap.egress.extraEgress`
and other required MCP destinations under `networkPolicy.mcp.egress.extraEgress`.
In namespaces with default-deny egress, allow the Flyway hook
(`app.kubernetes.io/name: mcp-zap-migrator`) to reach DNS and the database
before the installation or upgrade starts.

MCP ingress permits same-namespace pods by default.

Add permitted MCP ingress source peers under `networkPolicy.mcp.extraIngress`.
Set `networkPolicy.mcp.allowSameNamespace=false` to allow only those explicit
peers on the MCP service target port. With that setting and an empty or omitted
`extraIngress` list, the chart renders `ingress: []`, so this policy allows no
MCP ingress. Disabling the MCP NetworkPolicy omits it entirely.

NetworkPolicies are additive. Another policy selecting the MCP or ZAP pods
can still allow traffic. Use a cluster network plugin that enforces NetworkPolicy
and review all applicable policies. Confirm each MCP replica can read
`zap_passive_scan_status`. Verify unrelated pods cannot establish a TCP
connection to either the managed Service or the ZAP pod. Check an unrelated
workload in the release namespace and one in another namespace.

Kubernetes [NetworkPolicy semantics](https://kubernetes.io/docs/concepts/services-networking/network-policies/)
allow traffic to and from the node hosting a pod. CIDR exclusions therefore do
not establish isolation from that node's services; the kubelet can remain
reachable even when other private destinations are blocked. Verify
[kubelet authentication and authorization](https://kubernetes.io/docs/reference/access-authn-authz/kubelet-authn-authz/)
and the node's security configuration. If your threat model requires blocking
hosting-node services, add and verify appropriate host or CNI-specific controls
separately from this chart's NetworkPolicies. Handling of `hostNetwork` pods
depends on the cluster network plugin.

Check the source addresses or namespaces your gateway actually uses before
configuring MCP ingress. Keep database and target egress rules separate.

### ZAP Web Egress and Background Requests

Prefer explicit authorized target CIDRs and ports. For public websites whose
addresses change, an operator may instead permit broader IPv4 HTTP/HTTPS egress:

```yaml
networkPolicy:
  zap:
    egress:
      extraEgress:
        - to:
            - ipBlock:
                cidr: 0.0.0.0/0
                except:
                  - 0.0.0.0/8
                  - 10.0.0.0/8
                  - 100.64.0.0/10
                  - 127.0.0.0/8
                  - 169.254.0.0/16
                  - 172.16.0.0/12
                  - 192.168.0.0/16
                  - 224.0.0.0/4
                  - 240.0.0.0/4
          ports:
            - protocol: TCP
              port: 80
            - protocol: TCP
              port: 443
```

This is broader web access, **not a per-domain allowlist** or a complete private
network boundary. Add your VPC, service, pod and node CIDRs to the exclusions when
they fall outside these ranges, and test the rules with your CNI. This example
does not grant IPv6 access. Keep MCP destination validation and target allowlists
enabled; ordinary Kubernetes NetworkPolicy cannot express permitted domain names.
An enforcing CNI, VPC routing and any outbound firewall must also permit the
intended traffic. Do not copy this policy merely to make a failing scan pass.

ZAP can make background version/update requests as well as scan-target requests.
For example, the **ZAP is Out of Date** passive rule can delay passive completion
while a blocked version check waits to time out. When a passive wait expires,
inspect ZAP's active passive rule and pending work before treating it as a target
failure or increasing the wait indefinitely. Account for approved background
endpoints in egress policy. For an offline deployment, provision the required
add-ons and review the applicable update/passive-rule configuration explicitly;
disabling all network controls is not a remedy.

### First Private EKS Deployment

If you need a new cluster, the optional
[EKS infrastructure starter](../../examples/aws-eks/) provides CloudFormation
and a walkthrough for a dedicated single-worker cluster in an existing VPC.
It creates AWS infrastructure separately from this chart. Follow the
walkthrough's infrastructure, authentication, scan, report and recovery checks
for your environment and application version.

This guidance assumes an existing EKS cluster. Start from
[values-aws.yaml](values-aws.yaml), keep both services private and select an
explicit MCP image containing the features you need. For a standard EKS cluster
using EC2 Linux workers, provision the
[EBS CSI driver and its IAM permissions](https://docs.aws.amazon.com/eks/latest/userguide/ebs-csi.html),
and select a working RWO StorageClass with `WaitForFirstConsumer` binding for
`zap.persistence.storageClass` and `zap.persistence.home.storageClass`. MCP and
ZAP must fit on the same worker for the shared RWO workspace; leave capacity for
cluster system pods. EKS Auto Mode has a different EBS provisioner; use the
storage configuration appropriate to your cluster.

Enable and verify [NetworkPolicy enforcement](https://docs.aws.amazon.com/eks/latest/userguide/cni-network-policy.html)
in the chosen CNI before relying on the chart's policies. Replace the example
private client CIDR, provision the referenced Secret, and add only the outbound
rules required for the approved targets, add-ons and background requests. Use an
encrypted tunnel or authenticated TLS ingress to access MCP. The chart does not
create a cluster, IAM roles, storage drivers, VPC routes or a tunnel.

Review the Amazon VPC CNI's
[policy enforcement at pod startup](https://docs.aws.amazon.com/eks/latest/userguide/cni-network-policy-configure.html#cni-network-policy-configure-policy).
In `standard` mode, new pods initially allow traffic until their policies are
applied. In `strict` mode, they start with default deny; provide the necessary
policies for system workloads such as CoreDNS and storage drivers, including
their DNS and Kubernetes API access. This chart does not configure those system
policies. Verify DNS, EBS CSI and application startup before scanning; a passing
check after readiness does not establish that startup traffic was restricted.
Keep network-policy enforcement enabled while diagnosing cluster bootstrap.

Before expanding the deployment, verify allowed MCP access and blocked ZAP API
access from a separate workload, then crawl a controlled target, wait for passive
completion, generate and fully read a report, and run the optional import flow
you enabled. Verify any separately managed native automation workflow outside
MCP; the MCP server does not execute its plans. Replace MCP and repeat
report readback and a fresh scan. A passing render or health check does not establish these end-to-end flows,
HA, workload capacity or persistence of an in-flight ZAP scan.

## Streamable MCP HA Exposure

Multi-replica `streamable-http` MCP is stateful per replica. If `mcp.replicaCount > 1` (without autoscaling) or enabled `mcp.autoscaling.maxReplicas > 1`, your Kubernetes Service, ingress, or load balancer must keep follow-up MCP requests on the same backend replica. The chart fails rendering when multi-replica MCP is configured without a supported affinity preset.

The HA profile uses a private Service with Kubernetes
[client IP affinity](https://kubernetes.io/docs/reference/networking/virtual-ips/#session-affinity).
For a fixed replica count with shared storage and PostgreSQL, the equivalent
Service settings are:

```yaml
mcp:
  replicaCount: 3
  service:
    type: ClusterIP
  streamableHttp:
    sessionAffinity:
      enabled: true
      provider: service-client-ip
```

Merge these settings into the existing `mcp` mapping. The Service uses the
source IP it sees. A proxy can hide individual client addresses, and a
controller that routes directly to pod IPs bypasses Service affinity.
Configure and verify affinity at that routing layer from the first
`initialize` request onward. The client has no MCP session ID at that point.

Configure the shared PostgreSQL job store and network
access for multiple replicas, along with shared history and revocation stores as needed. When JWT support is enabled, the chart requires
`mcp.security.jwt.revocation.backend=postgres` and a PostgreSQL URL whenever
multiple replicas can run, including an HPA with minimum 1 and maximum above 1.
Use the typed `mcp.security.jwt.revocation.postgres` settings for URL, table name,
`failFast`, and optional credential Secret. URL-only PostgreSQL authentication
remains supported when no credential Secret is supplied.

Previously supplied `JWT_REVOCATION_STORE_*` entries in `mcp.env` must move to
these typed fields. The chart rejects explicit overrides of its security/JWT
variables, direct Spring aliases, and protected keys in literal
`SPRING_APPLICATION_JSON`. It also checks literal `JAVA_TOOL_OPTIONS`,
`JDK_JAVA_OPTIONS`, and `_JAVA_OPTIONS` entries in `mcp.env` for `-D` overrides of
security and shared-workspace properties; configure those properties through the
typed chart fields. Unrelated bootstrap profiles and client registrations remain
supported. It cannot inspect external `envFrom` Secrets, custom images, or imported
Spring configuration. Operators must ensure those sources do not
replace the validated security settings. In-memory revocations in a single
replica still disappear on process replacement; choose PostgreSQL when they must
survive restart. Autoscaling remains disabled unless explicitly
enabled.

The other built-in preset, `aws-nlb`, requires a `LoadBalancer` Service.
AWS NLB TLS listeners do not support target-group stickiness. Do not combine
NLB TLS certificate annotations with the multi-replica source-IP affinity preset.
Use a maintained TLS endpoint that supports session affinity. See the
[AWS NLB documentation](https://docs.aws.amazon.com/elasticloadbalancing/latest/network/edit-target-group-attributes.html).

Without that affinity, one MCP client can initialize on replica A and send follow-up requests to replica B, which does not have that in-memory transport session.

### Rolling MCP pod replacement

For planned replacements, keep `maxUnavailable: 0` and allow capacity for the
extra pod requested by `maxSurge: 1`. The chart uses a native
`preStop.sleep` hook by default for `RollingUpdate`. The retiring
MCP pod keeps serving briefly while Kubernetes withdraws it from Service
routing. The hook applies to pods **created with the new template**. The first
upgrade still retires pods with their old shutdown settings and can briefly
interrupt requests. Schedule that upgrade during a quiet period.

With the default 60-second grace period the delay is 10 seconds. Automatic
mode shortens it to leave 30 seconds for shutdown and skips it when the grace
period is 30 seconds or less or the replacement strategy is `Recreate`.
To tune it, set `mcp.preStopSleepSeconds` to a whole number below the grace
period. Leave enough time for active requests to finish. Set it to `0` if the
cluster disables the [native sleep feature](https://kubernetes.io/docs/reference/command-line-tools-reference/feature-gates/).
Check the delay against your actual ingress or load balancer. Forced deletion
can bypass graceful shutdown.

An MCP transport session belongs to one pod. If a replacement returns HTTP
`404` for the old `Mcp-Session-Id`, initialize a new session on the same Service
and reuse the original **Operation ID** for status and saved reports. For a
partial report, continue with the last confirmed `nextOffset` and pass the
saved `artifactSha256` as `expectedSha256`. Avoid resubmitting the job.

## Accessing the Service

### Local Kubernetes (kind/minikube)

```bash
# Only when installed with mcp.service.type=NodePort
kubectl get svc -n mcp-zap
export NODE_PORT=$(kubectl get svc mcp-zap-mcp-zap-server-mcp -n mcp-zap -o jsonpath='{.spec.ports[0].nodePort}')
export NODE_IP=$(kubectl get nodes -o jsonpath='{.items[0].status.addresses[0].address}')
echo "MCP Server: http://$NODE_IP:$NODE_PORT"

# Port forwarding (alternative)
kubectl port-forward -n mcp-zap svc/mcp-zap-mcp-zap-server-mcp 7456:7456
# Access at: http://localhost:7456
```

### Private Cloud Baseline

The AWS and GCP baselines use ClusterIP and one MCP instance. Connect through an encrypted
operator-controlled tunnel to a loopback `kubectl port-forward`, or configure a
TLS ingress and permitted ingress sources. Never send credentials directly to a
non-local HTTP load-balancer address. A private/internal load balancer still needs
transport encryption. Custom LoadBalancer exposure requires controller-specific
TLS configuration and deployment testing; the chart does not create certificates.

### With a TLS route

Configure the MCP client with `https://mcp-zap.example.com/mcp`, using your
own hostname. Verify initialization and follow-up tool discovery over the
same session. Verify streaming responses arrive promptly, then test
reconnection with an existing Operation ID after a pod replacement.

## Upgrading

### Migrate from ingress-nginx

Kubernetes retired the community [Ingress NGINX controller](https://kubernetes.io/blog/2025/11/11/ingress-nginx-retirement/)
in March 2026. The v0.20.0 chart rejects the `ingress-nginx` affinity preset
and `nginx.ingress.kubernetes.io/*` annotations. The Kubernetes Ingress API
remains available with a maintained controller.

**Plan the cutover before changing the Helm release.** The new HA and GCP
presets disable Ingress. Applying them can delete the old Helm-managed
Ingress and remove the controller namespace from allowed MCP sources.
The chart manages one Ingress per release. To run both routes in parallel,
provision the new route separately under a different resource name and
temporarily allow both sources. If you must replace the route in place,
schedule a maintenance window.

1. Review your release values and rendered routes privately. Preserve the
   existing credential references, signing key, database and storage.
2. Prepare a replacement TLS endpoint using a maintained
   [Gateway API implementation](https://gateway-api.sigs.k8s.io/implementations/)
   or [TLS Ingress](#custom-values-file). Check which controller owns the
   selected IngressClass. The class name alone cannot identify the controller.
   The chart does not install a gateway, controller or certificates.
3. Verify HTTPS enforcement, authentication, streaming without response
   buffering and timeouts suitable for long-lived requests. For multiple
   replicas, [check session affinity](#streamable-mcp-ha-exposure) through
   the actual client route. With parallel routes, move clients to the
   verified endpoint before retiring the old route.
4. Start with current values. Remove the old affinity provider,
   `mcp.streamableHttp.sessionAffinity.ingressNginx`, controller-specific
   annotations and obsolete policy peers. Review the merged lists, especially
   `mcp.env` and `networkPolicy.mcp.extraIngress`. Render the upgrade with
   `helm template --is-upgrade` and the intended values before applying it.
   Avoid carrying forward stale settings with `--reuse-values`. For an
   in-place cutover, repeat the client checks before reopening traffic.

The HA profile still requires shared RWX storage and typed JWT revocation
settings. Follow the [managed ZAP network policy](#network-policy) and
database upgrade steps below.

### Preserve launch ownership before replacing controllers

For v0.20.0, pause submissions and drain outstanding work. Finish or
stop any pre-v0.18.0 direct operations on the previous server and save the
final status before replacing it. Prevent autoscalers, GitOps and other supervisors
from restarting old workers. Stop **all** older MCP controllers sharing the
engine or queue, including those outside this Helm release. Confirm that no
old worker remains before running `helm upgrade`. PostgreSQL deployments
normally use `RollingUpdate`, which can overlap workers. The status and stop
tool names change in v0.20.0. Older workers cannot process all new job states.
For deployments skipping v0.19.0, also review the
[earlier storage migration](../../docs/releases/RELEASE_NOTES_0.19.0.md).

Back up and verify restoration of the PostgreSQL job database
separately from the report workspace. Keep the `postgres` profile
in `mcp.profiles` and [migrate the shared database](#database-migrations-and-upgrade-commands).

Check the queue after replacement. A healthy deployment can still have held
jobs. Keep older controllers offline while the store contains jobs in states
they cannot read. Review
[Restart and Ownership](../../docs/src/content/docs/operations/scan-queue-retry-policy.md#restart-and-ownership)
before resuming submissions.

### Preserve the workspace before changing claims

For a `0.13.0` to `0.14.0` upgrade, keeping the same chart-managed PVC does not
require `zap.persistence.existingClaim`: both pods now share that claim by default.
Moving to the HA reference's RWX claim, or setting `existingClaim` to the old
chart-managed claim, changes Helm's ownership of the old PVC. Follow this procedure
before either change.

The `0.13.0` chart did not annotate its PVC for retention. Setting `existingClaim`
removes that PVC from the new chart manifest, so Helm can delete it during the
upgrade. The `0.14.0` default `retainOnDelete=true` cannot protect a resource omitted
from that manifest. Add and verify the annotation on the **live old PVC before
changing the claim or its ownership**.

1. Identify the actual workspace claim from the running ZAP pod and inspect any
   MCP mounts. Use your release and namespace; do not infer the PVC name from an
   example or the release name. Record the current values, claim, bound PV, storage
   class, access modes, and PV reclaim policy before starting the cutover.

   ```bash
   HELM_RELEASE=mcp-zap
   RELEASE_NAMESPACE=mcp-zap
   kubectl get pods --namespace "$RELEASE_NAMESPACE" \
     --selector "app.kubernetes.io/instance=$HELM_RELEASE" \
     -o jsonpath='{range .items[*]}{.metadata.name}{"\t"}{range .spec.volumes[*]}{.name}{"="}{.persistentVolumeClaim.claimName}{" "}{end}{"\n"}{end}'

   # Set this to the zap-data claim shown for the running ZAP pod.
   OLD_WORKSPACE_CLAIM='<actual-workspace-claim>'
   kubectl get pvc "$OLD_WORKSPACE_CLAIM" --namespace "$RELEASE_NAMESPACE" -o yaml
   OLD_WORKSPACE_PV="$(kubectl get pvc "$OLD_WORKSPACE_CLAIM" \
     --namespace "$RELEASE_NAMESPACE" -o jsonpath='{.spec.volumeName}')"
   : "${OLD_WORKSPACE_PV:?The old workspace PVC must be bound}"
   kubectl get pv "$OLD_WORKSPACE_PV" \
     -o jsonpath='{.metadata.name}{"\t"}{.spec.persistentVolumeReclaimPolicy}{"\n"}'
   ```

2. Stop if the old PVC is already being deleted. Otherwise, preserve it and verify
   the live annotation before running a storage-changing Helm upgrade:

   ```bash
   (
     set -e
     OLD_WORKSPACE_DELETION_TIME="$(kubectl get pvc "$OLD_WORKSPACE_CLAIM" \
       --namespace "$RELEASE_NAMESPACE" -o jsonpath='{.metadata.deletionTimestamp}')"
     test -z "$OLD_WORKSPACE_DELETION_TIME"
     kubectl annotate pvc "$OLD_WORKSPACE_CLAIM" --namespace "$RELEASE_NAMESPACE" \
       helm.sh/resource-policy=keep --overwrite
     OLD_WORKSPACE_KEEP_POLICY="$(kubectl get pvc "$OLD_WORKSPACE_CLAIM" \
       --namespace "$RELEASE_NAMESPACE" \
       -o jsonpath='{.metadata.annotations.helm\.sh/resource-policy}')"
     test "$OLD_WORKSPACE_KEEP_POLICY" = keep
   )
   ```

   Continue only if both checks succeed. This prevents Helm's upgrade deletion of
   the old claim; it does not replace a backup.

3. Hold new scan submissions, drain or stop active work, and quiesce every process
   writing the workspace, including MCP, ZAP, external workers, and scheduled jobs.
   Ensure controllers cannot restart writers during migration. Take a consistent
   filesystem backup or supported storage snapshot and verify its restore before
   moving files. A workspace backup does not capture in-memory scans or external
   PostgreSQL state; preserve required database state separately.

4. For a move to RWX, provision a new claim in the release namespace and restore
   the required workspace data, including report and automation files, using a
   transfer procedure validated for your source and destination storage. Preserve
   the required file ownership and permissions, and verify read/write access with
   the actual MCP and ZAP UID/GID (both default to `1000:1000`). EFS access-point
   identity rules and CSI permissions require deployment-specific verification;
   this guide does not establish a tested EFS transfer procedure. Declaring
   `accessMode: ReadWriteMany` does not convert an existing RWO volume into RWX.

5. Set `zap.persistence.existingClaim` to the verified destination claim and
   `accessMode` to its real supported mode. Keep the old claim and backup. Review
   the rendered workloads and saved values, then perform the upgrade during the
   cutover window. When adopting the same old claim, keep its actual access mode;
   multiple MCP replicas still require genuine RWX storage.

6. Before resuming normal traffic, confirm both workloads mount the intended claim,
   can access the same files, and become ready. Verify existing report readback,
   then generate and read a new report with the report tools.
   For HA, verify access from each MCP replica and test session routing. Keep the
   old volume until these checks and the recovery procedure have passed.

7. Retire the old claim only after confirming it has no remaining users and its
   data is no longer required. A PV reclaim policy of `Delete` can remove the
   backing storage after PVC deletion; `Retain` leaves storage for explicit
   recovery or cleanup. The Helm `keep` annotation does not protect a PVC from
   manual deletion or namespace deletion. Review the storage provider's actual
   reclaim behavior before either action.

### Database migrations and upgrade commands

**Changing migration owners on upgrade.** If the previous HA deployment used
the MCP runtime login to run Flyway, stop the old workers and back up the
database. Have the DBA transfer ownership of the application schema, Flyway
history and application tables, sequences and functions to the dedicated
migrator before running the new hook. Check role memberships and remove
inherited ownership or creation rights from the runtime and writer. Changing
the Secret alone cannot transfer ownership. Keep the existing ZAP home and
database, then [verify permissions and bindings](#grant-access-and-bind-the-writer)
before starting the new MCP replicas.

Apply all PostgreSQL migrations through V21. V9 adds launch receipts
(`launch_attempt_json`), V11 indexes job and report history, and V12–V13 add
companion scan observation tables and row-level security. V14 stores prepared
authentication references. V15 records each queued job's destination. V16
allows the companion to record confirmed HTTP Spider cancellations after
worker loss. V17 distinguishes a measured 0% from missing progress. For a
custom job table, add the same `zero_progress_measured BOOLEAN NOT NULL DEFAULT FALSE`
column before starting MCP. Install the matching companion on each ZAP instance before
accepting new work. For deployments with authentication profiles, grant
`SELECT, INSERT, DELETE` on `prepared_auth_sessions` to the MCP runtime role
after migration and before starting the replicas. Add-on writers and `PUBLIC`
must have no access. Keep profiles, credential sources and caller mappings
consistent across replicas. Set `MCP_AUTH_SESSION_TTL` in `mcp.env` to
override the default 30-minute lifetime for newly prepared IDs.

V18 adds `api_import_receipts`. Run the following as the table owner after
migration, substituting your MCP runtime role. Keep add-on writers and
`PUBLIC` off this table. The migration Job does not grant runtime access.

```sql
GRANT SELECT,
      INSERT (receipt_id, requester_id, workspace_id, definition_type, source_kind),
      UPDATE (outcome, instance_id, session_id, updated_at)
ON TABLE public.api_import_receipts TO mcp_runtime;
```

V19 adds PostgreSQL report storage. Include `beforeMigrate.sql` with the
migrations so Flyway can identify a fresh schema. Apply the
[report grants](../../docs/src/content/docs/scanning/findings-and-reports.md#postgresql-permissions)
before starting MCP. Provision the writer and reader bindings for
[companion observations](../../docs/src/content/docs/operations/scan-queue-retry-policy.md#companion-progress-observations).

Keep the original database, Operation ID signing key and client and workspace
mappings on every replica. `zap_operation_status` reads the receipt with
`zap:scan:read` even when the importing replica is offline.

MCP runs Flyway on startup with the `postgres` profile by default.
Set `migrations.enabled=true` to run migrations in the
Helm Job instead. The chart then sets `SPRING_FLYWAY_ENABLED=false` on the MCP
pods. If you apply the SQL outside the chart, leave the Job disabled and set
`SPRING_FLYWAY_ENABLED=false` in `mcp.env`.

When the Helm migration Job is enabled, Helm creates the SQL ConfigMap as a weight -10
pre-install/pre-upgrade hook, then runs Flyway at weight 0. The SQL remains mounted
until the Job finishes and is refreshed before the next migration. Provision the
database credential Secret before installation; hook pods do not use the chart's
ordinary ServiceAccount. Test a clean install and an upgrade adding SQL against
a disposable database before production. Render/lint checks alone do not verify
hook execution or database compatibility.

When upgrading from a chart that managed the SQL ConfigMap as an ordinary resource,
the migration hook can complete successfully before Helm deletes that former
ordinary resource with the same name. The ConfigMap may therefore be absent after
the first upgrade to hooks; the next migration hook recreates it.

For a single-instance upgrade, verify that
[older workers are stopped](#preserve-launch-ownership-before-replacing-controllers).
Use the original database, storage, identity and signing key in your values
files. Select a matching MCP image with V21 support. If your existing release
needs the companion installer, use `helm upgrade` for the
[managed home step](#initialize-the-managed-zap-home) with MCP disabled and
both values files. Confirm the migration and
[writer binding](#grant-access-and-bind-the-writer) before enabling MCP.

```bash
helm upgrade mcp-zap ./helm/mcp-zap-server \
  --namespace mcp-zap \
  --values postgres-values.yaml \
  --values custom-values.yaml \
  --set mcp.enabled=true
```

## Uninstalling

Before uninstalling, pause submissions, stop controllers and preserve required
workspace and PostgreSQL database state. The chart retains its workspace PVC by
default (`zap.persistence.retainOnDelete=true`). Check
`helm get manifest` for each chart-managed claim's stored
`helm.sh/resource-policy: keep` annotation before uninstalling. Helm's
uninstall filtering uses the stored release manifest; an annotation added only
to the live PVC does not guarantee retention during uninstall. Complete the
preservation migration above before removing an older release whose manifest
does not retain the claim.
A separately provisioned `existingClaim` is not managed by this release; adopting
a formerly chart-managed claim requires the preservation steps above. Hook SQL
ConfigMaps can remain
until the next migration hook replaces them and are not normally removed by Helm
uninstall. The first upgrade from an ordinary SQL ConfigMap has the deletion caveat
described above. List the release's remaining PVCs and migration ConfigMap,
back up required data, and delete them explicitly only when no longer needed.
Deleting the namespace removes its PVCs even when Helm retention is enabled;
backing-volume deletion then depends on the PV reclaim policy.

After completing those preservation checks:

```bash
helm uninstall mcp-zap --namespace mcp-zap
```

For reinstallation, identify the actual retained claims rather than relying on
names derived from a new release. Set `zap.persistence.existingClaim` to the
workspace claim in the release namespace with verified permissions and access
modes. Keep `postgres` in `mcp.profiles`, reconnect to the
preserved PostgreSQL database and apply pending migrations. History lives
in the job database. Preserve any separate
JWT-revocation database too.

Queue records live in the job database. Back up the report workspace separately.
Retaining launch state prevents unsafe duplicate starts; it does not
automatically resume held scans. Do not reinstall with empty recovery state to
escape a hold. Verify backup/restore and engine recovery separately.

## Monitoring

| Check | Default | What it tells you |
| --- | --- | --- |
| Liveness | TCP on the MCP port | The process accepts connections. An engine outage alone does not restart MCP. |
| Readiness and optional startup | `GET /actuator/health/readiness` | MCP accepts traffic and its PostgreSQL connection is healthy. The probe does not contact ZAP. |
| Aggregate diagnostics | `GET /actuator/health` | Checks application dependencies including the primary ZAP and its required network settings. Monitor this separately. |

If the primary ZAP goes offline, readiness can stay `UP` while aggregate health
reports `DOWN`. Reconnect to the same MCP Service and use the original Operation ID
to read the last saved status and any available report. Replicas need the same
signing secret, database and caller mappings. Only file reports also require
access to the same files. A ready pod cannot
guarantee that a specific report exists or that its engine can accept new work.

MCP checks ZAP's user agent, connection timeout and supported DNS TTL at startup,
on aggregate health requests and before outbound scan, import and authentication
test operations. Required settings still have to succeed for those operations.
MCP-to-ZAP API timeouts are configured separately under `mcp.zapClient`.

If an older image returns `401` or `404` for the new path, set both
`mcp.readinessProbe.httpGet.path` and `mcp.startupProbe.httpGet.path` to
`/actuator/health` until the image is upgraded. Remove these overrides after
upgrading, since they make routing depend on the primary ZAP again. Keep TCP
liveness independent of both dependencies.

Check deployment status:

```bash
# Get all resources
kubectl get all -n mcp-zap

# Check pod logs
kubectl logs -n mcp-zap -l app.kubernetes.io/name=mcp-server
kubectl logs -n mcp-zap -l app.kubernetes.io/name=zap-proxy

# Check pod status
kubectl describe pods -n mcp-zap -l app.kubernetes.io/instance=mcp-zap
```

## Troubleshooting

### ZAP Pod Not Starting

```bash
# Check ZAP logs
kubectl logs -n mcp-zap -l app.kubernetes.io/name=zap-proxy

# Check PVC status
kubectl get pvc -n mcp-zap

# Describe PVC for issues
kubectl describe pvc -n mcp-zap mcp-zap-mcp-zap-server-zap-pvc
```

### MCP Server Cannot Connect to ZAP

```bash
# Check MCP readiness, probe failures, and application diagnostics
kubectl get pods -n mcp-zap \
  -l app.kubernetes.io/name=mcp-server,app.kubernetes.io/instance=mcp-zap
kubectl describe pods -n mcp-zap \
  -l app.kubernetes.io/name=mcp-server,app.kubernetes.io/instance=mcp-zap
kubectl logs -n mcp-zap \
  -l app.kubernetes.io/name=mcp-server,app.kubernetes.io/instance=mcp-zap

# Verify the configured ZAP variable names without exposing secret values
MCP_DEPLOYMENT="$(kubectl get deployment -n mcp-zap \
  -l app.kubernetes.io/name=mcp-server,app.kubernetes.io/instance=mcp-zap \
  -o jsonpath='{.items[0].metadata.name}')"
kubectl get deployment -n mcp-zap "$MCP_DEPLOYMENT" \
  -o jsonpath='{range .spec.template.spec.containers[?(@.name=="mcp-server")].env[*]}{.name}{"\n"}{end}' \
  | grep '^ZAP_'

# Test service DNS and HTTP reachability from an existing MCP pod
MCP_POD="$(kubectl get pod -n mcp-zap \
  -l app.kubernetes.io/name=mcp-server,app.kubernetes.io/instance=mcp-zap \
  -o jsonpath='{.items[0].metadata.name}')"
ZAP_SERVICE="$(kubectl get service -n mcp-zap \
  -l app.kubernetes.io/name=zap-proxy,app.kubernetes.io/instance=mcp-zap \
  -o jsonpath='{.items[0].metadata.name}')"
kubectl exec -n mcp-zap "$MCP_POD" -c mcp-server -- \
  /usr/local/bin/http-healthcheck "http://${ZAP_SERVICE}:8090/" \
  && echo "ZAP service is reachable from the MCP pod"
```

The MCP runtime is distroless and has no in-container shell, `curl`, or `env`
executable. The last command executes only the image's built-in static HTTP
probe; it prints a diagnostic and exits non-zero when DNS, TCP, or HTTP fails.
If your Helm release or namespace is not `mcp-zap`, update the instance labels
and namespace in these commands.

### Horizontal Pod Autoscaler Not Working

```bash
# Check HPA status
kubectl get hpa -n mcp-zap

# Check metrics server
kubectl top pods -n mcp-zap

# If metrics server is not installed:
kubectl apply -f https://github.com/kubernetes-sigs/metrics-server/releases/latest/download/components.yaml
```

## Examples

### Example 1: Local Development (kind)

```bash
# Create kind cluster
kind create cluster --name mcp-dev
```

Then follow [Prepare Credentials](#prepare-credentials) and the
[local installation](#installation) above.
The local path keeps API-key authentication enabled.

### Example 2: AWS EKS + RDS (HA Queue Coordinator + JWT Revocation Store)

Provision an RDS database and supply its credentials and generated runtime
secrets through your deployment environment before running these commands.
Replace `databaseUrl` and the database CIDRs in the copied values file,
and add authorized scan-target egress. Supply
the database CA trust configuration required by `sslmode=verify-full`.
Provision an RWX PVC matching `zap.persistence.existingClaim`. For remote
access, provision a maintained TLS route and permit its source to reach MCP.
Use separate logins for `mcp-zap-rds` (MCP runtime), `mcp-zap-migrator`
(schema owner) and `mcp-zap-observer` (the companion). The first two Secrets
use the same key names with different values. For upgrades from a shared
login, [transfer ownership](#database-migrations-and-upgrade-commands) before
running the hook.
The database, ingress controller, certificates, filesystem and network
infrastructure are not created by this chart.

```bash
# Refuse empty deployment credentials
: "${RDS_USERNAME:?Set the database username}"
: "${RDS_PASSWORD:?Set the database password}"
: "${ZAP_API_KEY:?Set a generated ZAP API key}"
: "${MCP_API_KEY:?Set a generated MCP API key}"
: "${JWT_SECRET:?Set a generated JWT signing secret}"

# 1) Create the MCP runtime database Secret
kubectl create namespace mcp-zap-prod
kubectl create secret generic mcp-zap-rds \
  --namespace mcp-zap-prod \
  --from-literal=RDS_USERNAME="${RDS_USERNAME}" \
  --from-literal=RDS_PASSWORD="${RDS_PASSWORD}"

# 2) Provision mcp-zap-migrator (RDS_USERNAME and RDS_PASSWORD for Flyway)
# and mcp-zap-observer (the dedicated writer keys described above).
# Copy and edit the HA values, including databaseUrl and databaseEgress.
cp ./helm/mcp-zap-server/values-ha.yaml /tmp/mcp-zap-values-ha.yaml
$EDITOR /tmp/mcp-zap-values-ha.yaml

# values-ha.yaml keeps the MCP Service private and enables ClientIP affinity.
# Verify the RWX workspace claim before installation.

# 3) Create the runtime Secret
kubectl create secret generic mcp-zap-runtime \
  --namespace mcp-zap-prod \
  --from-literal=ZAP_API_KEY="${ZAP_API_KEY}" \
  --from-literal=MCP_API_KEY="${MCP_API_KEY}" \
  --from-literal=JWT_SECRET="${JWT_SECRET}"

# 4) Run the migration hook and initialize ZAP before enabling MCP
helm install mcp-zap ./helm/mcp-zap-server \
  --namespace mcp-zap-prod \
  --values /tmp/mcp-zap-values-ha.yaml \
  --set mcp.enabled=false

kubectl logs -n mcp-zap-prod deployment/mcp-zap-mcp-zap-server-zap -c install-companion-addon
```

**Before enabling any MCP replica**, verify the Flyway history through V21
on the intended database. Helm deletes successful migration Jobs. The hook
does not grant access or register logins. Use the migration owner to
[grant access and bind the writer](#grant-access-and-bind-the-writer) with
the runtime login from `mcp-zap-rds`, the writer from `mcp-zap-observer` and
the UUID logged above. Confirm the report function grants and reader
registration. Keep the same chart, values, credentials and ZAP home for
the next step so the hook finds no pending migrations.

```bash
helm upgrade mcp-zap ./helm/mcp-zap-server \
  --namespace mcp-zap-prod \
  --values /tmp/mcp-zap-values-ha.yaml \
  --set mcp.enabled=true

kubectl get pods -n mcp-zap-prod -l app.kubernetes.io/name=mcp-server
kubectl logs -n mcp-zap-prod -l app.kubernetes.io/name=mcp-server | grep -E "leadership acquired|leadership released"
```

### Example 3: Private MCP on GKE

Start with [values-gcp.yaml](values-gcp.yaml) for one private MCP replica.
Apply it after your [PostgreSQL values](#prepare-postgresql) for both the
staged installation and final upgrade. Check the monitoring namespace in
the MCP ingress rules and remove that peer if unused. For remote access,
configure a maintained TLS gateway or adapt the routing and network policy
from the [custom values example](#custom-values-file). Keep the GCP JWT
settings and add the required authentication routes.

## Security Best Practices

1. **Provision generated API keys** before installation
2. **Enable JWT authentication** for production deployments
3. **Use TLS/SSL** for external access (via Ingress or LoadBalancer)
4. **Enable sticky ingress or equivalent client affinity** for multi-replica OSS/local streamable MCP
5. **Keep ZAP private** and only expose the MCP endpoint
6. **Restrict network access** using NetworkPolicies or security groups
7. **Use Kubernetes secrets** for sensitive data instead of values.yaml
8. **Pin image tags** and review ZAP release updates regularly
9. **Verify image signatures and provenance** before recommending a release build
10. **Run the production checklist** before each rollout

## Support

For issues and questions:
- [GitHub issues](https://github.com/dtkmn/mcp-zap-server/issues)
- [Documentation](https://danieltse.org/mcp-zap-server/)
