---
title: "Authenticated Scanning Reference"
editUrl: false
description: "Operator profile configuration, migration, and validation for authenticated scans."
---
This is the advanced operator reference. If this is your first target that
requires login, start with
[Optional: Form-Login Target Authentication](../../getting-started/form-login-target-authentication/)
for the local Compose setup and a Cursor-ready example.

Authenticated scans are where most business-critical vulnerabilities live. They are also where teams most often fool themselves.

If authentication is not proven immediately before the crawl or attack, the scan is usually just an unauthenticated scan wearing a nicer label.

## Recommended Path

In `v0.10.0` and later, prepare and validate an authentication session before starting a scan.

- `zap_auth_session_prepare`
- `zap_auth_session_validate`
- `zap_crawl_start` with `authSessionId`
- `zap_attack_start` with `authSessionId`

The server manages the ZAP context and user for the session.

The profile contract is available in `v0.10.0` and later. Traditional form-login
support is limited to the HTTP spider and active scan paths; it does not imply
OAuth, SSO, MFA, CAPTCHA, or JavaScript-heavy browser login support.

Browser profiles (`kind: browser`) support Client Spider crawling through ZAP's native browser authentication. They use the same operator-managed profile and credential-reference mechanism, with the scope described below.

To update a managed ZAP context, change the operator profile and prepare a new session.

## Operator Secret Setup

Scan authentication uses operator-managed profiles. MCP callers select a profile and a target URL; they cannot choose or recombine its credential, login URL, or allowed origin.

This is a deployment-level trust boundary, not tenant isolation:

- every principal with `zap:auth:session:write` can select every auth profile configured in that deployment
- profile IDs are selectors, not per-caller or per-workspace access controls
- keep prepared session IDs private, even though MCP checks both the caller and workspace on every lookup
- run separate MCP ZAP deployments for tenants or teams that must not share credential authority

Keep the profile in external Spring configuration and keep the secret itself in an environment variable or mounted file:

```yaml
mcp:
  server:
    auth:
      bootstrap:
        profiles:
          - id: shop-form
            kind: form
            allowed-origin: https://shop.example.com
            credential-reference: env:TARGET_SCAN_PASSWORD
            login-url: https://shop.example.com/login
            username: zap-scan-user
            zap-user-name: zap-scan-user
            username-field: username
            password-field: password
            logged-in-indicator-regex: ".*Logout.*"
            logged-out-indicator-regex: ".*Sign in.*"
```

Credential references are exact operator-owned values:

- `env:NAME`
- `file:/absolute/path`

Wildcard references and inline secrets are not supported. Use one profile per application, environment, and credential. `allowed-origin` contains only scheme, host, and optional port; paths belong in `targetUrl` and `login-url`.

The ZAP context name is derived from the unique profile ID with an `-auth` suffix. Its scope is the profile's immutable `allowed-origin`, so preparing the same profile for another path cannot rewrite the live scope behind an earlier session or queued job. Different profiles still receive different contexts.

## Reusing a prepared session

This section applies to builds with the V14 PostgreSQL migration. On
`v0.19.0`, prepared IDs exist only in the MCP process that created them.

If an MCP server stops, reconnect to another replica as the **same caller in the
same workspace**. Pass the original ID as `sessionId` to
`zap_auth_session_validate`. A new MCP connection can reuse an existing
`authSessionId`. The connection's own transport session is separate.

All replicas must share PostgreSQL, use the same profile configuration and
credentials, and enforce the same client and workspace mappings. Enable MCP
authentication for shared deployments. Anonymous clients have no distinct
identity. For form and browser profiles, configure the **same verified primary
ZAP instance** on every replica. Its original session and the companion add-on
must still be available. MCP rejects a different primary or session, even if
the original instance is reachable as a secondary. Header profiles only
validate the configured credential reference.

The ID expires **30 minutes after preparation** by default. Set
`MCP_AUTH_SESSION_TTL` (for example, `15m`) or
`mcp.server.auth.bootstrap.session-ttl` on every MCP replica to change this
for new sessions. Use a positive duration. Reads and validation never extend
the lifetime. Expiry blocks reuse of the ID. It does not log out the website,
cancel accepted work or invalidate an Operation ID. MCP removes expired
records in batches during later preparations.

PostgreSQL stores ownership, a profile fingerprint and the applicable ZAP
identifiers. It does not store the password, cookies, credential reference or
a successful login verdict. Always validate again before relying on a login.
If PostgreSQL is unavailable, restore access before retrying. After an upgrade
from process-local sessions, prepare and validate a new ID.

Each profile shares one ZAP context. Avoid concurrent changes to that context
or mixing profile revisions across replicas. After a profile or credential
change, reload all replicas and prepare a fresh session. Changing a secret
behind an unchanged reference does not invalidate previously issued IDs.

## Browser Authentication for Client Spider

Add a separate browser profile to the same deployment configuration:

```yaml
mcp:
  server:
    auth:
      bootstrap:
        profiles:
          - id: shop-browser
            kind: browser
            allowed-origin: https://shop.example.com
            credential-reference: env:TARGET_SCAN_PASSWORD
            login-url: https://shop.example.com/login
            username: zap-scan-user
            logged-in-indicator-regex: ".*Logout.*"
            logged-out-indicator-regex: ".*Sign in.*"
```

ZAP discovers the username/password fields and logs into headless Firefox. Browser profiles enable automatic session detection so ZAP can replay cookies or header tokens, including bearer tokens, when verifying authentication. Omit `username-field` and `password-field`; these HTTP form settings are rejected for browser profiles. The login URL and target must share the configured origin. This browser profile supports automatic username/password login, without custom authentication steps, client scripts, or MFA configuration.

Set the existing `ZAP_API_READ_TIMEOUT_MS=60000` for browser-auth deployments (`mcp.zapClient.readTimeoutMs: 60000` in Helm). Validation launches Firefox and waits for login; the default 10-second API read timeout can expire before it finishes. This changes the existing ZAP API timeout, without adding a separate browser timeout.

**Missing browser-storage findings:** If ZAP reports that a storage observation
has no saved page record, follow the
[browser-storage troubleshooting steps](../client-spider/#browser-storage-alerts-missing-during-login).
MCP has no standalone previsit tool and does not automatically visit the home page
before login; do not call ZAP's API directly. Review ZAP's logs alongside the
findings report and still validate a fresh protected response below.

For browser verification, choose a protected page with a **non-sensitive,
static path** such as `https://shop.example.com/account`. MCP saves the path
so another replica can verify the same page using just the ID. Never include
secrets in path segments. MCP rejects user information, queries, fragments,
session parameters and nested percent escapes. Even a navigation query like
`/index.php?page=account` is rejected. Choose another protected page if needed.

1. Call `zap_auth_session_prepare` with `profileId: shop-browser` and a protected target URL whose response matches the configured logged-in indicator.
2. Call `zap_auth_session_validate` with the returned session ID and confirm `Valid: true`. This configures ZAP's native authentication polling against the prepared target and logs in. Success requires both a positive ZAP verdict and a match for the configured logged-in indicator in the fresh response headers or body. A missing verdict or positive indicator leaves the result `Valid: false`, `Outcome: authentication_unconfirmed`; an explicit negative verdict is `authentication_failed`.
3. Call `zap_crawl_start` with the target URL, `strategy: client`, and that `authSessionId`.
4. Use the returned operation ID for `zap_operation_status` and `zap_operation_stop`. Verify that protected pages were reached and returned authenticated content before trusting crawl coverage; a stopped crawl or successful start response does not prove authentication. Wait for passive scanning before reviewing findings.

The server queues the crawl with the prepared ZAP context and user in PostgreSQL. Browser profiles currently support Client Spider only: `auto`, HTTP, AJAX, and active scans reject them. Keep a `kind: form` profile for the existing HTTP/active authentication paths. Authentication Helper, Client Side Integration, Selenium, Firefox, and WebDriver must be available in ZAP; API configuration of browser authentication requires ZAP 2.16.1 or newer.

## Upgrade Migration: Profiles Are Explicit

Replace the removed `MCP_AUTH_BOOTSTRAP_ALLOWED_CREDENTIAL_REFERENCES` and
`MCP_AUTH_BOOTSTRAP_ALLOW_INLINE_SECRETS` settings. The new profile list defaults
to empty. A deployment can therefore report healthy while exposing no auth
profiles.

Profiles are compiled only at process startup. After changing profile configuration
or rotating its secret, restart the MCP process or pod and run the real prepare and
validate check below. A health check alone is not migration evidence.

The following non-secret profile file is shared by the executable-JAR and Compose
recipes. Save it as `/etc/mcp-zap/auth-profiles.yml` and adjust the target-specific
values:

```yaml
mcp:
  server:
    auth:
      bootstrap:
        profiles:
          - id: shop-form
            kind: form
            allowed-origin: https://shop.example.com
            credential-reference: ${TARGET_SCAN_CREDENTIAL_REFERENCE:env:TARGET_SCAN_PASSWORD}
            login-url: https://shop.example.com/login
            username: zap-scan-user
            username-field: username
            password-field: password
            logged-in-indicator-regex: ".*Logout.*"
            logged-out-indicator-regex: ".*Sign in.*"
```

### Executable JAR

Inject the password through the existing service manager or secret store. This
foreground example avoids placing it in shell history:

```bash
printf 'Target scan password: ' >&2
IFS= read -r -s TARGET_SCAN_PASSWORD
printf '\n' >&2
export TARGET_SCAN_PASSWORD

./gradlew bootJar
APP_VERSION=$(./gradlew -q properties | awk '/^version:/ {print $2}')
java -Dspring.ai.mcp.server.type=sync \
  -jar "build/libs/mcp-zap-server-${APP_VERSION}.jar" \
  --spring.config.additional-location=file:/etc/mcp-zap/auth-profiles.yml
```

Require the additional location so a missing profile file fails the deployment.
Restart the process through its normal supervisor whenever the profile or secret
changes, then prepare and validate a new ID.

### Docker Compose

Keep the password in a host file outside the repository, readable by Docker, and
use a Compose secret rather than a container environment variable. Reuse the
checked-in
[`auth-profiles.example.yml`](https://github.com/dtkmn/mcp-zap-server/blob/main/examples/authenticated-scanning/auth-profiles.example.yml)
and
[`docker-compose.auth-profile.yml`](https://github.com/dtkmn/mcp-zap-server/blob/main/examples/authenticated-scanning/docker-compose.auth-profile.yml)
instead of maintaining another copy of the override. Copy and edit the profile
outside the repository first.

Set fully expanded absolute paths, validate the merged deployment, and recreate
the MCP container:

```bash
export MCP_ZAP_AUTH_PROFILES_FILE=/etc/mcp-zap/auth-profiles.yml
export MCP_ZAP_FORM_PASSWORD_FILE=/run/operator-secrets/shop-form-password
test -r "$MCP_ZAP_AUTH_PROFILES_FILE" && test -r "$MCP_ZAP_FORM_PASSWORD_FILE"

docker compose \
  -f docker-compose.yml \
  -f docker-compose.dev.yml \
  -f examples/authenticated-scanning/docker-compose.auth-profile.yml \
  config --quiet
docker compose \
  -f docker-compose.yml \
  -f docker-compose.dev.yml \
  -f examples/authenticated-scanning/docker-compose.auth-profile.yml \
  up -d --build --force-recreate --wait --wait-timeout 180 mcp-server
```

This migration recipe uses the supported JVM image built by `Dockerfile`.
Native-image builds are not supported in this revision. Recreate `mcp-server`
after secret-only rotation. The secret target must be readable, and the
`/zap/wrk` bind mount writable, by runtime UID/GID 1000.

### Helm

Create the runtime and target-auth Kubernetes Secrets from protected files:

```bash
export NAMESPACE=mcp-zap
export MCP_ZAP_ZAP_API_KEY_FILE=/run/operator-secrets/zap-api-key
export MCP_ZAP_API_KEY_FILE=/run/operator-secrets/mcp-api-key
export MCP_ZAP_FORM_PASSWORD_FILE=/run/operator-secrets/shop-form-password
test -s "$MCP_ZAP_ZAP_API_KEY_FILE" \
  && test -s "$MCP_ZAP_API_KEY_FILE" \
  && test -s "$MCP_ZAP_FORM_PASSWORD_FILE"

kubectl create namespace "$NAMESPACE" --dry-run=client -o yaml | kubectl apply -f -
kubectl -n "$NAMESPACE" create secret generic mcp-zap-runtime \
  --from-file=ZAP_API_KEY="$MCP_ZAP_ZAP_API_KEY_FILE" \
  --from-file=MCP_API_KEY="$MCP_ZAP_API_KEY_FILE" \
  --dry-run=client -o yaml | kubectl apply -f -
kubectl -n "$NAMESPACE" create secret generic mcp-zap-auth-profile \
  --from-file=TARGET_SCAN_PASSWORD="$MCP_ZAP_FORM_PASSWORD_FILE" \
  --dry-run=client -o yaml | kubectl apply -f -
```

Each protected file must contain only the raw secret value, without a trailing
newline.

The pinned `v0.19.0` example below configures a login profile only.
For shared authentication references, use a build with the V14 migration,
keep `postgres` in `mcp.profiles` and preserve your database settings.
Apply the [MCP runtime grants](../../operations/scan-queue-retry-policy/)
before enabling the profile.

Merge this into the values used by the deployment as `auth-profile-values.yml`:

```yaml
zap:
  config:
    existingSecret:
      name: mcp-zap-runtime
      apiKeyKey: ZAP_API_KEY

mcp:
  security:
    existingSecret:
      name: mcp-zap-runtime
      apiKeyKey: MCP_API_KEY
  zapClient:
    existingSecret:
      name: mcp-zap-runtime
      apiKeyKey: ZAP_API_KEY
  env:
    - name: SPRING_APPLICATION_JSON
      value: |-
        {
          "mcp": {
            "server": {
              "auth": {
                "bootstrap": {
                  "profiles": [{
                    "id": "shop-form",
                    "kind": "form",
                    "allowedOrigin": "https://shop.example.com",
                    "credentialReference": "env:TARGET_SCAN_PASSWORD",
                    "loginUrl": "https://shop.example.com/login",
                    "username": "zap-scan-user",
                    "usernameField": "username",
                    "passwordField": "password",
                    "loggedInIndicatorRegex": ".*Logout.*",
                    "loggedOutIndicatorRegex": ".*Sign in.*"
                  }]
                }
              }
            }
          }
        }
  envFrom:
    - secretRef:
        name: mcp-zap-auth-profile

networkPolicy:
  zap:
    egress:
      extraEgress:
        - to:
            - ipBlock:
                cidr: 203.0.113.10/32 # REPLACE with the target's approved CIDR
          ports:
            - protocol: TCP
              port: 443
```

`mcp.env` and `mcp.envFrom` are lists, so merge any existing entries rather than
overwriting them. If `SPRING_APPLICATION_JSON` already exists, merge the profile
object into that value; do not define the variable twice. The default ZAP NetworkPolicy
permits DNS only, so target egress is mandatory. Private targets also require the
deployment's explicit URL-policy approval. The commands below use chart
`0.19.0` with the matching server image `v0.19.0`.
The unknown/disabled-tool response fix applies to `v0.11.1` and later.

The repository does not contain a `production-values.yml`. The example below
uses only the profile values file. If you maintain another values file, add its
real path with another `-f` argument.

Render before applying, then wait for the MCP rollout:

```bash
(
set -euo pipefail
: "${NAMESPACE:?set NAMESPACE}"
MCP_ZAP_IMAGE_TAG=v0.19.0
[[ "$MCP_ZAP_IMAGE_TAG" == "v0.19.0" ]] || {
  echo "MCP_ZAP_IMAGE_TAG must be the v0.19.0 release image tag" >&2
  exit 1
}

helm lint helm/mcp-zap-server \
  -f auth-profile-values.yml \
  --set-string "mcp.image.tag=$MCP_ZAP_IMAGE_TAG"
helm template mcp-zap helm/mcp-zap-server \
  --namespace "$NAMESPACE" \
  -f auth-profile-values.yml \
  --set-string "mcp.image.tag=$MCP_ZAP_IMAGE_TAG" \
  --show-only templates/mcp-deployment.yaml \
  | grep -E "^[[:space:]]+image: \"[^\"]+:${MCP_ZAP_IMAGE_TAG}\"$" >/dev/null
helm upgrade --install mcp-zap helm/mcp-zap-server \
  --namespace "$NAMESPACE" \
  -f auth-profile-values.yml \
  --set-string "mcp.image.tag=$MCP_ZAP_IMAGE_TAG" \
  --atomic --wait
kubectl -n "$NAMESPACE" rollout status deployment \
  -l app.kubernetes.io/instance=mcp-zap,app.kubernetes.io/name=mcp-server
)
```

A Secret-only update does not change the pod template. Force the required restart:

```bash
kubectl -n "$NAMESPACE" rollout restart deployment \
  -l app.kubernetes.io/instance=mcp-zap,app.kubernetes.io/name=mcp-server
kubectl -n "$NAMESPACE" rollout status deployment \
  -l app.kubernetes.io/instance=mcp-zap,app.kubernetes.io/name=mcp-server
```

The chart defaults to a ClusterIP service. After the final rollout, unless you
already expose it through an approved ingress, keep this port-forward running in a
second terminal before using the localhost verification URL below:

```bash
MCP_SERVICE=$(kubectl -n "$NAMESPACE" get service \
  -l app.kubernetes.io/instance=mcp-zap,app.kubernetes.io/name=mcp-server \
  -o jsonpath='{.items[0].metadata.name}')
test -n "$MCP_SERVICE"
kubectl -n "$NAMESPACE" port-forward "service/$MCP_SERVICE" 7456:7456
```

### Verify The Migrated Profile

Run this after **every** JAR, Compose, or Helm restart. Use an API key whose client
has `zap:auth:session:write` and `zap:auth:test`; for JWT mode, set
`MCP_AUTH_HEADER="Authorization: Bearer $ACCESS_TOKEN"` with those scopes instead.
The check requires `curl`, `jq`, and standard shell text utilities.

```bash
(
set -euo pipefail
export MCP_URL="${MCP_URL:-http://localhost:7456/mcp}"
export MCP_AUTH_HEADER="${MCP_AUTH_HEADER:-X-API-Key: ${MCP_API_KEY:?set MCP_API_KEY or MCP_AUTH_HEADER}}"
export MCP_PROTOCOL_VERSION="${MCP_PROTOCOL_VERSION:-2025-11-25}"

INITIALIZE_REQUEST=$(jq -nc --arg protocolVersion "$MCP_PROTOCOL_VERSION" \
  '{jsonrpc:"2.0",id:0,method:"initialize",params:{protocolVersion:$protocolVersion,capabilities:{},clientInfo:{name:"auth-profile-check",version:"1.0.0"}}}')
SESSION_ID=$(curl -si --fail-with-body \
  -H "$MCP_AUTH_HEADER" \
  -H 'Accept: application/json,text/event-stream' \
  -H 'Content-Type: application/json' \
  "$MCP_URL" \
  -d "$INITIALIZE_REQUEST" \
  | awk -F': ' 'tolower($1) == "mcp-session-id" {print $2}' | tr -d '\r')
test -n "$SESSION_ID"

normalize_mcp_response() {
  local raw_file=$1
  local data
  data=$(sed -n 's/^data:[[:space:]]*//p' "$raw_file" | tail -n 1)
  if [ -n "$data" ]; then printf '%s' "$data"; else cat "$raw_file"; fi
}

PREPARE_RAW=$(mktemp)
VALIDATE_RAW=$(mktemp)
trap 'rm -f "$PREPARE_RAW" "$VALIDATE_RAW"' EXIT

curl -sS --fail-with-body \
  -H "$MCP_AUTH_HEADER" \
  -H "Mcp-Session-Id: $SESSION_ID" \
  -H "MCP-Protocol-Version: $MCP_PROTOCOL_VERSION" \
  -H 'Accept: application/json,text/event-stream' \
  -H 'Content-Type: application/json' \
  "$MCP_URL" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"zap_auth_session_prepare","arguments":{"profileId":"shop-form","targetUrl":"https://shop.example.com"}}}' \
  >"$PREPARE_RAW"

PREPARE_JSON=$(normalize_mcp_response "$PREPARE_RAW")
printf '%s' "$PREPARE_JSON" | jq -e '.result.isError == false' >/dev/null
PREPARE_TEXT=$(printf '%s' "$PREPARE_JSON" | jq -er '
  .result.content[] | select(.type == "text") | .text |
  if startswith("\"") and endswith("\"") then fromjson else . end
')
printf '%s\n' "$PREPARE_TEXT" | grep -F 'Auth Profile: shop-form'
printf '%s\n' "$PREPARE_TEXT" | grep -F 'Authorized Origin: https://shop.example.com'
AUTH_SESSION_ID=$(printf '%s\n' "$PREPARE_TEXT" | sed -n 's/^Session ID: //p')
test -n "$AUTH_SESSION_ID"

VALIDATE_REQUEST=$(jq -nc --arg sessionId "$AUTH_SESSION_ID" \
  '{jsonrpc:"2.0",id:2,method:"tools/call",params:{name:"zap_auth_session_validate",arguments:{sessionId:$sessionId}}}')
curl -sS --fail-with-body \
  -H "$MCP_AUTH_HEADER" \
  -H "Mcp-Session-Id: $SESSION_ID" \
  -H "MCP-Protocol-Version: $MCP_PROTOCOL_VERSION" \
  -H 'Accept: application/json,text/event-stream' \
  -H 'Content-Type: application/json' \
  "$MCP_URL" -d "$VALIDATE_REQUEST" >"$VALIDATE_RAW"

VALIDATE_JSON=$(normalize_mcp_response "$VALIDATE_RAW")
printf '%s' "$VALIDATE_JSON" | jq -e '.result.isError == false' >/dev/null
VALIDATE_TEXT=$(printf '%s' "$VALIDATE_JSON" | jq -er '
  .result.content[] | select(.type == "text") | .text |
  if startswith("\"") and endswith("\"") then fromjson else . end
')
printf '%s\n' "$VALIDATE_TEXT" | grep -F 'Valid: true'
printf '%s\n' "$VALIDATE_TEXT" | grep -F 'Outcome: authenticated'
printf '%s\n' "$VALIDATE_TEXT" | grep -F 'likelyAuthenticated=true'
)
```

If any assertion fails, the migration is incomplete. Inspect correlated operator
logs, fix the profile, secret injection, URL policy, or ZAP egress, restart, and
repeat. Do not run an authenticated crawl on a health-only or prepare-only signal.

## Form-login Workflow

Use a dedicated least-privilege scan account and a tight target scope.

### 1. Prepare the Auth Session

```json
{
  "tool": "zap_auth_session_prepare",
  "arguments": {
    "profileId": "shop-form",
    "targetUrl": "https://shop.example.com"
  }
}
```

The response should include:

- `Session ID`
- `Auth Profile: shop-form`
- `Auth Kind: form`
- `Authorized Origin: https://shop.example.com`
- `Provider: zap-form-login`
- `Engine Binding: ZAP context/user ready`
- `Context ID`
- `User ID`

It must not include the secret value.

### 2. Validate Before Scanning

```json
{
  "tool": "zap_auth_session_validate",
  "arguments": {
    "sessionId": "auth-session-id-from-prepare"
  }
}
```

Expected evidence:

- `Valid: true`
- `Outcome: authenticated`
- `likelyAuthenticated=true`
- the same context and user IDs from preparation

If validation fails, resolve the failure before using the session for an
authenticated scan.

### 3. Crawl as the Prepared Session

```json
{
  "tool": "zap_crawl_start",
  "arguments": {
    "targetUrl": "https://shop.example.com",
    "strategy": "http",
    "authSessionId": "auth-session-id-from-prepare"
  }
}
```

`zap_crawl_start` accepts prepared form-login sessions with `strategy=http` or `auto`, and prepared browser sessions with `strategy=client`. AJAX crawl (`strategy=browser`, deprecated for new crawls) with `authSessionId` is not supported; see [Migrating from AJAX Spider to Client Spider](../ajax-to-client-spider-migration/). A browser session cannot currently be used for active scanning.

### 4. Attack as the Prepared Session

```json
{
  "tool": "zap_attack_start",
  "arguments": {
    "targetUrl": "https://shop.example.com",
    "recurse": "true",
    "policy": "Default Policy",
    "authSessionId": "auth-session-id-from-prepare"
  }
}
```

After crawl or attack completion, wait for passive scanning before reading findings or generating reports:

```json
{
  "tool": "zap_passive_scan_wait",
  "arguments": {}
}
```

## Bearer And API-key Sessions

Auth profiles also accept:

- `kind: bearer`
- `kind: api-key`

For those flows, validation proves the credential reference resolves. It does not prove the target accepts the header, and the scanner does not automatically send those headers during a crawl or active scan.

Use bearer and API-key bootstrap for gateway credential-reference preparation today. Do not sell it as authenticated scan execution until header injection is implemented in the engine path.

## Practical Best Practices

1. Use one auth profile and prepared session per application, environment, and auth flow.
2. Keep profile configuration operator-owned and keep raw secrets only in environment variables or mounted files.
3. Bind every profile to one exact `allowed-origin`.
4. Use non-admin scan accounts unless admin coverage is explicitly approved.
5. Validate with `zap_auth_session_validate` before every major scan run.
6. Treat every `likelyAuthenticated` value other than `true` as a hard stop.
7. Exclude logout paths and destructive account-management paths from scan scope.
8. Spider first, then active scan.
9. Keep scan depth and duration conservative until the target is understood.
10. Capture `correlationId`, a SHA-256 fingerprint of the session ID (never the raw ID), `Context ID`, and `User ID` as release evidence.

## Unsupported Authentication Workflows

Authentication profiles do not provide arbitrary script or custom login-step configuration. Use a separately managed ZAP workflow when the supported form, browser or header profiles cannot express the required authentication. Do not silently continue an authenticated scan anonymously.

## Common Pitfalls

- `Unknown auth profile ID`: the requested profile is not configured.
- `targetUrl origin is not authorized for auth profile`: the caller tried to use a profile outside its operator-approved origin.
- `Auth profile ... is invalid`: fix the operator configuration before retrying.
- `likelyAuthenticated` is not `true`: indicators, field names, credentials, target behavior, or ZAP diagnostics are wrong or indeterminate.
- Header session validates but crawl is still unauthenticated: the scanner does not automatically send bearer or API-key headers.
- Crawl strategy `browser` rejects auth: this selects AJAX Spider (deprecated for new crawls), which does not support `authSessionId`. For Client Spider, use `strategy=client` with a `kind: browser` profile as described above, or see [Migrating from AJAX Spider to Client Spider](../ajax-to-client-spider-migration/).

If you are debugging an incident, use the
[Auth Bootstrap Failure Runbook](https://github.com/dtkmn/mcp-zap-server/blob/main/docs/operator/runbooks/AUTH_BOOTSTRAP_FAILURE_RUNBOOK.md).
