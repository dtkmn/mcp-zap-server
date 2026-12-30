#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

ENV_FILE=""
SERVER_URL="http://localhost:7456/mcp"
HEALTH_URL="http://localhost:7456/actuator/health"
MCP_API_KEY="${MCP_API_KEY:-}"
MCP_PROTOCOL_VERSION="${MCP_PROTOCOL_VERSION:-2025-11-25}"
SKIP_DOCKER=0
SKIP_TOOL_CALL=0

FAILURES=()

usage() {
  cat <<'EOF'
Usage: ./bin/self-serve-doctor.sh [options]

Checks the local self-serve API-key path end-to-end:
- local .env / API key presence
- Docker and Compose availability
- MCP server health
- MCP authentication rejection, protocol checks and tools/list
- scan, report, and evidence tool visibility
- live ZAP status through MCP (zap_passive_scan_status)

Options:
  --project-directory PATH
                       Use this installation's docker-compose.yml and default .env.
  --env-file PATH      Read MCP_API_KEY from a different env file.
  --api-key VALUE      Override MCP_API_KEY instead of reading it from env.
  --server-url URL     MCP endpoint URL. Default: http://localhost:7456/mcp
  --health-url URL     MCP health URL. Default: http://localhost:7456/actuator/health
  --protocol-version VERSION
                       Default: 2025-11-25 (session). Use 2026-07-28 for a
                       MODERN server, or set MCP_PROTOCOL_VERSION.
  --skip-docker        Skip Docker/Compose and local service checks.
  --skip-tool-call     Skip the harmless zap_passive_scan_status probe.
  --help, -h           Show this help message.
EOF
}

pass() {
  printf 'PASS %s\n' "$1"
}

note() {
  printf 'NOTE %s\n' "$1"
}

fail() {
  printf 'FAIL %s\n' "$1" >&2
  FAILURES+=("$1")
}

require_command() {
  if ! command -v "$1" >/dev/null 2>&1; then
    fail "Missing required command: $1"
    return 1
  fi
}

require_tool_in_list() {
  local tool="$1"
  local body_file="$2"

  if grep -Eq "\"name\"[[:space:]]*:[[:space:]]*\"${tool}\"" "${body_file}"; then
    pass "Tool available: ${tool}"
  else
    fail "Tool missing from tools/list: ${tool}"
  fi
}

trim_quotes() {
  local value="$1"
  if [[ "${value}" == \"*\" && "${value}" == *\" ]]; then
    value="${value:1:${#value}-2}"
  elif [[ "${value}" == \'*\' && "${value}" == *\' ]]; then
    value="${value:1:${#value}-2}"
  fi
  printf '%s' "${value}"
}

read_env_value() {
  local key="$1"
  local file="$2"
  local value

  if [[ ! -f "${file}" ]]; then
    return 1
  fi

  value="$(sed -n "s/^${key}=//p" "${file}" | tail -n 1)"
  if [[ -z "${value}" ]]; then
    return 1
  fi

  trim_quotes "${value}"
}

post_json() {
  local url="$1"
  local payload="$2"
  local headers_file="$3"
  local body_file="$4"
  shift 4
  local -a args
  local config_file header http_code result

  args=(
    curl
    -sS
    --connect-timeout 5
    --max-time 30
    -D "${headers_file}"
    -o "${body_file}"
    -w "%{http_code}"
  )

  config_file="${request_dir}/curl-headers"
  : > "${config_file}"
  while [[ $# -gt 0 ]]; do
    header="$1"
    if [[ "${header}" == *$'\n'* || "${header}" == *$'\r'* ]]; then
      rm -f "${config_file}"
      echo "Invalid HTTP header value." >&2
      return 1
    fi
    header="${header//\\/\\\\}"
    header="${header//\"/\\\"}"
    printf 'header = "%s"\n' "${header}" >> "${config_file}"
    shift
  done

  args+=(--config "${config_file}" "${url}" -d "${payload}")
  result=0
  http_code="$("${args[@]}")" || result=$?
  rm -f "${config_file}"
  printf '%s' "${http_code}"
  return "${result}"
}

# Modern requests carry their own metadata. Legacy requests reuse the session from initialize.
mcp_request() {
  local id="$1" method="$2" params="" payload
  shift 2
  local -a headers=("Accept: application/json,text/event-stream" "Content-Type: application/json" "$@")

  case "${method}" in
    initialize)
      printf -v params '"protocolVersion":"%s","capabilities":{"roots":{"listChanged":true},"sampling":{},"elicitation":{"form":{},"url":{}}},"clientInfo":{"name":"self-serve-doctor","version":"1.0.0"}' "${MCP_PROTOCOL_VERSION}"
      ;;
    tools/call)
      params='"name":"zap_passive_scan_status","arguments":{}'
      ;;
  esac

  if [[ "${first_method}" == server/discover ]]; then
    printf -v params '"_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}%s' \
      "${MCP_PROTOCOL_VERSION}" "${params:+,${params}}"
    headers+=("MCP-Protocol-Version: ${MCP_PROTOCOL_VERSION}" "Mcp-Method: ${method}")
    if [[ "${method}" == tools/call ]]; then
      headers+=("Mcp-Name: zap_passive_scan_status")
    fi
  elif [[ "${method}" != initialize ]]; then
    headers+=("Mcp-Session-Id: ${session_id}" "MCP-Protocol-Version: ${MCP_PROTOCOL_VERSION}")
  fi
  printf -v payload '{"jsonrpc":"2.0","id":%d,"method":"%s","params":{%s}}' "${id}" "${method}" "${params}"
  post_json "${SERVER_URL}" "${payload}" "${headers_file}" "${body_file}" "${headers[@]}"
}

complete_result() {
  local id="$1"
  grep -Eq '"jsonrpc"[[:space:]]*:[[:space:]]*"2\.0"' "${body_file}" || return 1
  grep -Eq "\"id\"[[:space:]]*:[[:space:]]*${id}[[:space:]]*[,}]" "${body_file}" || return 1
  grep -Eq '"result"[[:space:]]*:[[:space:]]*\{' "${body_file}" || return 1
  if grep -Eq '"error"|NullPointerException' "${body_file}"; then
    return 1
  fi
  if [[ "${first_method}" == server/discover ]]; then
    grep -Eq '"resultType"[[:space:]]*:[[:space:]]*"complete"' "${body_file}" \
      && ! grep -qi '^Mcp-Session-Id:' "${headers_file}"
  fi
}

authenticated_request() {
  local id="$1" method="$2" http_code
  if ! http_code="$(mcp_request "${id}" "${method}" "X-API-Key: ${MCP_API_KEY}")"; then
    fail "MCP ${method} could not connect or complete its response. Check the endpoint and retry."
  elif [[ "${http_code}" != 200 ]]; then
    fail "MCP ${method} failed with HTTP ${http_code}. Check the API key and server protocol."
  elif ! complete_result "${id}"; then
    fail "MCP ${method} did not return a complete result for ${MCP_PROTOCOL_VERSION}."
  else
    return 0
  fi
  return 1
}

advertises_protocol() {
  tr '\r\n' ' ' < "${body_file}" \
    | grep -Eo '"supportedVersions"[[:space:]]*:[[:space:]]*\[[^]]*\]' \
    | grep -Eq "(\\[|,)[[:space:]]*\"${MCP_PROTOCOL_VERSION}\"[[:space:]]*(,|\\])"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --project-directory)
      if [[ $# -lt 2 || ! -d "$2" || ! -f "$2/docker-compose.yml" ]]; then
        echo "--project-directory requires an installation directory containing docker-compose.yml" >&2
        exit 1
      fi
      REPO_ROOT="$(CDPATH= cd -- "$2" && pwd)"
      shift 2
      ;;
    --env-file)
      if [[ $# -lt 2 || -z "$2" ]]; then
        echo "--env-file requires a value" >&2
        exit 1
      fi
      ENV_FILE="$2"
      shift 2
      ;;
    --api-key)
      if [[ $# -lt 2 ]]; then
        echo "--api-key requires a value" >&2
        exit 1
      fi
      MCP_API_KEY="$2"
      shift 2
      ;;
    --server-url)
      if [[ $# -lt 2 ]]; then
        echo "--server-url requires a value" >&2
        exit 1
      fi
      SERVER_URL="$2"
      shift 2
      ;;
    --health-url)
      if [[ $# -lt 2 ]]; then
        echo "--health-url requires a value" >&2
        exit 1
      fi
      HEALTH_URL="$2"
      shift 2
      ;;
    --protocol-version)
      if [[ $# -lt 2 ]]; then
        echo "--protocol-version requires a value" >&2
        exit 1
      fi
      MCP_PROTOCOL_VERSION="$2"
      shift 2
      ;;
    --skip-docker)
      SKIP_DOCKER=1
      shift
      ;;
    --skip-tool-call)
      SKIP_TOOL_CALL=1
      shift
      ;;
    --help|-h)
      usage
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      usage
      exit 1
      ;;
  esac
done

ENV_FILE="${ENV_FILE:-${REPO_ROOT}/.env}"

case "${MCP_PROTOCOL_VERSION}" in
  2026-07-28) first_method=server/discover ;;
  2025-11-25|2025-06-18|2025-03-26|2024-11-05) first_method=initialize ;;
  *) echo "Unsupported MCP protocol version. See --help for supported versions." >&2; exit 1 ;;
esac

require_command curl || true
require_command awk || true
require_command sed || true
require_command grep || true
require_command tr || true

if [[ "${SKIP_DOCKER}" -eq 0 ]]; then
  require_command docker || true
fi

if [[ ${#FAILURES[@]} -gt 0 ]]; then
  printf '\nDoctor could not run because required commands are missing.\n' >&2
  exit 1
fi

if [[ -z "${MCP_API_KEY}" ]]; then
  if [[ -f "${ENV_FILE}" ]]; then
    MCP_API_KEY="$(read_env_value "MCP_API_KEY" "${ENV_FILE}" || true)"
  fi
fi

if [[ -f "${ENV_FILE}" ]]; then
  pass "Environment file found at ${ENV_FILE}"
else
  fail "Missing ${ENV_FILE}. Run ./bin/bootstrap-local.sh first."
fi

if [[ -n "${MCP_API_KEY}" ]]; then
  pass "MCP_API_KEY is available for the self-serve API-key path"
else
  fail "MCP_API_KEY is missing. Set it in ${ENV_FILE} or pass --api-key."
fi

if [[ "${SKIP_DOCKER}" -eq 0 ]]; then
  if docker info >/dev/null 2>&1; then
    pass "Docker daemon is reachable"
  else
    fail "Docker daemon is not available. Start Docker and retry."
  fi

  if docker compose version >/dev/null 2>&1; then
    pass "docker compose is available"
  else
    fail "docker compose is not available."
  fi

  if [[ ${#FAILURES[@]} -eq 0 ]]; then
    running_services="$(docker compose --project-directory "$REPO_ROOT" --env-file "$ENV_FILE" \
      -f "$REPO_ROOT/docker-compose.yml" ps --services --status running 2>/dev/null || true)"
    if grep -qx 'mcp-server' <<<"${running_services}"; then
      pass "Local mcp-server container is running"
    else
      fail "Local mcp-server container is not running. Start it with ./bin/bootstrap-local.sh --start."
    fi

    if grep -qx 'zap' <<<"${running_services}"; then
      pass "Local zap container is running"
    else
      fail "Local zap container is not running. Start it with ./bin/bootstrap-local.sh --start."
    fi

    if grep -qx 'postgres' <<<"${running_services}"; then
      pass "Local postgres container is running"
    else
      fail "Local postgres container is not running. Start it with ./bin/bootstrap-local.sh --start."
    fi
  fi
fi

mcp_reachable=0
if health_body="$(curl -fsS --connect-timeout 5 --max-time 10 "${HEALTH_URL}")" \
  && grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' <<<"${health_body}"; then
  pass "MCP health endpoint is UP at ${HEALTH_URL}"
  mcp_reachable=1
else
  fail "MCP health endpoint is not ready at ${HEALTH_URL}. Start the stack with ./bin/bootstrap-local.sh --start."
fi

session_id=""
if [[ "${mcp_reachable}" -eq 1 && -n "${MCP_API_KEY}" ]]; then
  request_dir="$(mktemp -d)"
  trap 'rm -rf "${request_dir}"' EXIT
  headers_file="${request_dir}/headers"
  body_file="${request_dir}/body"

  if ! http_code="$(mcp_request 0 "${first_method}")"; then
    fail "MCP authentication check could not connect or complete its response. Check the endpoint and retry."
  elif [[ "${http_code}" == "401" ]]; then
    pass "MCP rejects requests without authentication"
  else
    fail "MCP request without authentication returned HTTP ${http_code}, expected 401. Check that MCP security is enabled."
  fi

  if [[ ${#FAILURES[@]} -eq 0 ]] && authenticated_request 0 "${first_method}"; then
    if [[ "${first_method}" == server/discover ]]; then
      if advertises_protocol; then
        pass "MCP server/discover confirmed protocol ${MCP_PROTOCOL_VERSION}"
      else
        fail "MCP server/discover did not advertise ${MCP_PROTOCOL_VERSION}."
      fi
    else
      session_id="$(awk 'tolower($0) ~ /^mcp-session-id:/ {sub(/^[^:]*:[[:space:]]*/, ""); sub(/[[:space:]]*$/, ""); print; exit}' "${headers_file}")"
      negotiated_protocol_version="$(grep -o '"protocolVersion"[[:space:]]*:[[:space:]]*"[^"]*"' "${body_file}" | head -n 1 | sed 's/.*"protocolVersion"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/' || true)"
      if [[ -n "${session_id}" ]]; then
        pass "MCP initialize succeeded and returned a session id"
      else
        fail "MCP initialize succeeded but did not return Mcp-Session-Id."
      fi
      if [[ "${negotiated_protocol_version}" == "${MCP_PROTOCOL_VERSION}" ]]; then
        pass "MCP negotiated protocol ${negotiated_protocol_version}"
      elif [[ -n "${negotiated_protocol_version}" ]]; then
        fail "MCP negotiated protocol ${negotiated_protocol_version}, expected ${MCP_PROTOCOL_VERSION}. Upgrade the MCP/Spring AI transport before release."
      else
        fail "MCP initialize response did not include a protocolVersion."
      fi
    fi
  fi

  if [[ ${#FAILURES[@]} -eq 0 ]] && authenticated_request 1 tools/list; then
    if grep -Eq '"tools"[[:space:]]*:[[:space:]]*\[' "${body_file}"; then
      pass "tools/list succeeded through the real MCP endpoint"
      required_tools=(
        zap_crawl_start
        zap_operation_status
        zap_operation_stop
        zap_passive_scan_wait
        zap_passive_scan_status
        zap_findings_summary
        zap_report_generate
        zap_report_read
        zap_scan_history_release_evidence
        zap_scan_history_customer_handoff
      )
      for tool in "${required_tools[@]}"; do
        require_tool_in_list "${tool}" "${body_file}"
      done
    else
      fail "MCP tools/list did not return a tool list."
    fi
  fi

  if [[ ${#FAILURES[@]} -eq 0 && "${SKIP_TOOL_CALL}" -eq 0 ]] && authenticated_request 2 tools/call; then
    if grep -Eq '"content"[[:space:]]*:[[:space:]]*\[' "${body_file}" \
      && grep -Eq 'Records remaining: [0-9]+' "${body_file}" \
      && ! grep -Eq '"isError"[[:space:]]*:[[:space:]]*true' "${body_file}"; then
      pass "ZAP returned passive scan status through MCP"
    else
      fail "zap_passive_scan_status failed. Inspect server logs privately."
    fi
  fi
fi

if [[ ${#FAILURES[@]} -gt 0 ]]; then
  printf '\nDoctor found %d blocking issue(s).\n' "${#FAILURES[@]}" >&2
  exit 1
fi

cat <<EOF

Self-serve API-key path looks healthy.

Next steps:
- Connect your MCP client to ${SERVER_URL} using X-API-Key from MCP_API_KEY in your private configuration.
- Cursor: start from examples/cursor/mcp.json; see the client guide if GUI-launched Cursor does not inherit your shell environment.
- Client setup: https://danieltse.org/mcp-zap-server/getting-started/mcp-client-authentication/
- First-run guide: docs/getting-started/SELF_SERVE_FIRST_RUN.md
- Published docs route: https://danieltse.org/mcp-zap-server/getting-started/self-serve-first-run/
EOF
