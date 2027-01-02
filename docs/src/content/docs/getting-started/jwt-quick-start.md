---
title: "Quick Start: JWT Authentication"
editUrl: false
description: "Mint a JWT, initialize an MCP session, and verify authenticated access."
---
Get started with JWT authentication in a few minutes.

## Prerequisites

- A working [local Compose setup](../self-serve-first-run/) or a deployment you can configure
- `curl`
- `jq` if you want to use the copy-paste shell snippets as written

JWT is not the fastest local setup path. Use it when you need token expiry, refresh rotation, revocation, or a shared production auth model.

## Step 1: Configure JWT Mode

For the supplied Docker Compose stack, set these values in `.env`. Keep the
generated `MCP_API_KEY` from your existing setup.

```bash
MCP_SECURITY_MODE=jwt
MCP_SECURITY_ENABLED=true
JWT_ENABLED=true
```

## Step 2: Generate JWT Secret

```bash
openssl rand -base64 32
```

Save that value as `JWT_SECRET` in your private `.env` if you are setting
up JWT for the first time. Preserve an existing signing key across restarts.
Keep `JWT_ENABLED=false` for API-key-only setups.

## Step 3: Apply The Configuration

For the README's published-image stack started with
`./bin/bootstrap-local.sh --start`, recreate the MCP service so the changed
environment reaches the container:

```bash
docker compose up -d --no-build --force-recreate mcp-server
```

For a source-development stack started with `./dev.sh`, include its override:

```bash
docker compose -f docker-compose.yml -f docker-compose.dev.yml up -d --force-recreate mcp-server
```

`docker compose restart` alone does not reload `.env`. The startup helpers'
doctor checks the API-key connection, not JWT issuance or bearer tokens; use
steps 4–6 below to verify JWT readiness.

For a standalone JVM, supply the same settings and the connection details
for your own ZAP service through the process environment before running
`./gradlew bootRun`. Gradle does not load the Compose `.env` automatically.
The supplied Compose network keeps ZAP port 8090 private.

## Step 4: Get JWT Tokens

```bash
curl -s -X POST http://localhost:7456/auth/token \
  -H "Content-Type: application/json" \
  -d '{
    "apiKey": "your-mcp-api-key",
    "clientId": "default-client"
  }'
```

Example response for a client with limited permissions

```json
{
  "accessToken": "eyJ...",
  "refreshToken": "eyJ...",
  "tokenType": "Bearer",
  "expiresIn": 3600,
  "clientId": "default-client",
  "scopes": ["mcp:tools:list", "zap:scan:read", "zap:report:read"]
}
```

The response reflects the registered client’s scopes. A fresh personal Compose
installation switched to JWT keeps `["*", "zap:scan:queue:reconcile"]`.
For shared deployments, [grant explicit scopes](../tool-scope-authorization/)
and designate only trusted operators for reconciliation.

## Step 5: Initialize The MCP Session

Do not skip this. `/mcp` is streamable HTTP, so manual testing requires `initialize` first.

```bash
TOKEN_RESPONSE=$(curl -s -X POST http://localhost:7456/auth/token \
  -H "Content-Type: application/json" \
  -d '{"apiKey":"your-mcp-api-key","clientId":"default-client"}')

ACCESS_TOKEN=$(echo "$TOKEN_RESPONSE" | jq -r '.accessToken')

SESSION_ID=$(curl -si \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Accept: application/json,text/event-stream" \
  -H "Content-Type: application/json" \
  http://localhost:7456/mcp \
  -d '{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl-test","version":"1.0.0"}}}' \
  | awk -F': ' '/Mcp-Session-Id/ {print $2}' | tr -d '\r')
```

## Step 6: Verify MCP Access

```bash
curl -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Mcp-Session-Id: $SESSION_ID" \
  -H "Accept: application/json,text/event-stream" \
  -H "Content-Type: application/json" \
  http://localhost:7456/mcp \
  -d '{"jsonrpc":"2.0","method":"tools/list","id":1}'
```

## Step 7: Refresh Token

When the access token expires, use the refresh token to get a new token pair:

```bash
REFRESH_TOKEN="eyJ..."

curl -X POST http://localhost:7456/auth/refresh \
  -H "Content-Type: application/json" \
  -d "{\"refreshToken\": \"$REFRESH_TOKEN\"}"
```

The returned refresh token replaces the old one. Refresh tokens are one-time use.
After upgrading to v0.20.0, exchange your API key at `/auth/token` once to
replace an older refresh token. See [refresh requirements](../../security-modes/jwt-authentication/#4-refresh-the-token-pair)
if a key or its permissions have changed.

## Step 8: Revoke Token

```bash
curl -X POST http://localhost:7456/auth/revoke \
  -H "Content-Type: application/json" \
  -d '{
    "token": "YOUR_ACCESS_OR_REFRESH_TOKEN"
  }'
```

## Troubleshooting

### "JWT secret is not configured"

Set `JWT_SECRET` and restart the service.

For Compose, recreate the service as shown above. For a local JVM process,
confirm the variable is exported in the environment that starts the process.

### "JWT secret must be at least 256 bits"

Generate a stronger secret:

```bash
openssl rand -base64 32
```

### "Invalid API key"

Check that `MCP_API_KEY` matches the configured client entry.

### "I get 401 or 403 on /mcp even with a token"

Common causes:

- you forgot to initialize the MCP session first
- you did not send back `Mcp-Session-Id`
- your client scopes do not allow `tools/list` or the tool you are calling

## Next Steps

- read the [full JWT guide](../../security-modes/jwt-authentication/)
- configure client scopes with [Tool Scope Authorization](../tool-scope-authorization/)
- review the [scan tools](../tool-surfaces/) and its permission requirements
- configure your real client with [MCP Client Authentication](../mcp-client-authentication/)
