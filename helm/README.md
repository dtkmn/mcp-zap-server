# Helm Charts

This directory contains Helm charts for deploying MCP ZAP Server to Kubernetes.

Use the chart from the same release as your MCP image. Its `appVersion` sets
the default image tag. See
[chart and image versions](mcp-zap-server/README.md#chart-and-image-versions).

## Quick Start

### Prerequisites

- Kubernetes 1.36 or later
- Helm 4.3.3 or later, using a [supported Helm and Kubernetes pair](https://helm.sh/docs/topics/version_skew/)
- kubectl configured
- PostgreSQL 16 or later with the [database roles and Secrets](mcp-zap-server/README.md#prepare-postgresql)
- A private persistent volume for each managed ZAP home

These requirements apply to the chart in this checkout, including single-instance
installs. For older releases, use the prerequisites supplied with that release.

### Installation

Follow the chart's [credential preparation and installation guide](mcp-zap-server/README.md#installation).
It contains the complete API-key and JWT examples, including the required
Kubernetes Secret references. Its commands run from the repository root and
use `./helm/mcp-zap-server` as the chart path.

All supplied profiles keep MCP on a private `ClusterIP` Service. Use the
documented port-forward for local access to `http://localhost:7456/mcp`.
For remote access, use a maintained TLS gateway or
[configure a TLS Ingress](mcp-zap-server/README.md#custom-values-file).
Allow traffic to MCP only from the intended sources. Keep ZAP private.

## Architecture

The Helm chart deploys:

1. **ZAP Proxy** (1 pod)
   - One Deployment with a persistent home
   - Private home for the companion and persistent instance identity
   - 2-4GB RAM

2. **MCP Server** (1 pod by default)
   - Streamable MCP sessions are stored in memory per replica
   - Jobs, scan history and [automatic reports](mcp-zap-server/README.md#postgresql-reports) use PostgreSQL (`mcp.profiles: [postgres]`)
   - Multiple replicas require session affinity and shared PostgreSQL storage
   - Auto-scaling is disabled by default
   - 512Mi memory request and 1Gi limit by default

## Documentation

See [mcp-zap-server/README.md](mcp-zap-server/README.md) for detailed documentation.

## Chart Structure

```
mcp-zap-server/
├── Chart.yaml              # Chart metadata
├── values.yaml             # Default configuration values
├── templates/
│   ├── _helpers.tpl        # Template helpers
│   ├── zap-deployment.yaml # ZAP proxy deployment
│   ├── zap-service.yaml    # ZAP service
│   ├── zap-pvc.yaml        # ZAP persistent volume claim
│   ├── zap-home-pvc.yaml   # Private ZAP home
│   ├── mcp-deployment.yaml # MCP server deployment
│   ├── mcp-service.yaml    # MCP service
│   ├── mcp-hpa.yaml        # Horizontal pod autoscaler
│   ├── mcp-ingress.yaml    # Ingress (optional)
│   ├── configmap.yaml      # Configuration
│   └── serviceaccount.yaml # Service account
└── README.md               # Detailed documentation
```

## Customization

Use the chart's [custom values example](mcp-zap-server/README.md#custom-values-file)
to keep credential references, ingress, and network policy together. Read the
[multi-replica requirements](mcp-zap-server/README.md#streamable-mcp-ha-exposure)
before changing the replica count or enabling autoscaling.

## Upgrading

Before upgrading to v0.20.0, [migrate any ingress-nginx route](mcp-zap-server/README.md#migrate-from-ingress-nginx).
Applying the new HA or GCP values can remove an existing Helm-managed Ingress.

Follow the [v0.20.0 upgrade guide](../docs/releases/RELEASE_NOTES_0.20.0.md).
Drain the queue and [stop all older MCP workers](mcp-zap-server/README.md#preserve-launch-ownership-before-replacing-controllers).
Keep the original PostgreSQL database, file mounts, client mappings and signing
Secret. SQLite data does not transfer automatically.

Apply [PostgreSQL migrations through V21](mcp-zap-server/README.md#database-migrations-and-upgrade-commands).
Configure the dedicated companion writer Secret and PostgreSQL egress.
For an existing release, use `helm upgrade` with `mcp.enabled=false` for the
[managed home step](mcp-zap-server/README.md#initialize-the-managed-zap-home).
[Verify grants and writer binding](mcp-zap-server/README.md#grant-access-and-bind-the-writer)
before enabling MCP. Automatic saving defaults to on for fresh schemas.
Existing installations can opt in with `mcp.reports.autoSave=true`.

Read the [workspace preservation procedure](mcp-zap-server/README.md#preserve-the-workspace-before-changing-claims)
before moving a `0.13.0` chart-managed PVC to `existingClaim` or the HA reference's
RWX storage. Protect the actual live old claim before changing ownership, back up
with writers quiesced, and verify restored data and both workloads before retiring
the old volume. Setting `retainOnDelete=true` during the same upgrade does not
protect a PVC omitted from the new manifest.

Use the same storage, credential references and reviewed values in both
stages. Follow the [final upgrade commands](mcp-zap-server/README.md#database-migrations-and-upgrade-commands)
for your deployment.

## Uninstalling

```bash
helm uninstall mcp-zap --namespace mcp-zap
```

Review the stored Helm release manifest and backup before uninstalling, especially
for older charts. A keep annotation added only to the live PVC does not establish
uninstall retention; use the detailed guide's preservation procedure first.
Namespace deletion is a separate, destructive cleanup step: it
removes PVCs even when Helm retention is enabled, and a PV reclaim policy of
`Delete` can also remove backing storage. Keep the namespace until its remaining
data and resources can be retired deliberately; follow the
[storage and uninstall guidance](mcp-zap-server/README.md#uninstalling).
