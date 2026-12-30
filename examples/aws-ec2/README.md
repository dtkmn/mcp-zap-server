# Private EC2 example

This example targets MCP ZAP Server `v0.20.0` and ZAP 2.17.1.
It uses a dedicated Amazon Linux 2023 x86_64 instance
and serves one trusted MCP client through AWS Session Manager. It publishes no
container ports. The included `smoke-target`
is an owned API for checking crawling, OpenAPI import and reports
without granting scanning containers Internet access.

Use the digest of a matching source build until the v0.20.0 image is available.
Use `.env.example` as a template. In the private `.env`, set `MCP_ZAP_IMAGE`
to that digest reference and provide four distinct PostgreSQL passwords,
the API keys and the signing secret. The bootstrap and MCP services must use
the same image.
Follow the [PostgreSQL upgrade instructions](../../docs/src/content/docs/operations/scan-queue-retry-policy.md#moving-to-postgresql)
before changing an existing installation.

For the [v0.19.0 walkthrough](../../docs/operator/runbooks/AWS_EC2_COMPOSE_GUIDE.md),
use the [matching example files](https://github.com/dtkmn/mcp-zap-server/tree/v0.19.0/examples/aws-ec2).
Its image and storage settings are incompatible with this checkout.

| File | Purpose |
| --- | --- |
| `compose.yaml` | Required MCP image reference, pinned supporting images, private ZAP control network, isolated target network, memory limits and aligned workspace paths. |
| `.env.example` | Required MCP image digest, separate MCP and ZAP API keys, PostgreSQL passwords, a persistent Operation ID signing secret and default crawl limits. |
| `setup-host.sh` | Root-only host preparation for Amazon Linux 2023 x86_64. |
| `firewall.sh` | Bridge-scoped host/forward rules, installed persistently by host setup. |
| `smoke-api.py` | Minimal internal scan fixture; never expose its port. |
| `automation-plan.yaml` | Native ZAP plan example for a separately managed Automation Framework workflow. |

Run `sudo bash ./setup-host.sh` from this directory. The script installs Docker
and a checksum-verified Compose binary, prepares the writable UID/GID 1000
workspace, and applies firewall rules before Docker starts and after each Docker
restart. It does not create AWS resources, generate credentials, or start
containers. It assumes a fresh, dedicated host using Docker's default iptables
backend; do not use it to reconfigure a shared Docker host.

## Optional Native ZAP Reference

Host setup also copies `automation-plan.yaml` to
`workspace/workspaces/ec2-operator/automation/example-plan.yaml`, owned by
UID/GID 1000 with mode 0640. Both containers see this plan at
`/zap/wrk/workspaces/ec2-operator/automation/example-plan.yaml`. Treat this as an optional reference for a separately managed native ZAP workflow. Use the crawl and active scan tools against the MCP fixture, then retrieve the results with the report tools. Re-running
host setup restores the example plan from this source file.

## Workspace and Identity

The client identity `ec2-operator` is fixed in Compose. If you change it, change
both automation directories to the matching `workspaces/<client-id>/automation`
path. Use the MCP container address on the `mcp-zap-ec2_isolated` network
for SSM remote-host forwarding. Docker may assign a different address when
a container is recreated.

The `postgres-data` volume stores the PostgreSQL queue, report history, and companion scan observations.
Keep it, `./zap-home`, and the shared report workspace across container replacements.
Keep the same `MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET` so Operation IDs
remain valid.

Stop the application with `sudo docker compose down` from this directory. The
host workspace, `.env` and named database volume remain on disk. For a temporary trial, terminate the
dedicated EC2 instance and verify its root volume is deleted, then remove only
the IAM and security-group resources created for it. Stopping EC2 alone does not
remove its storage charges. Firewall files are host configuration and disappear
when that dedicated instance is terminated.
