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

For a source checkout, use ./dev.sh to prepare settings and build locally.
Use --start only with a published release. It downloads missing images,
starts the stack and verifies authenticated MCP readiness without building
source. Compose uses the configured images (Docker Hub by default).
Add --ghcr to use GitHub Container Registry for both images for this start
only. The MCP release tag, ZAP digest and registry settings in .env stay the same.
The health wait defaults to 300 seconds. --wait-timeout accepts 1 through 900 seconds.
Optional demos: docker compose --profile demos up -d juice-shop petstore

Setup never overwrites an existing .env, even with --force. Keep the original
database, passwords, signing key, client identity and workspace for upgrades.
Use --workspace only when creating settings for a new installation.
EOF
}

base_compose() {
  docker compose --project-directory "$REPO_ROOT" --env-file "${settings_file:-$ENV_FILE}" \
    -f "$REPO_ROOT/docker-compose.yml" "$@"
}

compose() {
  POSTGRES_DATA_VOLUME="$pg_volume" LOCAL_ZAP_WORKPLACE_FOLDER="$workspace" base_compose -p "$project" "$@"
}

# Compose supplies the legacy project name and resolves .env quoting and defaults.
read_storage_settings() {
  local settings line
  settings="$(base_compose config --environment 2>/dev/null |
    grep -E -e '^(COMPOSE_PROJECT_NAME|POSTGRES_DATA_VOLUME|LOCAL_ZAP_WORKPLACE_FOLDER|COMPOSE_FILE|COMPOSE_ENV_FILES)=' \
            -e '^(IMAGE_TAG|SPRING_PROFILES_ACTIVE|ZAP_SCAN_(JOBS_STORE_BACKEND|QUEUE_STORE_BACKEND|LAUNCH_JOURNAL_DIRECTORY))=')" || return 1
  project="" pg_volume="" workspace=""
  while IFS= read -r line; do
    case "$line" in
      COMPOSE_PROJECT_NAME=*) project="${line#*=}" ;;
      POSTGRES_DATA_VOLUME=*) pg_volume="${line#*=}" ;;
      LOCAL_ZAP_WORKPLACE_FOLDER=*) workspace="${line#*=}" ;;
      IMAGE_TAG=*)
        if [[ "$line" =~ ^IMAGE_TAG=v0\.([0-9]+)\. ]] && (( 10#${BASH_REMATCH[1]} < 20 )); then
          echo "The existing IMAGE_TAG predates v0.20.0. Preserve that installation and follow the PostgreSQL upgrade guide." >&2
          return 1
        fi ;;
      SPRING_PROFILES_ACTIVE=*)
        if [[ ",${line#*=}," =~ ,[[:space:]]*sqlite[[:space:]]*, ]]; then
          echo "The existing sqlite profile is unsupported. Preserve the original store and follow the PostgreSQL upgrade guide." >&2
          return 1
        fi ;;
      ZAP_SCAN_*=*)
        echo "Remove the retired ${line%%=*} setting from the existing configuration after reviewing the PostgreSQL upgrade guide." >&2
        return 1 ;;
      COMPOSE_FILE=*|COMPOSE_ENV_FILES=*)
        echo "COMPOSE_FILE or COMPOSE_ENV_FILES selects a custom setup. Use Compose manually." >&2
        return 1 ;;
    esac
  done <<< "$settings"
  [[ "$project" =~ ^[a-z0-9][a-z0-9_-]*$ ]] || return 1
  [[ -z "$pg_volume" || "$pg_volume" =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]*$ ]] || return 1
  verify_storage
}

# A multiline value can look like a setting in --environment. Pinning the
# three values must leave the Compose model unchanged. The shell must not
# mask a saved image or database profile. Never log either model.
verify_storage() {
  local original pinned
  original="$(base_compose config --format json 2>/dev/null)" || return 1
  pinned="$(unset IMAGE_TAG SPRING_PROFILES_ACTIVE; compose config --format json 2>/dev/null)" || return 1
  if [[ "$original" != "$pinned" ]]; then
    echo "Compose settings changed after validation. Check storage, IMAGE_TAG and SPRING_PROFILES_ACTIVE in .env and remove conflicting shell overrides." >&2
    return 1
  fi
}

check_identity_overrides() {
  local key
  for key in POSTGRES_DATA_VOLUME COMPOSE_PROJECT_NAME LOCAL_ZAP_WORKPLACE_FOLDER \
      POSTGRES_DB POSTGRES_ADMIN_PASSWORD POSTGRES_MIGRATOR_PASSWORD POSTGRES_MCP_PASSWORD \
      POSTGRES_ZAP_OBSERVER_PASSWORD MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET JWT_SECRET \
      MCP_API_KEY ZAP_API_KEY MCP_CLIENT_ID ZAP_SCAN_JOBS_STORE_POSTGRES_URL \
      ZAP_SCAN_JOBS_STORE_POSTGRES_USERNAME ZAP_SCAN_JOBS_STORE_POSTGRES_PASSWORD \
      ZAP_SCAN_JOBS_STORE_POSTGRES_TABLE_NAME SPRING_FLYWAY_ENABLED; do
    if [[ -n "${!key+x}" ]]; then
      echo "Keep $key in the existing installation's .env only. Remove the shell override before starting." >&2
      return 1
    fi
  done
}

check_storage() {
  local containers owner directory files
  local expected_files="${1:-$REPO_ROOT/docker-compose.yml}"

  # Stopped containers also belong to their original checkout.
  containers="$(docker ps -a --filter label=com.docker.compose.project --format \
    '{{.Label "com.docker.compose.project"}}|{{.Label "com.docker.compose.project.working_dir"}}|{{.Label "com.docker.compose.project.config_files"}}')"
  while IFS='|' read -r owner directory files; do
    [[ "$owner" == "$project" || "$directory" -ef "$REPO_ROOT" ]] || continue
    # Demo containers in a source checkout may use just the bundled base file.
    if [[ "$owner" != "$project" || "$directory" != "$REPO_ROOT" || ! -f "$ENV_FILE" ||
          ( "$files" != "$expected_files" && "$files" != "$REPO_ROOT/docker-compose.yml" ) ]]; then
      echo "Compose ownership conflict. Use the original checkout, Compose files and private .env." >&2
      return 1
    fi
  done <<< "$containers"

  local volumes name logical found=0
  local postgres_volume="${pg_volume:-${project}_postgres-data}"
  # Named volumes survive 'compose down', even when no containers remain.
  volumes="$(docker volume ls --filter "name=$postgres_volume" --format \
    '{{.Name}} {{.Label "com.docker.compose.project"}} {{.Label "com.docker.compose.volume"}}')"
  while read -r name owner logical; do
    [[ "$name" == "$postgres_volume" ]] || continue
    found=1
    if [[ ! -f "$ENV_FILE" || "$owner" != "$project" || "$logical" != postgres-data ]]; then
      echo "Cannot confirm ownership of the existing PostgreSQL data volume. Check the original installation before starting." >&2
      return 1
    fi
  done <<< "$volumes"

  local home="${workspace:-./zap-workplace}/zap-home"
  [[ "$home" == /* ]] || home="$REPO_ROOT/$home"
  if (( ! found )) && [[ -e "$home/mcpzap-state/instance-id" ]]; then
    echo "Existing workspace has no matching PostgreSQL volume. Restore the original volume and project settings before starting." >&2
    return 1
  fi
}

# Use the effective Compose environment, including quoted values and interpolation.
# Never print these settings. An explicitly blank signing key disables JWT fallback.
check_required_settings() {
  local signing_variable
  # Compose considers quoted whitespace a value. MCP would use a process-local
  # signing key in that case. Reject placeholders copied from .env.example too.
  signing_variable="$(compose config --environment 2>/dev/null | awk '
    /^(POSTGRES_(ADMIN|MIGRATOR|MCP|ZAP_OBSERVER)_PASSWORD|MCP_API_KEY|ZAP_API_KEY|MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET)=/ {
      if (/^[^=]+=([[:space:]]*|your-secure-.*-here)$/) invalid = 1
      if (/^MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET=/) dedicated = 1
    }
    /^JWT_SECRET=([[:space:]]*|your-secure-.*-here)$/ { invalid_jwt = 1 }
    END {
      if (invalid || (!dedicated && invalid_jwt)) exit 1
      print dedicated ? "MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET" : "JWT_SECRET"
    }
  ')" || return 1
  # Compose 2.38 evaluates nested required expressions even in unused branches.
  # Require only the selected name. An apparent assignment inside a multiline
  # value cannot satisfy Compose's check of the actual variable.
  base_compose -f - config --quiet >/dev/null 2>&1 <<YAML
x-required-upgrade-settings:
  admin: \${POSTGRES_ADMIN_PASSWORD:?required}
  migrator: \${POSTGRES_MIGRATOR_PASSWORD:?required}
  runtime: \${POSTGRES_MCP_PASSWORD:?required}
  observer: \${POSTGRES_ZAP_OBSERVER_PASSWORD:?required}
  mcp: \${MCP_API_KEY:?required}
  zap: \${ZAP_API_KEY:?required}
  signing: \${${signing_variable}:?required}
YAML
}

validate_upgrade() {
  local configured bundled
  if ! check_required_settings; then
    echo "Restore existing PostgreSQL passwords, API keys and the Operation ID signing key in .env. See the PostgreSQL upgrade guide." >&2
    return 1
  fi
  # The local bootstrap and observer use one bundled database and login set.
  # Compare models instead of parsing JDBC URLs or resolving passwords ourselves.
  configured="$(compose config --format json 2>/dev/null)" || return 1
  bundled="$(ZAP_SCAN_JOBS_STORE_POSTGRES_URL='' ZAP_SCAN_JOBS_STORE_POSTGRES_USERNAME='' \
    ZAP_SCAN_JOBS_STORE_POSTGRES_PASSWORD='' ZAP_SCAN_JOBS_STORE_POSTGRES_TABLE_NAME='' \
    SPRING_FLYWAY_ENABLED=false compose config --format json 2>/dev/null)" || return 1
  if [[ "$configured" != "$bundled" ]]; then
    echo "The existing job store or migration settings differ from bundled PostgreSQL." >&2
    echo "Keep your external database configuration or use one local POSTGRES_DB and runtime login." >&2
    return 1
  fi
}

prepare_start() {
  require_command docker
  read_release_config
  validate_upgrade
  local release_tag
  release_tag="$(sed -n 's/^IMAGE_TAG=//p' "$ENV_EXAMPLE")"
  if [[ "${mcp_image##*:}" != "$release_tag" ]]; then
    echo "IMAGE_TAG must match this installer (v0.20.0 or newer). Keep the original settings and database and follow the upgrade guide." >&2
    return 1
  fi
  if ! docker info >/dev/null 2>&1; then
    echo "Docker is not running. Start Docker and retry --start." >&2
    return 1
  fi
  if ! docker compose up --help | grep -- '--wait-timeout' >/dev/null; then
    echo "Update Docker Compose to a version supporting --wait and --wait-timeout." >&2
    return 1
  fi

  check_storage
  # Resolve the release before saving new settings or starting PostgreSQL.
  # An unpublished tag must never fall back to a different server version.
  if ! docker image inspect "$mcp_image" >/dev/null 2>&1 &&
     ! docker pull --quiet "$mcp_image" >/dev/null; then
    echo "Cannot obtain $mcp_image. Check release availability and registry access. For a source checkout use ./dev.sh." >&2
    return 1
  fi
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
  local all_images zap_images bootstrap_images unexpected
  if ! postgres_image="$(compose config --images postgres)" ||
     ! bootstrap_images="$(compose config --images bootstrap)" ||
     ! zap_images="$(compose config --images zap)" ||
     ! all_images="$(compose config --images mcp-server)"; then
    echo "Local Compose settings are invalid. Correct .env and retry; existing settings were preserved." >&2
    return 1
  fi
  # Compose includes dependency images when querying a service with depends_on.
  mcp_image="$(awk -v pg="$postgres_image" '$0 != pg' <<< "$bootstrap_images")"
  zap_image="$(awk -v mcp="$mcp_image" -v pg="$postgres_image" '$0 != mcp && $0 != pg' <<< "$zap_images")"
  unexpected="$(awk -v mcp="$mcp_image" -v zap="$zap_image" -v pg="$postgres_image" '$0 != mcp && $0 != zap && $0 != pg' <<< "$all_images")"
  if [[ -n "$unexpected" || -z "$zap_image" || -z "$postgres_image" ]]; then
    echo "Local Compose resolved unexpected service images. Check .env before retrying." >&2
    return 1
  fi
  if [[ ! "$mcp_image" =~ ^(ghcr\.io/)?dtkmn/mcp-zap-server:v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "Use the official MCP repository and set IMAGE_TAG in .env to the verified release tag (vMAJOR.MINOR.PATCH)." >&2
    return 1
  fi
  if [[ ! "$postgres_image" =~ ^(docker\.io/)?(library/)?postgres:16-alpine@sha256:[0-9a-f]{64}$ ]]; then
    echo "Use the official PostgreSQL 16 Alpine image pinned by SHA-256 digest in POSTGRES_IMAGE." >&2
    return 1
  fi
}

# Scope registry overrides to this invocation and verify the final Compose images.
compose_release() (
  local expected_mcp="$mcp_image" expected_zap="$zap_image" expected_pg="$postgres_image"
  if (( USE_GHCR )); then
    # A registry override must not re-interpolate any non-image field (including
    # keys and database settings) to a new value. Never print the resolved model.
    local before after
    before="$(compose config --format json 2>/dev/null | sed '/^[[:space:]]*"image":/d')" || return 1
    export MCP_IMAGE_REPOSITORY="${mcp_image%:*}" ZAP_IMAGE="$zap_image"
    after="$(compose config --format json 2>/dev/null | sed '/^[[:space:]]*"image":/d')" || return 1
    if [[ "$before" != "$after" ]] || ! verify_storage; then
      echo "Changing registries would change storage settings or other configuration." >&2
      return 1
    fi
  fi
  read_images || return 1
  if [[ "$mcp_image" != "$expected_mcp" || "$zap_image" != "$expected_zap" || "$postgres_image" != "$expected_pg" ]]; then
    echo "Compose images changed after validation. Check .env before retrying." >&2
    return 1
  fi
  compose "$@"
)

start_stack() {
  if ! compose_release up -d --pull missing --no-build \
      --wait --wait-timeout "$WAIT_TIMEOUT" mcp-server zap postgres; then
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
if (( FORCE )) && [[ -f "$ENV_FILE" ]]; then
  echo "Refusing to replace an existing .env with --force. Repeat setup without --force to keep credentials and Operation IDs." >&2
  exit 1
fi

if (( START )); then
  for alternate in compose.yaml compose.yml docker-compose.yaml {docker-compose,compose}.override.{yml,yaml}; do
    if [[ -e "$REPO_ROOT/$alternate" || -L "$REPO_ROOT/$alternate" ]]; then
      echo "Found $alternate. Use your manual Compose setup." >&2
      echo "For a custom PostgreSQL volume, set POSTGRES_DATA_VOLUME in .env." >&2
      exit 1
    fi
  done
  if [[ -n "${COMPOSE_FILE:-}" || -n "${COMPOSE_ENV_FILES:-}" ]]; then
    echo "COMPOSE_FILE or COMPOSE_ENV_FILES selects a custom setup. Use the same manual Compose command on every restart." >&2
    exit 1
  fi
  check_identity_overrides
fi

settings_file=""
if [[ -f "$ENV_FILE" ]]; then
  if [[ "$WORKSPACE_SET" -eq 1 ]]; then
    echo "Existing workspace settings are preserved. --workspace applies only when creating settings." >&2
    exit 1
  fi
  echo "Existing .env, keys and workspace settings are preserved."
else
  if [[ -e "$WORKSPACE_DIR/zap-home/mcpzap-state/instance-id" ]]; then
    echo "An existing ZAP workspace was found. Restore its private .env and original database before setup." >&2
    exit 1
  fi
  require_command openssl
  if [[ ! -f "$ENV_EXAMPLE" ]]; then
    echo "Could not find $ENV_EXAMPLE" >&2
    exit 1
  fi
  if ! zap_key="$(openssl rand -hex 32)" || ! mcp_key="$(openssl rand -hex 32)" ||
     ! signing_key="$(openssl rand -hex 32)" ||
     ! pg_admin_pass="$(openssl rand -hex 32)" ||
     ! pg_migrator_pass="$(openssl rand -hex 32)" ||
     ! pg_mcp_pass="$(openssl rand -hex 32)" ||
     ! pg_observer_pass="$(openssl rand -hex 32)"; then
    echo "Could not generate local keys. Existing settings were preserved." >&2
    exit 1
  fi
  mkdir -p "${WORKSPACE_DIR}/zap-wrk" "${WORKSPACE_DIR}/zap-home"
  WORKSPACE_DIR="$(cd "$WORKSPACE_DIR" && pwd)"
  settings_file="$(mktemp "${ENV_FILE}.tmp.XXXXXX")"
  trap 'rm -f "${settings_file:-}"' EXIT
  # Escape special characters in a double-quoted Compose .env value.
  workspace_value="$(printf '%s\n' "$WORKSPACE_DIR" | sed 's/["\\]/\\&/g; s/\$/$$/g; s/^/"/; s/$/"/')"
  BOOTSTRAP_ZAP_KEY="$zap_key" BOOTSTRAP_MCP_KEY="$mcp_key" \
  BOOTSTRAP_SIGNING_KEY="$signing_key" BOOTSTRAP_WORKSPACE="$workspace_value" \
  BOOTSTRAP_PG_ADMIN="$pg_admin_pass" BOOTSTRAP_PG_MIGRATOR="$pg_migrator_pass" \
  BOOTSTRAP_PG_MCP="$pg_mcp_pass" BOOTSTRAP_PG_OBSERVER="$pg_observer_pass" awk '
    BEGIN {
      settings["ZAP_API_KEY"]=ENVIRON["BOOTSTRAP_ZAP_KEY"]
      settings["MCP_API_KEY"]=ENVIRON["BOOTSTRAP_MCP_KEY"]
      settings["MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET"]=ENVIRON["BOOTSTRAP_SIGNING_KEY"]
      settings["POSTGRES_ADMIN_PASSWORD"]=ENVIRON["BOOTSTRAP_PG_ADMIN"]
      settings["POSTGRES_MIGRATOR_PASSWORD"]=ENVIRON["BOOTSTRAP_PG_MIGRATOR"]
      settings["POSTGRES_MCP_PASSWORD"]=ENVIRON["BOOTSTRAP_PG_MCP"]
      settings["POSTGRES_ZAP_OBSERVER_PASSWORD"]=ENVIRON["BOOTSTRAP_PG_OBSERVER"]
      settings["MCP_BOOTSTRAP_CLIENT_SCOPES"]="*,zap:scan:queue:reconcile"
      settings["MCP_BOOTSTRAP_OPERATOR_CLIENT_ID"]="${MCP_CLIENT_ID:-default-client}"
      settings["LOCAL_ZAP_WORKPLACE_FOLDER"]=ENVIRON["BOOTSTRAP_WORKSPACE"]
      settings["MCP_SECURITY_MODE"]="api-key"
      settings["MCP_SECURITY_ENABLED"]="true"
      settings["MCP_SECURITY_ALLOW_PLACEHOLDER_API_KEY"]="false"
      settings["JWT_ENABLED"]="false"
      settings["ZAP_ALLOW_LOCALHOST"]="true"
      settings["ZAP_ALLOW_PRIVATE_NETWORKS"]="true"
      settings["SPRING_PROFILES_ACTIVE"]="postgres"
      settings["SPRING_FLYWAY_ENABLED"]="false"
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
  project_id="$(openssl rand -hex 8)"
  printf 'COMPOSE_PROJECT_NAME=mcp-zap-%s\n' "$project_id" >> "$settings_file"
  chmod 600 "$settings_file"
fi

if [[ "$START" -eq 1 ]]; then prepare_start; fi
if [[ -n "$settings_file" ]]; then
  # Never replace settings created concurrently by another installer.
  ln "$settings_file" "$ENV_FILE" || { echo "Cannot create .env. Existing settings were preserved." >&2; exit 1; }
  rm -f "$settings_file"
  settings_file=""

  printf 'Local settings created at %s.\n' "$ENV_FILE"
fi

if [[ "$START" -eq 1 ]]; then
  start_stack
else
  echo "Settings are ready. Use ./dev.sh for a local source build or ./bin/bootstrap-local.sh --start for a published release."
fi
