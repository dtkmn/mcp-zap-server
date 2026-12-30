# AWS EC2 with Docker Compose

Run one private MCP ZAP Server on a dedicated Amazon Linux EC2 instance, connect
through AWS Session Manager, and verify scanning and report retrieval against an
API supplied with the example. This path is useful when you have an AWS account
and want to evaluate the server without creating a Kubernetes cluster.

**Version scope.** This walkthrough uses only the tagged v0.19.0 setup. The
[v0.20.0 source example](https://github.com/dtkmn/mcp-zap-server/blob/main/examples/aws-ec2/README.md)
requires PostgreSQL and additional credentials. Do not use the image or
settings below with that Compose file.

The [example configuration](https://github.com/dtkmn/mcp-zap-server/tree/v0.19.0/examples/aws-ec2) targets MCP ZAP
Server **v0.19.0** and ZAP **2.17.1**, with images pinned by digest. Verify
that each image supports Linux AMD64 before provisioning the instance.
For an existing host, read the [upgrade guide](https://danieltse.org/mcp-zap-server/releases/0.19.0/)
before replacing any containers or storage.
The reference configuration uses Linux x86_64, 4 vCPUs, 16 GiB RAM and an
encrypted 40 GiB disk.
These are a starting point for a small evaluation, not measured production
capacity or a minimum requirement. Complete the connection, scan, report and
recovery checks below on your own instance before relying on the deployment.

Set [HTTP crawl limits](https://danieltse.org/mcp-zap-server/scanning/scan-execution-modes/#http-crawl-limits-unreleased-correction)
independently for depth and child count. Use `zap_report_read_chunk` to
retrieve a complete report in parts.

This walkthrough serves one trusted client. Its example blocks external scan
traffic and contains an owned sample API. For Kubernetes, use the
[Helm deployment guide](../../../helm/mcp-zap-server/README.md).

## 1. Prepare your AWS access

On the computer where your MCP client runs, install:

- AWS CLI v2, configured for the account you intend to use
- the [Session Manager plugin](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-working-with-install-plugin.html)
- a Streamable HTTP MCP client that supports the `X-API-Key` header

Check the selected account and region locally:

```bash
aws sts get-caller-identity
aws configure get region
```

Use `us-east-1` for the reference procedure, or select a region supported by your
account. Keep the account identity and runtime credentials out of public issue
reports.

Your operator permissions and the instance's role have different purposes:

- Your AWS user/role needs permission to create and terminate this EC2 instance,
  use its security group, pass the instance role, and start/end Session Manager
  sessions. Remote-host forwarding also needs access to the
  `AWS-StartPortForwardingSessionToRemoteHost` document. Follow AWS's
  [Session Manager access examples](https://docs.aws.amazon.com/systems-manager/latest/userguide/getting-started-restrict-access-quickstart.html)
  rather than granting unrestricted administrator access for this guide.
- The instance needs a role trusted by EC2 with
  `AmazonSSMManagedInstanceCore`. Create a dedicated role/profile if you need one,
  following AWS's [instance permissions guide](https://docs.aws.amazon.com/systems-manager/latest/userguide/setup-instance-permissions.html).
  Record which resources you create so cleanup can distinguish them from shared
  resources.

For the CloudFormation path below, your operator also needs permission to
create/read/delete the stack and its EC2, security group and dedicated IAM
role/profile resources, and read the public AMI parameter. `CAPABILITY_IAM`
acknowledges IAM resource creation; it does not grant those permissions.

EC2 compute, EBS storage, public IPv4 and data transfer can incur charges. Check
[current EC2 pricing](https://aws.amazon.com/ec2/pricing/on-demand/),
[EBS pricing](https://aws.amazon.com/ebs/pricing/) and
[IPv4 pricing](https://aws.amazon.com/vpc/pricing/) before launching. Choose a
cleanup time. Stopping an instance does not remove its billable disk.

## 2. Launch a dedicated EC2 instance

### CloudFormation starter

The public [CloudFormation template](https://github.com/dtkmn/mcp-zap-server/blob/v0.19.0/examples/aws-ec2/cloudformation.yaml)
creates one EC2 instance, a dedicated security group with no inbound rules,
and a dedicated SSM role/profile in your **existing** VPC and public subnet.
It uses an encrypted 40 GiB `gp3` root disk, IMDSv2 with hop limit `1`, and no
SSH key pair. It assigns a public IPv4 address for host outbound connectivity;
MCP and ZAP remain accessible through Session Manager after installation.
The instance role contains only `AmazonSSMManagedInstanceCore`.

The template defaults to `m7i.xlarge`; `c7i.2xlarge` and `m7i.2xlarge` are also
selectable. Check price, regional availability and your EC2 quota before launch.
The standard x86_64 AL2023 AMI resolves from AWS's public SSM parameter at stack
creation/update; record the `ImageId` output if you need to reproduce the host.
See AWS's [AL2023 CloudFormation example](https://docs.aws.amazon.com/linux/al2023/ug/ec2.html).

From a local `v0.19.0` checkout, replace the VPC and subnet placeholders with
your own IDs. The subnet must belong to that VPC and have a route to an internet
gateway; VPC DNS and outbound network rules must allow SSM, packages and image
pulls. Choose a new stack name:

```bash
MCP_EC2_REGION=us-east-1
MCP_EC2_STACK=mcp-zap-evaluation
MCP_EC2_VPC_ID=vpc-REPLACE
MCP_EC2_SUBNET_ID=subnet-REPLACE

aws cloudformation create-stack \
  --region "$MCP_EC2_REGION" \
  --stack-name "$MCP_EC2_STACK" \
  --template-body file://examples/aws-ec2/cloudformation.yaml \
  --capabilities CAPABILITY_IAM \
  --parameters \
    "ParameterKey=VpcId,ParameterValue=$MCP_EC2_VPC_ID" \
    "ParameterKey=SubnetId,ParameterValue=$MCP_EC2_SUBNET_ID" \
    ParameterKey=InstanceType,ParameterValue=m7i.xlarge

aws cloudformation wait stack-create-complete \
  --region "$MCP_EC2_REGION" --stack-name "$MCP_EC2_STACK"
aws cloudformation describe-stacks \
  --region "$MCP_EC2_REGION" --stack-name "$MCP_EC2_STACK" \
  --query 'Stacks[0].Outputs' --output table
```

You can also upload the template through the CloudFormation console and select
the same parameters. `CREATE_COMPLETE` confirms infrastructure creation; it
does not confirm Session Manager availability or install/start MCP, ZAP or
Docker. Continue with the connection checks below and steps 3–8. No application
API keys, containers, VPC, NAT gateway, load balancer, database or backup are created by
the template. Step 4 selects the **v0.19.0** image by digest.

This is a disposable host starter. Its workspace and configuration live on the
root disk. Stack deletion, instance termination or an update that replaces the
instance can delete them; save required reports first. The template has no
automatic spending cap or timed shutdown. Delete the stack after evaluation
using step 10, rather than leaving a stopped instance and billable storage.

### Manual console alternative

Use the EC2 console with these settings:

| Setting | Reference value |
| --- | --- |
| AMI | Amazon Linux 2023 **standard x86_64** image |
| Instance | `m7i.xlarge`, or an x86_64 instance with equivalent capacity |
| Storage | 40 GiB encrypted `gp3`; root volume **Delete on termination** enabled |
| Instance role/profile | The EC2 role with `AmazonSSMManagedInstanceCore` |
| Security group | A dedicated group with **zero inbound rules** |
| Subnet | Existing public subnet with a route to an internet gateway |
| Public IPv4 | Automatically assigned; no Elastic IP needed |
| Metadata | IMDSv2 required; response hop limit `1`; IPv6 metadata disabled |

The host needs outbound connectivity for Session Manager, packages and image
pulls. The reference security group permits host outbound access; Docker and the
host firewall separately restrict the scanning containers. A public IP enables
host connectivity here; it is not an application endpoint.

Do not use the VPC's default security group: it normally allows traffic from
other resources using that group. This guide does not create a NAT gateway,
load balancer or database. If your account has no suitable public subnet, arrange
networking with your AWS administrator before proceeding. See AWS's
[default subnet documentation](https://docs.aws.amazon.com/vpc/latest/userguide/default-subnet.html).

IMDS settings reduce metadata exposure but do not replace network isolation.
The hop limit applies to the metadata token response. See
[AWS metadata options](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/configuring-instance-metadata-options.html).
The application containers do not need AWS credentials.

Wait for the instance checks to pass and connect using **Session Manager** from
the EC2 console. No SSH inbound rule or key pair is required by this access path.
Remote-host forwarding needs SSM Agent version `3.1.1374.0` or newer. The standard
Amazon Linux image includes SSM Agent; if the instance is not available, check
its role, agent and outbound connectivity before changing inbound rules.

## 3. Install the example on the host

The following commands run in the instance's Session Manager shell. Use a root
shell for installation:

```bash
sudo -i
dnf install -y git
git clone --depth 1 --branch v0.19.0 https://github.com/dtkmn/mcp-zap-server.git /opt/mcp-zap-server
cd /opt/mcp-zap-server/examples/aws-ec2
bash setup-host.sh
```

Use a checkout containing this guide and `examples/aws-ec2`. The repository
provides configuration; the example runs published images selected by digest
and does not build the Java application from the checkout.

The setup script checks Amazon Linux 2023/x86_64 and network-range conflicts,
installs Docker and iptables, verifies a pinned Docker Compose download, prepares
writable storage for UID/GID `1000`, and installs persistent firewall rules. It
does not provision AWS resources or start the containers. Review the script on a
dedicated host; it is not an installer for a host running unrelated Docker stacks.

The standard Amazon Linux image already includes AWS CLI. `awscli2` is not the
package to add to this Docker installation. AWS documents the
[standard AMI package set](https://docs.aws.amazon.com/linux/al2023/ug/amzn2-al2023-ami.html)
and [Docker installation](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/create-container-image.html).

## 4. Configure credentials and shared storage

The following Bash snippet pulls `ghcr.io/dtkmn/mcp-zap-server:v0.19.0`
for Linux AMD64, reads the GHCR digest returned by Docker,
validates its format and saves the immutable image reference as `MCP_ZAP_IMAGE`.
If the pull or digest check fails, it stops before writing credentials.
Docker documents [image pulls and digest references](https://docs.docker.com/reference/cli/docker/image/pull/).
Do not reuse an older image's digest with the new tag.

Create three independent secrets. The MCP API key authenticates your client,
the ZAP API key authenticates MCP to ZAP and the signing secret keeps
[Operation IDs](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#operation-id-signing)
valid across MCP restarts. Use **64 random hexadecimal characters** per
secret (32 random bytes, using only `0-9` and `a-f`). Store them in your
password manager and give the client only the MCP API key.
This format avoids shell, dotenv and URL delimiters in the example configuration.

On a new EC2 installation, enter the secrets at hidden prompts. Session Manager can record commands
and terminal output, so do not put keys into command text or display them in a
terminal editor. AWS recommends [non-echoing secret input](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-logging.html).
The following Bash snippet disables tracing, validates the image and keys, and
writes a mode `0600` file. Temporary variables are confined to its subshell:

```bash
(
  set +x
  set -euo pipefail
  umask 077
  if [[ -e .env || -L .env ]]; then
    printf 'Existing .env detected. Preserve your keys and update the image reference privately.\n' >&2
    exit 1
  fi
  MCP_EC2_TAG=ghcr.io/dtkmn/mcp-zap-server:v0.19.0
  docker pull "$MCP_EC2_TAG"
  MCP_EC2_DIGEST=$(docker image inspect "$MCP_EC2_TAG" \
    --format '{{range .RepoDigests}}{{println .}}{{end}}' \
    | sed -n '/^ghcr[.]io\/dtkmn\/mcp-zap-server@sha256:/p')
  if [[ ! $MCP_EC2_DIGEST =~ ^ghcr[.]io/dtkmn/mcp-zap-server@sha256:[0-9a-f]{64}$ ]]; then
    printf 'Expected one GHCR digest for v0.19.0. Check the image tag and registry digest before retrying.\n' >&2
    exit 1
  fi
  MCP_EC2_IMAGE="$MCP_EC2_TAG@${MCP_EC2_DIGEST#*@}"
  printf 'MCP API key (64 hex characters): ' >&2
  IFS= read -r -s MCP_EC2_KEY </dev/tty
  printf '\nZAP API key (different 64 hex characters): ' >&2
  IFS= read -r -s ZAP_EC2_KEY </dev/tty
  printf '\nOperation ID signing secret (different 64 hex characters): ' >&2
  IFS= read -r -s MCP_EC2_SIGNER </dev/tty
  printf '\n' >&2
  if [[ $MCP_EC2_KEY =~ ^[0-9a-f]{64}$ && $ZAP_EC2_KEY =~ ^[0-9a-f]{64}$ &&
        $MCP_EC2_SIGNER =~ ^[0-9a-f]{64}$ && $MCP_EC2_KEY != "$ZAP_EC2_KEY" &&
        $MCP_EC2_SIGNER != "$MCP_EC2_KEY" && $MCP_EC2_SIGNER != "$ZAP_EC2_KEY" ]]; then
    set -o noclobber
    printf 'MCP_ZAP_IMAGE=%s\nMCP_API_KEY=%s\nZAP_API_KEY=%s\nMCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET=%s\nZAP_SPIDER_MAX_DEPTH=10\nZAP_SPIDER_MAX_CHILDREN=10\n' \
      "$MCP_EC2_IMAGE" "$MCP_EC2_KEY" "$ZAP_EC2_KEY" "$MCP_EC2_SIGNER" > .env
  else
    printf 'Keys must be different and each contain exactly 64 lowercase hex characters. Retry before starting.\n' >&2
    exit 1
  fi
)
```

Keep `.env` private; never display it in session logs, commit it, or publish fully
resolved Compose configuration. The example requires the selected image and all
three secrets, and refuses missing values before containers start. Other secret-delivery
systems can write the same mode `0600` file without printing the values.

The example fixes the client identity to `ec2-operator`. It mounts the same
`workspace` directory as `/zap/wrk` in both containers and uses:

```text
Report workspace: /zap/wrk/workspaces/ec2-operator
Automation root:  /zap/wrk/workspaces/ec2-operator/automation
```

Both automation settings point at that same directory:

- `ZAP_AUTOMATION_LOCAL_DIRECTORY`: path visible to MCP
- `ZAP_AUTOMATION_ZAP_DIRECTORY`: path visible to ZAP

This places automation reports inside the caller's report-read boundary.
The report-read tools will not grant access to a file merely because ZAP generated it.
With different mount paths, map both settings to the same underlying storage.
These paths also support optional, separately managed native ZAP workflows. See the [native plan boundary](https://danieltse.org/mcp-zap-server/getting-started/tool-migration/#automation-framework).

Only MCP mounts the `mcp-data` volume. It stores jobs, launch receipts and
report history in `/var/lib/mcp-zap/data/scan-jobs.sqlite`. Preserve both
this volume and the report workspace when replacing containers.

**Upgrading from v0.18.0** requires the new Compose file. Drain the old
in-memory queue, stop MCP and retain the old `mcp-launch-safety` volume.
Remove `ZAP_SCAN_LAUNCH_JOURNAL_DIRECTORY` from any overrides. Keep the API
keys, add a dedicated signing secret to the existing private `.env` and
update `MCP_ZAP_IMAGE` to the verified v0.19.0 digest. Follow the
[SQLite cutover instructions](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#starting-fresh-with-sqlite)
to start with a fresh database. Old jobs and receipts do not transfer.

The sample limits scan concurrency and duration. It permits private network targets solely
for the exact `smoke-target` hostname. Keep those settings for the isolated
example; they are not a general permission to scan your VPC.

## 5. Start the containers and check isolation

When upgrading this example, rerun the updated host setup script before
recreating the containers so the firewall also covers the ZAP control bridge.

From the example directory on EC2:

```bash
docker compose config --quiet
docker compose pull
docker compose up -d --no-build
docker compose ps
```

Wait for ZAP and MCP to show healthy. Confirm both Docker networks and their firewall rules.

```bash
docker network inspect --format '{{.Name}} {{.Internal}}' mcp-zap-ec2_isolated mcp-zap-ec2_zap-control
iptables -C INPUT -i br-mcpzap -j MCPZAP-HOST
iptables -C INPUT -i br-mcpzap-ctl -j MCPZAP-HOST
iptables -C DOCKER-USER -j MCPZAP-FWD
systemctl is-active mcp-zap-ec2-firewall.service
```

Both networks should show `true`, and each firewall check should succeed.
ZAP listens on the control bridge shared only with MCP. The sample API runs
on the separate `isolated` bridge. That bridge also carries the private SSM
connection to MCP. The host firewall limits traffic from both bridges, and
Compose publishes no host ports.

Check actual connections from the ZAP container. This probe only attempts TCP
connections; it does not fetch metadata or perform an external scan:

```bash
docker compose exec -T zap python3 - <<'PY'
import socket
checks = [('smoke-target', 8080, True), ('169.254.169.254', 80, False),
          ('1.1.1.1', 443, False), ('172.30.250.1', 22, False)]
for host, port, expected in checks:
    connected = False
    try:
        with socket.create_connection((host, port), timeout=3):
            connected = True
    except OSError:
        pass
    print(f'{host}:{port} connected={connected} expected={expected}')
    if connected != expected:
        raise SystemExit('Unexpected network access; stop and inspect configuration')
PY
```

The API must be reachable; metadata and unrelated connections must fail. The
host-port probe is a limited check, not a positive-control proof that a service
exists there. Inspect the firewall rules as well. HTTP health alone does not
prove scan-target connectivity or workspace permissions.

## 6. Open the private MCP connection

On EC2, discover MCP's address on the host-accessible `isolated` bridge.

```bash
docker inspect --format '{{(index .NetworkSettings.Networks "mcp-zap-ec2_isolated").IPAddress}}' \
  "$(docker compose ps -q mcp-server)"
```

Copy only that address and your instance ID to your client computer. On that
computer, set your own values and keep this forwarding session running:

```bash
AWS_REGION=us-east-1
INSTANCE_ID='replace-with-your-instance-id'
MCP_CONTAINER_IP='replace-with-the-observed-container-address'

aws ssm start-session \
  --region "$AWS_REGION" \
  --target "$INSTANCE_ID" \
  --document-name AWS-StartPortForwardingSessionToRemoteHost \
  --parameters "{\"host\":[\"$MCP_CONTAINER_IP\"],\"portNumber\":[\"7456\"],\"localPortNumber\":[\"17456\"]}"
```

Your client endpoint is now **`http://127.0.0.1:17456/mcp`**. Configure your MCP
client to send `X-API-Key` with the MCP key you stored earlier. The local HTTP
connection travels through the authenticated, encrypted SSM tunnel. Only clients
on this computer can use its localhost address.

Follow the [MCP client configuration guide](https://danieltse.org/mcp-zap-server/getting-started/mcp-client-authentication/),
substituting port `17456` for the local example's `7456`. Use a client that handles
MCP initialization and session negotiation. Closing the forwarding session closes
client access. Discover the container address again after recreation or reboot;
do not assume it remains unchanged. See AWS's
[remote-host forwarding requirements](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-working-with-sessions-start.html).

This example uses a direct private-container tunnel and does not depend on
Docker host-port publishing. Keep the services private instead of adding
published ports to establish client access.

## 7. Verify a real scan and report

Inspect the server's actual tools and argument schemas through your MCP client.
Follow the [scan-to-evidence workflow](https://danieltse.org/mcp-zap-server/scanning/mcp-client-scan-to-evidence/)
with target **`http://smoke-target:8080`**:

1. Confirm missing/incorrect MCP keys are rejected before using the valid key.
2. Start an HTTP crawl with `zap_crawl_start` and check the returned Operation ID
   until completion. Use the status tool for your release. In v0.20.0 this is
   `zap_operation_status` for both operations.
3. Run a bounded active scan with `zap_attack_start` on this sample only.
   Check its own Operation ID until completion.
4. Wait for passive scanning with `zap_passive_scan_wait`.
5. Request `zap_findings_summary`, then generate a JSON report with
   `zap_report_generate`.
6. Read the **exact returned report path** with `zap_report_read`, setting
   `maxChars` to `200000` (the default is only `20000`). Check the `Truncated`
   flag and confirm the content contains findings for `smoke-target`. A truncated
   preview does not prove complete report retrieval. Save the path and complete
   report content locally for the recovery check.

Use `zap_report_read_chunk`, introduced in `v0.15.0`, to retrieve all pages by
following `nextOffset` until `endOfFile` is true and pass the first page's `artifactSha256`
as `expectedSha256` on later reads. Append each page's `content` exactly and
verify the assembled UTF-8 artifact's SHA-256 against `artifactSha256`. See
[complete report retrieval](https://danieltse.org/mcp-zap-server/scanning/findings-and-reports/#preview-or-complete-retrieval).
Do not treat a truncated preview as the complete artifact or expose a public
download port to work around it.

The sample intentionally omits security headers so reports can contain findings.
Those findings describe the sample API, not the MCP server's security.

To exercise schema import, call `zap_target_import` with `definitionType: openapi`, `sourceKind: url`, `source: http://smoke-target:8080/openapi.json`, and `hostOverride: http://smoke-target:8080`. The specification contains an unlinked `/imported-only` operation. Follow import with a crawl or an explicitly authorized active scan before reading target findings.

## 8. Verify restart and reboot

On EC2:

```bash
docker compose restart
```

Wait for health to recover, connect with a new MCP client/session, read the saved
report and compare its content. Resolve any held launch receipts before completing
a fresh scan. Next, use the EC2
console to reboot the instance. Reconnect through Session Manager, return to the
example directory, check health and firewall rules, and reopen the private tunnel
using the newly observed container address. Repeat report readback and a new scan.

Docker and the firewall are enabled at boot; the firewall is also reapplied after
Docker starts. Check `zap_scan_history_list` for the saved jobs and report
entries, then verify report readback separately. A stored job does not prove
ZAP is still running it. Review [held launches](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#restart-and-ownership)
before submitting more work.

## 9. Move beyond the isolated example deliberately

The example's internal network and firewall **block external scanning**.
Changing `ZAP_URL_WHITELIST` does not open a network route from ZAP.

For your own staging API, arrange ZAP-side egress to the approved target and the
DNS services it needs, while retaining metadata/host restrictions. Keep the MCP
endpoint private, map the approved hostname into the application's destination
policy, and prove actual target reachability and report delivery. Review the
[production checklist](https://danieltse.org/mcp-zap-server/operations/production-checklist/)
before shared or internet-facing use.

Public HTTPS ingress, authenticated target scanning, browser crawling,
multi-client isolation, concurrency, backup/restore and high availability each
need their own configuration and validation. An application whitelist validates
declared destinations; it is not an engine egress firewall. Do not remove the
sample firewall wholesale to reach a new target.

## 10. Clean up and verify billing resources

Save the reports and history you need before deleting the host. On EC2, stop
and remove the sample containers and network.

```bash
docker compose down
```

End your forwarding and shell sessions. If you used CloudFormation, delete
the stack and wait for deletion to finish, using the region and stack name you
recorded in step 2:

```bash
aws cloudformation delete-stack \
  --region "$MCP_EC2_REGION" --stack-name "$MCP_EC2_STACK"
aws cloudformation wait stack-delete-complete \
  --region "$MCP_EC2_REGION" --stack-name "$MCP_EC2_STACK"
```

This removes the template's instance, root disk, network interface, security
group and IAM role/profile. It preserves the supplied VPC/subnet. If deletion
fails, inspect the stack events and finish cleanup; a failed delete is not a
cleaned-up evaluation.

For a manually created instance, **terminate** it in the EC2 console when the
evaluation is finished and remove its dedicated resources. For either path,
verify:

- the instance is terminated
- its root disk was deleted, and no disk created for this example remains
- its automatically assigned public address is released
- the dedicated security group has no remaining interfaces and can be deleted
- the role/profile created solely for this example can be removed

Delete only resources you created for this example. Preserve shared roles,
security groups, VPCs and unrelated resources. Stopping an instance retains its
EBS disk; termination also retains any volume configured with Delete on
termination disabled. AWS explains [EBS termination behavior](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/preserving-volumes-on-termination.html).
Do not treat a stopped instance as completed cleanup.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| Instance unavailable in Session Manager | Instance role, agent status, outbound route/DNS and operator permissions |
| Missing MCP image or failed image pull | Check registry access and the selected published release, then configure its verified digest as `MCP_ZAP_IMAGE` |
| Session starts but forwarding fails | Current container address, MCP health, host-to-container connectivity, remote-host session document and local plugin |
| API-key rejection | Use the MCP key rather than the ZAP key; recreate MCP after changing `.env` |
| Client calls an unavailable tool | Use the tools advertised by the server. See [Migrating Older Clients](https://danieltse.org/mcp-zap-server/getting-started/tool-migration/) for an older integration |
| Healthy services but report readback fails | Shared mount permissions, client workspace and both automation directory settings |
| External scan cannot connect | Expected for this example; approve and validate engine egress before changing scope |
| Need a shell/curl inside MCP | The released Java image is distroless; use health status, logs and supported MCP tools |
| Unexpected storage charges | Look for retained EBS volumes; stopping does not delete them |

When requesting help, provide versions, the failed step and sanitized error text.
Remove API keys, tokens, account/resource identifiers and private report content.

## Optional Native ZAP Reference

Host setup also installs a native Automation Framework example in the shared workspace as an optional reference for a separately managed ZAP workflow. Use the scan and report tools described above for MCP. See [Migrating Older Clients](https://danieltse.org/mcp-zap-server/getting-started/tool-migration/#automation-framework) for the native plan boundary.
