# GitLab CI Integration

Use the template, helper and scanner image from the same release.
Use `v0.20.0` in `MCP_SERVER_IMAGE` with these files once that release is
available. Until then, use an image built from the same source or keep the
[v0.19.0 files and image](https://github.com/dtkmn/mcp-zap-server/blob/v0.19.0/docs/integrations/GITLAB_CI_INTEGRATION.md)
together.

Since v0.19.0, the template omits HTTP seed replay and keeps ZAP port `8090`
inside the Compose network. When upgrading, remove the old replay variables
and update consumers of `ci_gate_result/v2` to `ci_gate_result/v3`.
See [Contract Migration](../scanning/CI_GATE_CONTRACTS.md#contract-migration).

It reuses the shared MCP helper in [`.github/actions/zap-security-gate/mcp_zap_gate.py`](../../.github/actions/zap-security-gate/mcp_zap_gate.py), but packages the surrounding runner logic as GitLab-friendly examples under:

- [`examples/gitlab/zap-security-gate.gitlab-ci.yml`](../../examples/gitlab/zap-security-gate.gitlab-ci.yml)
- [`examples/gitlab/run-zap-security-gate.sh`](../../examples/gitlab/run-zap-security-gate.sh)
- [`examples/gitlab/docker-compose.gitlab-ci.yml`](../../examples/gitlab/docker-compose.gitlab-ci.yml)

The artifact contracts emitted by that helper are defined in [CI Gate Contracts](../scanning/CI_GATE_CONTRACTS.md).

<a id="current-status"></a>

## Runner Preparation

The GitLab files are example templates that reuse the shared MCP helper.
Validate runner permissions, service connectivity, secrets and artifact handling
in your own GitLab project before using them as a release gate.

## What The GitLab Template Does

The GitLab flow follows the same scan and findings sequence as the GitHub Actions template:

1. start ZAP and `mcp-zap-server`
2. run `zap_crawl_start`
3. wait for the crawl with its Operation ID
4. run `zap_attack_start` when enabled
5. wait for the active scan with its own Operation ID
6. drain passive analysis with `zap_passive_scan_wait`
7. save findings summary and snapshot artifacts
8. compare the normalized snapshot against the baseline file when present
9. generate a report with `zap_report_generate`

The v0.20.0 helper requires `zap_operation_status` in `tools/list` before starting work. Keep the v0.19.0 helper for the v0.19.0 server. The helper starts scans, checks their status, and generates reports. It uses `tools/list` to check for snapshot support. The current server supports snapshots. Older servers without snapshots cannot enforce a baseline comparison. The helper never falls back to retired direct-start tools.

Artifacts are written into `.zap-artifacts/` by default and uploaded as GitLab job artifacts.

The v0.20.0 stack uses a private PostgreSQL service and a `postgres-data`
volume. Keep database files and credentials out of uploaded artifacts.
On persistent runners, review [Moving to PostgreSQL](../src/content/docs/operations/scan-queue-retry-policy.md#moving-to-postgresql)
before replacing an older stack.

## Copy The Template

Start from [`examples/gitlab/zap-security-gate.gitlab-ci.yml`](../../examples/gitlab/zap-security-gate.gitlab-ci.yml).

If you use this repository directly in GitLab, copy that file into your project root as `.gitlab-ci.yml`.

If you only want the security gate job inside another GitLab pipeline, copy:

- `examples/gitlab/zap-security-gate.gitlab-ci.yml`
- `examples/gitlab/run-zap-security-gate.sh`
- `examples/gitlab/docker-compose.gitlab-ci.yml`
- `.github/actions/zap-security-gate/mcp_zap_gate.py`

## Minimal Example

```yaml
stages:
  - security

variables:
  DOCKER_HOST: tcp://docker:2375
  DOCKER_TLS_CERTDIR: ""
  MCP_SERVER_IMAGE: ghcr.io/dtkmn/mcp-zap-server:<release-tag>
  ZAP_TARGET_URL: https://staging.example.com
  ZAP_BASELINE_FILE: .zap/baselines/main-findings.json
  ZAP_BASELINE_MODE: seed
  ZAP_FAIL_ON_NEW_FINDINGS: "false"

zap_security_gate:
  stage: security
  image: docker:27-cli
  services:
    - name: docker:27-dind
      command: ["--tls=false"]
  before_script:
    - apk add --no-cache bash curl python3
  script:
    - bash examples/gitlab/run-zap-security-gate.sh
  artifacts:
    when: always
    paths:
      - .zap-artifacts/
```

## Required Variables

Important variables used by the wrapper script:

- `ZAP_TARGET_URL`: required target URL reachable from the ZAP container
- `MCP_SERVER_IMAGE`: required pinned release tag or sha256 digest for the MCP
  server image. Bare refs, malformed digests, mutable tags such as `latest`,
  `dev`, and `main`, and placeholder refs such as `<release-tag>` are rejected
  before Docker starts.
- `ZAP_BASELINE_FILE`: optional path to a prior `zap_findings_snapshot` JSON file
- `ZAP_BASELINE_MODE`: `seed` allows first-run baseline review; `enforce`
  fails when `ZAP_FAIL_ON_NEW_FINDINGS=true` but no comparable findings diff can
  be produced, including changed or unknown scanner provenance
- `ZAP_SUPPRESSIONS_FILE`: optional path to a `ci_gate_suppressions/v1` JSON file
- `ZAP_FAIL_ON_NEW_FINDINGS`: `true` or `false`
- `ZAP_MAX_NEW_FINDINGS`: integer threshold for the diff gate
- `ZAP_RUN_ACTIVE_SCAN`: set to `false` for crawl-only mode
- `ZAP_SCAN_POLICY`: optional active-scan policy name
- `ZAP_OUTPUT_DIR`: artifact directory, default `.zap-artifacts`

## Optional Webhook Callback

Add an optional callback after the gate script:

```yaml
script:
  - bash examples/gitlab/run-zap-security-gate.sh
  - |
    if [ -n "${ZAP_WEBHOOK_URL:-}" ]; then
      bash examples/gitlab/send-zap-webhook.sh
    fi
```

Useful webhook variables:

- `ZAP_WEBHOOK_URL`
- `ZAP_WEBHOOK_SECRET`
- `ZAP_WEBHOOK_BEARER_TOKEN`
- `ZAP_WEBHOOK_HEADERS_JSON`
- `ZAP_WEBHOOK_MAX_ATTEMPTS`
- `ZAP_WEBHOOK_INITIAL_BACKOFF_SECONDS`
- `ZAP_WEBHOOK_MAX_BACKOFF_SECONDS`
- `ZAP_WEBHOOK_BACKOFF_MULTIPLIER`
- `ZAP_WEBHOOK_ALLOW_FAILURE`

The callback contract is documented in [Webhook Callbacks](./WEBHOOK_CALLBACKS.md).

## GitLab Runner Assumption

The example assumes a Docker executor with `docker:dind` available. That is why it uses:

```yaml
image: docker:27-cli
services:
  - name: docker:27-dind
    command: ["--tls=false"]
variables:
  DOCKER_HOST: tcp://docker:2375
  DOCKER_TLS_CERTDIR: ""
```

If your GitLab setup uses a shell runner instead, override `MCP_SERVER_URL` and the Docker execution pattern to match that environment.
If needed, also override `MCP_HEALTH_URL` so the wrapper script waits on the correct health endpoint before calling `/mcp`.

## App-Under-Test In The Same Pipeline

If your app only exists inside the GitLab pipeline, supply an override compose file and include the app service in `ZAP_COMPOSE_SERVICES`.

Example variables:

```yaml
variables:
  ZAP_TARGET_URL: http://app:8080
  ZAP_COMPOSE_OVERRIDE_FILE: .gitlab/zap/docker-compose.app-under-test.yml
  ZAP_COMPOSE_SERVICES: app zap mcp-server
```

Example override:

```yaml
services:
  app:
    image: registry.example.com/your-group/your-app:latest
    expose:
      - "8080"
```

That keeps the app, ZAP, and the MCP server in the same compose network so the scan target can be addressed as `http://app:8080`.

## Baseline And Artifacts

Recommended baseline pattern is the same as the GitHub template:

1. keep a reviewed baseline snapshot in the repo
2. compare every new run against it
3. check scanner comparability in `findings-diff.json`, then inspect comparable
   net-new findings in `findings-diff.txt`
4. update the baseline only after intentional acceptance

Snapshot v3 records the running ZAP version and installed add-ons. The gate compares the measured
engine version and complete add-on ID, version, and status inventories.
Matching provenance allows the normal new/resolved counts. `different` or
`unknown` provenance produces `null` comparison counts and informational
added/removed observations instead; removed observations are not labelled
resolved.

Legacy v1/v2 baselines remain readable with unknown provenance. In `seed` mode,
review the current snapshot before accepting a v3 replacement. With
`ZAP_BASELINE_MODE=enforce` and `ZAP_FAIL_ON_NEW_FINDINGS=true`, incomparable
evidence fails the gate. The helper never overwrites the approved baseline.
Matching provenance alone does not establish equal scan coverage or application
remediation. See [CI Gate Contracts](../scanning/CI_GATE_CONTRACTS.md) for
consumer migration and report linkage.

If you need temporary accepted exceptions without changing the stored baseline, provide `ZAP_SUPPRESSIONS_FILE` and use the suppression contract documented in [CI Gate Contracts](../scanning/CI_GATE_CONTRACTS.md).

Default artifacts include:

- `findings-summary.md`
- `current-findings.json`
- `findings-diff.txt` and `findings-diff.json` when a baseline was used
- `gate-metadata.json`
- `artifact-manifest.json`
- `webhook-delivery.json` when the optional callback wrapper runs
- copied report files when a generated report can be mapped back to the runner workspace

## Notes

- The GitLab wrapper submits scans to the queue and polls their Operation IDs. Failed, cancelled or uncertain outcomes fail the gate without another automatic start.
- PostgreSQL holds jobs and history. Reusing a database requires its original credentials and the same Operation ID signing key.
- The compose example enables `ZAP_ALLOW_LOCALHOST=true` and `ZAP_ALLOW_PRIVATE_NETWORKS=true` because CI targets often live on private runner-local networks.

## Report Format Compatibility

The shared helper accepts `traditional-html-plus` and `traditional-json-plus` for its report-template option and requests an HTML or JSON report. Other template names are rejected before any scan starts. Arbitrary raw ZAP report-template selection is no longer exposed.
