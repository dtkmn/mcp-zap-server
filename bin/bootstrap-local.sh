#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# Keep the same directory name as v0.19.0 and the doctor, including symlinked checkouts.
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
ENV_EXAMPLE="${REPO_ROOT}/.env.example"
ENV_FILE="${REPO_ROOT}/.env"
WORKSPACE_DIR="${REPO_ROOT}/zap-workplace"
FORCE=0
START=0
USE_GHCR=0
WORKSPACE_SET=0
WAIT_TIMEOUT=300

usage() {
  cat <<'EOF'
Usage: ./bin/bootstrap-local.sh [--start [--ghcr]] [--wait-timeout SECONDS]
                                [--force] [--workspace /absolute/path]

Prepare private .env settings and workspace directories for local Docker use.
Setup generates MCP and ZAP API keys and an Operation ID signing key.
Fresh installations save a unique Compose project name in .env.
New settings allow the personal client to confirm a stopped tracking-lost
scan, disable JWT, and allow the bundled localhost/private-network demo targets.

Use --start to download missing release images, start MCP and ZAP without
building source, wait for container health, and verify authenticated MCP
readiness. Compose uses the configured images (Docker Hub by default).
Add --ghcr to use GitHub Container Registry for both images for this start
only. The MCP release tag, ZAP digest and registry settings in .env stay the same.
The health wait defaults to 300 seconds. --wait-timeout accepts 1 through 900 seconds.
Optional demos: docker compose --profile demos up -d juice-shop petstore

--force replaces .env and rotates all three keys, invalidating existing
Operation IDs. It keeps the project, data volume and workspace by default.
Do not use it to restart or repair the stack.
--workspace applies when creating or resetting settings. Resetting an existing
.env uses Docker Compose to resolve its storage settings.
EOF
}

base_compose() {
  docker compose --project-directory "$REPO_ROOT" --env-file "${settings_file:-$ENV_FILE}" \
    -f "$REPO_ROOT/docker-compose.yml" "$@"
}

compose() {
  MCP_DATA_VOLUME="$volume" LOCAL_ZAP_WORKPLACE_FOLDER="$workspace" base_compose -p "$project" "$@"
}

# Compose supplies the legacy project name and resolves .env quoting and defaults.
read_storage_settings() {
  local settings line
  settings="$(base_compose config --environment 2>/dev/null |
    grep -E '^(COMPOSE_PROJECT_NAME|MCP_DATA_VOLUME|LOCAL_ZAP_WORKPLACE_FOLDER|COMPOSE_FILE|COMPOSE_ENV_FILES)=')" || return 1
  project="" volume="" workspace=""
  while IFS= read -r line; do
    case "$line" in
      COMPOSE_PROJECT_NAME=*) project="${line#*=}" ;;
      MCP_DATA_VOLUME=*) volume="${line#*=}" ;;
      LOCAL_ZAP_WORKPLACE_FOLDER=*) workspace="${line#*=}" ;;
      COMPOSE_FILE=*|COMPOSE_ENV_FILES=*)
        echo "COMPOSE_FILE or COMPOSE_ENV_FILES selects a custom setup. Use Compose manually." >&2
        return 1 ;;
    esac
  done <<< "$settings"
  [[ "$project" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || return 1
  [[ -z "$volume" || "$volume" =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]*$ ]] || return 1
  verify_storage
}

# A multiline value can look like a setting in --environment. Pinning the
# three values must leave the Compose model unchanged. Never log either model.
verify_storage() {
  local original pinned
  original="$(base_compose config --format json 2>/dev/null)" || return 1
  pinned="$(compose config --format json 2>/dev/null)" || return 1
  [[ "$original" == "$pinned" ]]
}

check_storage() {
  local containers owner directory files volumes name logical
  local data_volume="${volume:-${project}_mcp-data}"

  # Stopped containers also belong to their original checkout.
  containers="$(docker ps -a --filter label=com.docker.compose.project --format \
    '{{.Label "com.docker.compose.project"}}|{{.Label "com.docker.compose.project.working_dir"}}|{{.Label "com.docker.compose.project.config_files"}}')"
  while IFS='|' read -r owner directory files; do
    [[ "$owner" == "$project" || "$directory" -ef "$REPO_ROOT" ]] || continue
    if [[ "$owner" != "$project" || "$directory" != "$REPO_ROOT" || "$files" != "$REPO_ROOT/docker-compose.yml" || ! -f "$ENV_FILE" ]]; then
      echo "Compose ownership conflict. Use the original checkout, Compose files and private .env." >&2
      return 1
    fi
  done <<< "$containers"

  # A named volume survives 'compose down', even when no containers remain.
  volumes="$(docker volume ls --filter "name=$data_volume" --format \
    '{{.Name}} {{.Label "com.docker.compose.project"}} {{.Label "com.docker.compose.volume"}}')"
  while read -r name owner logical; do
    [[ "$name" == "$data_volume" ]] || continue
    if [[ ! -f "$ENV_FILE" || "$owner" != "$project" || "$logical" != mcp-data ]]; then
      echo "Cannot confirm ownership of the existing data volume. Check the original installation before starting." >&2
      return 1
    fi
  done <<< "$volumes"
}

prepare_start() {
  require_command docker
  read_release_config
  if ! docker info >/dev/null 2>&1; then
    echo "Docker is not running. Start Docker and retry --start." >&2
    return 1
  fi
  if ! docker compose up --help | grep -- '--wait-timeout' >/dev/null; then
    echo "Update Docker Compose to a version supporting --wait and --wait-timeout." >&2
    return 1
  fi

  check_storage
  printf 'Starting the configured release (%s). Compose will download missing images.\n' "$mcp_image"
}

read_release_config() {
  read_storage_settings || { echo "Cannot verify storage settings. Check .env or use Compose manually." >&2; return 1; }
  read_images
  if (( USE_GHCR )); then
    if [[ ! "$zap_image" =~ ^(zaproxy/zap-stable|ghcr\.io/zaproxy/zaproxy):[0-9]+\.[0-9]+\.[0-9]+@sha256:[0-9a-f]{64}$ ]]; then
      echo "--ghcr requires the official ZAP image pinned by version and SHA-256 digest." >&2
      return 1
    fi
    mcp_image="ghcr.io/${mcp_image#ghcr.io/}"
    zap_image="ghcr.io/zaproxy/zaproxy:${zap_image#*:}"
  fi
}

read_images() {
  local images
  if ! images="$(compose config --images mcp-server)" || ! zap_image="$(compose config --images zap)"; then
    echo "Local Compose settings are invalid. Correct .env and retry; existing settings were preserved." >&2
    return 1
  fi
  # Compose can include the dependent ZAP image in the MCP service output.
  mcp_image="$(awk -v zap="$zap_image" '$0 != zap' <<< "$images")"
  if [[ ! "$mcp_image" =~ ^(ghcr\.io/)?dtkmn/mcp-zap-server:v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "Use the official MCP repository and set IMAGE_TAG in .env to the verified release tag (vMAJOR.MINOR.PATCH)." >&2
    return 1
  fi
}

# Scope registry overrides to this invocation and verify the final Compose images.
compose_release() (
  local expected_mcp="$mcp_image" expected_zap="$zap_image"
  if (( USE_GHCR )); then
    export MCP_IMAGE_REPOSITORY="${mcp_image%:*}" ZAP_IMAGE="$zap_image"
    verify_storage || { echo "Changing registries would change storage settings." >&2; return 1; }
  fi
  read_images || return 1
  if [[ "$mcp_image" != "$expected_mcp" || "$zap_image" != "$expected_zap" ]]; then
    echo "Compose images changed after validation. Check .env before retrying." >&2
    return 1
  fi
  compose "$@"
)

start_stack() {
  if ! compose_release up -d --pull missing --no-build \
      --wait --wait-timeout "$WAIT_TIMEOUT" mcp-server zap; then
    echo "Startup failed. Check the Compose error above and inspect docker compose ps." >&2
    return 1
  fi

  if ! "$SCRIPT_DIR/self-serve-doctor.sh" --env-file "$ENV_FILE"; then
    echo "The containers started, but authenticated MCP readiness failed. Resolve the doctor failure before connecting your client." >&2
    return 1
  fi
  echo "Local release stack is ready."
}

require_command() {
  if ! command -v "$1" >/dev/null 2>&1; then
    echo "Missing required command: $1" >&2
    exit 1
  fi
}

[[ "${BASH_SOURCE[0]}" == "$0" ]] || return 0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --start)
      START=1
      shift
      ;;
    --ghcr)
      USE_GHCR=1
      shift
      ;;
    --wait-timeout)
      if [[ $# -lt 2 || ! "$2" =~ ^[1-9][0-9]{0,2}$ ]] || (( $2 > 900 )); then
        echo "--wait-timeout requires a whole number from 1 through 900." >&2
        exit 1
      fi
      WAIT_TIMEOUT="$2"
      shift 2
      ;;
    --force)
      FORCE=1
      shift
      ;;
    --workspace)
      if [[ $# -lt 2 || -z "$2" || "$2" == --* || "$2" == *$'\n'* || "$2" == *$'\r'* ]]; then
        echo "--workspace requires a path" >&2
        exit 1
      fi
      WORKSPACE_DIR="$2"
      WORKSPACE_SET=1
      shift 2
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

if (( USE_GHCR && ! START )); then
  echo "--ghcr requires --start." >&2
  exit 1
fi

if [[ -L "$ENV_FILE" || ( -e "$ENV_FILE" && ! -f "$ENV_FILE" ) ]]; then
  echo ".env must be a regular file. Resolve the conflicting path before setup." >&2
  exit 1
fi

# Bootstrap pins docker-compose.yml and .env. A different file selection can
# silently attach a different queue when switching from manual Compose.
if (( START || FORCE )); then
  for alternate in compose.yaml compose.yml docker-compose.yaml {docker-compose,compose}.override.{yml,yaml}; do
    if [[ -e "$REPO_ROOT/$alternate" || -L "$REPO_ROOT/$alternate" ]]; then
      echo "Found $alternate. Use your manual Compose setup." >&2
      echo "For a custom volume, follow the SQLite upgrade guide before setting MCP_DATA_VOLUME in .env." >&2
      exit 1
    fi
  done
  if [[ -n "${COMPOSE_FILE:-}" || -n "${COMPOSE_ENV_FILES:-}" ]]; then
    echo "COMPOSE_FILE or COMPOSE_ENV_FILES selects a custom setup. Use the same manual Compose command on every restart." >&2
    exit 1
  fi
  if [[ -n "${MCP_DATA_VOLUME+x}" || -n "${COMPOSE_PROJECT_NAME+x}" || -n "${LOCAL_ZAP_WORKPLACE_FOLDER+x}" ]]; then
    echo "Keep MCP_DATA_VOLUME, COMPOSE_PROJECT_NAME and LOCAL_ZAP_WORKPLACE_FOLDER in the installation's .env only." >&2
    exit 1
  fi
fi

settings_file=""
if [[ -f "$ENV_FILE" && "$FORCE" -ne 1 ]]; then
  if [[ "$WORKSPACE_SET" -eq 1 ]]; then
    echo "Existing workspace settings are preserved. --workspace applies only when creating settings or explicitly using --force." >&2
    exit 1
  fi
  echo "Existing .env, keys and workspace settings are preserved."
else
  if [[ -f "$ENV_FILE" ]]; then
    # Reset drops other variables, so a computed queue name could point elsewhere.
    assignment='^[^[:alnum:]_.#=:-]*(export[[:space:]]+)?'
    if grep -Eq "${assignment}"'(COMPOSE_PROJECT_NAME|MCP_DATA_VOLUME)[[:space:]]*[:=][^#]*\$' "$ENV_FILE"; then
      echo "Cannot reset storage settings. Use literal names in .env." >&2
      exit 1
    fi
    require_command docker
    read_storage_settings || { echo "Cannot verify existing storage. Keeping .env unchanged." >&2; exit 1; }
  fi
  require_command openssl
  if [[ ! -f "$ENV_EXAMPLE" ]]; then
    echo "Could not find $ENV_EXAMPLE" >&2
    exit 1
  fi
  if ! zap_key="$(openssl rand -hex 32)" || ! mcp_key="$(openssl rand -hex 32)" ||
     ! signing_key="$(openssl rand -hex 32)"; then
    echo "Could not generate local keys. Existing settings were preserved." >&2
    exit 1
  fi
  if [[ "$WORKSPACE_SET" -eq 0 && -n "${workspace:-}" && -f "$ENV_FILE" ]]; then
    WORKSPACE_DIR="$workspace"
  else
    mkdir -p "${WORKSPACE_DIR}/zap-wrk" "${WORKSPACE_DIR}/zap-home"
    WORKSPACE_DIR="$(cd "$WORKSPACE_DIR" && pwd)"
  fi
  settings_file="$(mktemp "${ENV_FILE}.tmp.XXXXXX")"
  trap 'rm -f "${settings_file:-}"' EXIT
  # Escape special characters in a double-quoted Compose .env value.
  workspace_value="$(printf '%s\n' "$WORKSPACE_DIR" | sed 's/["\\]/\\&/g; s/\$/$$/g; s/^/"/; s/$/"/')"
  BOOTSTRAP_ZAP_KEY="$zap_key" BOOTSTRAP_MCP_KEY="$mcp_key" \
  BOOTSTRAP_SIGNING_KEY="$signing_key" BOOTSTRAP_WORKSPACE="$workspace_value" awk '
    BEGIN {
      settings["ZAP_API_KEY"]=ENVIRON["BOOTSTRAP_ZAP_KEY"]
      settings["MCP_API_KEY"]=ENVIRON["BOOTSTRAP_MCP_KEY"]
      settings["MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET"]=ENVIRON["BOOTSTRAP_SIGNING_KEY"]
      settings["MCP_BOOTSTRAP_CLIENT_SCOPES"]="*,zap:scan:queue:reconcile"
      settings["MCP_BOOTSTRAP_OPERATOR_CLIENT_ID"]="${MCP_CLIENT_ID:-default-client}"
      settings["LOCAL_ZAP_WORKPLACE_FOLDER"]=ENVIRON["BOOTSTRAP_WORKSPACE"]
      settings["MCP_SECURITY_MODE"]="api-key"
      settings["MCP_SECURITY_ENABLED"]="true"
      settings["MCP_SECURITY_ALLOW_PLACEHOLDER_API_KEY"]="false"
      settings["JWT_ENABLED"]="false"
      settings["ZAP_ALLOW_LOCALHOST"]="true"
      settings["ZAP_ALLOW_PRIVATE_NETWORKS"]="true"
    }
    {
      key=substr($0, 1, index($0, "=")-1)
      if (key in settings) {
        print key "=" settings[key]
        found[key]=1
      } else {
        print
      }
    }
    END { for (key in settings) if (!(key in found)) print key "=" settings[key] }
  ' "$ENV_EXAMPLE" > "$settings_file"
  if [[ -f "$ENV_FILE" ]]; then
    if grep -Eq "${assignment}COMPOSE_PROJECT_NAME[[:space:]]*[:=]" "$ENV_FILE"; then
      printf 'COMPOSE_PROJECT_NAME=%s\n' "$project" >> "$settings_file"
    fi
    [[ -z "$volume" ]] || printf 'MCP_DATA_VOLUME=%s\n' "$volume" >> "$settings_file"
    workspace="$WORKSPACE_DIR"
    verify_storage || { echo "Cannot preserve storage during reset. Keeping .env unchanged." >&2; exit 1; }
  else
    project_id="$(openssl rand -hex 8)"
    printf 'COMPOSE_PROJECT_NAME=mcp-zap-%s\n' "$project_id" >> "$settings_file"
  fi
  chmod 600 "$settings_file"
fi

if [[ "$START" -eq 1 ]]; then prepare_start; fi
if [[ -n "$settings_file" ]]; then
  mv -f "$settings_file" "$ENV_FILE"
  settings_file=""

  printf 'Local settings created at %s.\n' "$ENV_FILE"
fi

if [[ "$START" -eq 1 ]]; then
  start_stack
else
  echo "Settings are ready. Start the released stack with ./bin/bootstrap-local.sh --start."
fi
