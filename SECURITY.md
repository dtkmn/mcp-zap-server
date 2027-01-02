# Security Policy

All security vulnerabilities in this project should be reported responsibly and handled with care. This document outlines the process and scope for reporting and addressing vulnerabilities.

## Supported Versions

| Version     | Supported                                                     |
| ----------- | ------------------------------------------------------------- |
| `>= 0.11.0` | ✅ Active development; receives security fixes                |
| `0.10.x`    | ⚠️ Upgrade to a supported release for runtime hardening     |
| `0.9.x`     | ⚠️ Upgrade to `0.11.0` for scan authentication fixes         |
| `0.8.x`     | ⚠️ Critical security fixes where practical                    |
| `< 0.8.0`   | ⚠️ Legacy versions; consider upgrading                        |

## Security Features

### Authentication & Authorization

The default `api-key` mode expects an MCP API key in `X-API-Key`. In
`jwt` mode, send an issued access token in `Authorization: Bearer`.
JWT mode also accepts `X-API-Key`. Restrict the tools each client can use
with [per-tool scopes](https://danieltse.org/mcp-zap-server/getting-started/tool-scope-authorization/).

With authentication enabled, v0.20.0 requires a nonblank `clientId` for
every API key and a single workspace per client ID. Multiple keys can share
an identity during rotation. Keep mappings consistent across replicas.
JWT refresh requires the original client, workspace and scopes. After upgrading
all replicas, exchange your API key at `/auth/token` to replace older refresh
tokens. See [JWT refresh and revocation](https://danieltse.org/mcp-zap-server/security-modes/jwt-authentication/#4-refresh-the-token-pair).

Review explicit allow and deny rules before switching to
`zap_operation_status` and `zap_operation_stop`. Each tool covers both
crawls and active scans. See [client and policy migration](https://danieltse.org/mcp-zap-server/getting-started/tool-migration/#review-permissions-before-switching).

### URL Validation & Access Control

- **Whitelist/Blacklist Support**: Control which domains can be scanned
- **Protocol Validation**: Only HTTP/HTTPS protocols are allowed

The standalone application blocks localhost and private network targets by
default. The local Docker Compose stack and fresh bootstrap settings enable
`ZAP_ALLOW_LOCALHOST` and `ZAP_ALLOW_PRIVATE_NETWORKS` for the bundled demos.
Review both settings before sharing a deployment. Binding published ports
to loopback limits incoming connections. Target rules govern outbound requests.

With URL validation enabled, explicit `ZAP_URL_BLACKLIST` rules take precedence
over `ZAP_URL_WHITELIST`, `ZAP_ALLOW_LOCALHOST` and
`ZAP_ALLOW_PRIVATE_NETWORKS`. The blacklist accepts comma-separated host patterns
and IPv4/IPv6 CIDRs and is empty by default. Built-in address checks remain
independent: localhost and private targets require their respective opt-ins;
unspecified, multicast and link-local addresses remain blocked. Disabling URL
validation retains its existing behavior of bypassing these checks.

When upgrading an existing configuration, an explicitly supplied blacklist stays
authoritative, including entries copied from an older default safety list. To
allow a development target, enable the appropriate opt-in and remove only the
explicit deny entries you intend to lift. Do not discard custom restrictions.
The property `zap.scan.url.blacklist` and Helm value `mcp.scan.url.blacklist`
follow the same precedence.

For Docker Compose, the interpolation `.env` file alone does not forward
`ZAP_URL_BLACKLIST` to the MCP container. Use a custom service `env_file` or
explicit `environment` override. Keep existing `env_file` rules; adding a blank
`environment` value would override them. For example, keep restrictions in a
private `target-policy.env` file and use this additional Compose file:

```yaml
services:
  mcp-server:
    env_file:
      - target-policy.env
```

Validate the files together with
`docker compose -f docker-compose.yml -f target-policy-compose.yml config --quiet`.
This checks the configuration syntax. To confirm the policy, inspect only
`ZAP_URL_BLACKLIST` in the MCP service environment. The full resolved
configuration can expose API keys and the signing secret. Bare Java processes
read the runtime environment directly. URL preflight checks do not provide
engine-side network isolation.

### Resource Management

Set duration, concurrency and thread limits for your deployment. In v0.20.0
the HTTP Spider default increases from 10 to 1,000 children per node.
The depth remains 10. These settings do not cap total requests. Review the
[HTTP crawl limits](https://danieltse.org/mcp-zap-server/scanning/scan-execution-modes/#http-crawl-limits)
and monitor request volume and memory usage.

### Configuration Security

- Keep private `.env` files and Kubernetes Secrets accessible only to trusted operators. Avoid sharing logs, rendered configuration or backups that contain secrets.
- Use different credentials for MCP clients, ZAP and PostgreSQL. Give MCP, the migration process and the ZAP companion separate database logins with only their required grants. Keep ownership with the migrator. See [companion roles and writer registration](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#companion-progress-observations).
- Preserve the same [Operation ID signing key](https://danieltse.org/mcp-zap-server/operations/scan-queue-retry-policy/#operation-id-signing) across restarts, upgrades and replicas. A key change invalidates outstanding IDs.
- If you rely on `JWT_SECRET` for signing, leave the dedicated signing setting unset. A blank value disables that fallback. When moving to the [v0.20.0 Registry package](https://github.com/dtkmn/mcp-zap-server/blob/main/llms-install.md#registry-inputs), supply the original signing value in its required private input.

## Security Best Practices

### For Deployment

1. **Always use strong API keys**:
   ```bash
   openssl rand -hex 32  # Generate secure random keys
   ```

2. **Never commit `.env` files** to version control

3. **Use HTTPS** for production deployments (configure reverse proxy)

4. **Configure URL whitelist** for production to limit scan targets:
   ```bash
   ZAP_URL_WHITELIST=yourdomain.com,*.yourdomain.com
   ```

5. **Disable localhost/private network scanning** in production:
   ```bash
   ZAP_ALLOW_LOCALHOST=false
   ZAP_ALLOW_PRIVATE_NETWORKS=false
   ```

6. **Set reasonable scan limits**:
   ```bash
   ZAP_MAX_ACTIVE_SCAN_DURATION=30
   ZAP_MAX_CONCURRENT_ACTIVE_SCANS=3
   ```

7. Use separate installations for mutually untrusted users.

8. Keep authentication enabled. Both `MCP_SECURITY_MODE=none` and
   `MCP_SECURITY_ENABLED=false` allow unauthenticated access. The packaged
   local setup defaults to API-key authentication. For JWT deployments, follow
   the [JWT configuration guide](https://danieltse.org/mcp-zap-server/getting-started/jwt-quick-start/)
   and share token revocation state across replicas.

9. Review browser authentication and CSRF protection at any proxy that
   supplies credentials on behalf of users.

### For Development

1. **Use separate API keys** for development and production
2. **Never use production keys** in development
3. **Review security settings** before deploying
4. **Test with security enabled** even in development

## CSRF Protection - Why It's Disabled

The MCP server disables Spring Security's CSRF filter for its API clients.

### What is CSRF?
Cross-Site Request Forgery (CSRF) is an attack where a malicious website tricks a user's browser into making unwanted requests to a different website where the user is authenticated. This works because browsers **automatically** send cookies with requests.

<a id="why-csrf-protection-is-not-needed-here"></a>

### How MCP requests authenticate

In API-key and JWT modes, clients explicitly supply credentials in
`X-API-Key` or `Authorization` headers on protected requests. An MCP
session ID alone grants no access.

### Industry Standards

Browsers can automatically send credentials such as cookies or HTTP Basic
authentication even to stateless applications. Review
[Spring Security's CSRF guidance](https://docs.spring.io/spring-security/reference/features/exploits/csrf.html)
and the [OWASP CSRF Prevention Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Cross-Site_Request_Forgery_Prevention_Cheat_Sheet.html)
when adding browser-facing authentication.

### GitHub Security Alerts

Review each alert against the deployed authentication flow, including any
reverse proxy. If a browser supplies credentials automatically, enforce
appropriate CSRF protections at that boundary.

### Actual Security Measures

JWT access tokens expire after one hour by default. The server supports
refresh token rotation and revocation. Use high-entropy signing keys.
The startup length check alone cannot verify entropy. Operators must
provide HTTPS at the reverse proxy or gateway.

## MCP Security Best Practices Compliance

This server tracks the [Model Context Protocol Security Best Practices](https://modelcontextprotocol.io/docs/tutorials/security/security_best_practices) with the following implementation status:

### ✅ Implemented Controls

- **Token Passthrough Prevention**: Server validates JWT tokens issued specifically for this server (custom issuer `mcp-zap-server`), not accepting arbitrary third-party tokens
- **Session Authentication Boundary**: MCP session IDs are transport state only. Authentication is checked from request credentials, not from the session ID alone.
- With authentication enabled, protected MCP requests require a valid credential. Keep the public health, readiness and information endpoints inside the trusted network.
- **Protected MCP Call Credentials**: Protected `/mcp` calls authenticate through `X-API-Key` or, in JWT mode, `Authorization: Bearer` headers. URL parameters and request bodies are not used for that authentication.
- **Token Management Requests**: When JWT support is enabled, `/auth/token` accepts the API key in a JSON request body or the `X-API-Key` header; `/auth/refresh` accepts `refreshToken` and `/auth/revoke` accepts `token` in JSON request bodies. These are the supported credential-exchange, refresh, and revocation operations.
- **Scope Minimization**: API-key and JWT clients can be constrained with per-tool scopes. The server has an authoritative tool-to-scope registry and fails startup if an exposed MCP tool lacks a mapping.
- **Wildcard Migration Control**: Legacy `*` scopes remain available only when `MCP_SECURITY_AUTHORIZATION_ALLOW_WILDCARD=true`. Shared or production deployments should disable wildcard scopes after explicit client grants are configured.
- **Abuse Protection**: Rate limiting, workspace quotas, backpressure decisions, and audit events are available for shared deployments.
- **SSRF Reduction for Scan Targets**: Review the [target rules and local Compose defaults](#url-validation--access-control) and enforce network egress policy for defense in depth.

### ⚠️ Operator Responsibilities

- Use HTTPS in front of `/mcp` for any non-local deployment.
- Keep the ZAP API private and reachable only from the MCP server.
- Keep streamable HTTP session affinity enabled when routing to multiple MCP replicas.
- Disable wildcard scopes and assign least-privilege scope sets per client.
- Keep actuator metrics, Prometheus, and audit endpoints on private or authenticated access paths.
- Use network egress controls where scan-target validation alone is not enough.

### ⚠️ Not Applicable

- **OAuth Confused Deputy Flow**: This server does not act as an OAuth proxy to third-party APIs and does not provide dynamic client registration for third-party authorization servers. If you add an OAuth proxy layer around it, that layer needs its own consent, redirect URI, state, and CSRF controls.

## Known Security Considerations

### Upstream Dependency Findings

Review the [dependency security status](https://danieltse.org/mcp-zap-server/reference/dependency-security/)
for known upstream findings, deployment scope and mitigation guidance. A green
scanner workflow does not establish that its vulnerability report is empty.
Temporary exceptions accept a specified risk and must be reviewed when they
expire or the affected deployment behavior changes.

### ZAP as a Security Tool

- ZAP is designed for security testing and can be used maliciously
- This server adds authentication and access controls to mitigate risks
- Always run in isolated, controlled environments
- Be aware of legal implications of security scanning

### Network Security

- The v0.20.0 local Compose stack publishes only MCP on loopback by default. Demo ports appear when those services run. ZAP listens on the private `zap-control` network. Keep unrelated containers off that network. PostgreSQL and ZAP have no host port mappings.
- The Helm chart requires a private ClusterIP Service and MCP-only ingress policy for managed ZAP. Use a [network plugin that enforces NetworkPolicy](https://kubernetes.io/docs/concepts/services-networking/network-policies/). Check for other policies granting access, and restrict who can create pods, assign trusted labels or change policy. Review host and privileged access separately.
- Local Compose permits localhost and private network targets for the bundled demos. Link-local targets remain blocked with URL validation enabled.
- Review and configure URL validation settings for your environment
- Consider network-level isolation (VPCs, firewalls) for additional protection

### Data Sensitivity

In v0.20.0, new PostgreSQL schemas default to saving eligible active-scan
JSON reports for seven days. Existing schemas default to saving off. Reports
can identify hosts and security findings. Protect the database, ZAP home,
report workspace and backups with separate access controls and encryption
at rest. Database report expiry does not remove exported files or backups.
See [report policy and limits](https://danieltse.org/mcp-zap-server/scanning/findings-and-reports/#automatic-postgresql-reports).

Per-operation JSON covers the captured active findings for that run.
Live findings can include other traffic for the same target in a shared
ZAP session. Separate untrusted workloads into different installations.

---

<a id="&#xFE0F;-commercial--private-coordination"></a>

## Reporting a Vulnerability

If you believe you have discovered a security issue, **please do NOT open a public GitHub issue**. Use one of these private channels instead:

1. **GitHub private vulnerability reporting**: Open a private report at `https://github.com/dtkmn/mcp-zap-server/security/advisories/new`.
2. **Email**: Send the details to **danieltse@gmail.com**.
3. **Include**:
   - Affected version(s) (e.g. `0.1.0-SNAPSHOT` or `0.1.0`).
   - Clear description of the vulnerability and its impact.
   - Steps to reproduce, including code snippets or commands if possible.
   - Suggested fix or mitigation, if you have one.

We aim to:
- Acknowledge receipt within **2 business days**.
- Provide a fix or mitigation plan within **14 calendar days** of acknowledgment.
- Publicly disclose the vulnerability and credit the reporter **after** a fix is released, unless otherwise requested.

## Scope

This policy covers all code in this repository, including:

- Spring Boot application code
- Docker Compose configurations
- CI/CD and build scripts
- Any auxiliary scripts or utilities provided here

## Handling a Report

1. **Confirmation**: We’ll confirm receipt by email and may request additional information.
2. **Investigation**: We’ll reproduce and assess the severity.
3. **Remediation**: We’ll develop, test, and release a patch.
4. **Disclosure**: We’ll coordinate public disclosure and release notes, crediting contributors as agreed.

## Acknowledgments

This policy is modeled after GitHub’s recommended [Security Policy template](https://docs.github.com/en/code-security/getting-started/adding-a-security-policy-to-your-repository).

---

*Last updated 2027-01-02*
