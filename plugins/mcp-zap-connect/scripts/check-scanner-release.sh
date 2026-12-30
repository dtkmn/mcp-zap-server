#!/usr/bin/env bash
set -euo pipefail

SCANNER_RELEASE_TAG='v0.20.0'
SCANNER_RELEASE_IMAGE="dtkmn/mcp-zap-server:${SCANNER_RELEASE_TAG}"

block() { printf '%s: %s\n' "$1" "$2"; exit 2; }
usage() {
  printf '%s\n' 'Usage: bash check-scanner-release.sh --directory /absolute/scanner-checkout' \
    'Verify the checkout and Docker image. Cache the official release commit after the first successful check.' \
    'Exit 0: COMPATIBLE. Exit 2: blocked; preserve the installation and report the reason.'
}

DIRECTORY=''
while [[ $# -gt 0 ]]; do
  case "$1" in
    --directory)
      [[ $# -ge 2 && -z "$DIRECTORY" ]] || block INVALID_ARGUMENT 'Supply one installation directory.'
      DIRECTORY="$2"; shift 2 ;;
    --help|-h) usage; exit 0 ;;
    *) block INVALID_ARGUMENT 'Use --help for the supported arguments.' ;;
  esac
done

[[ "$DIRECTORY" == /* && "$DIRECTORY" != / && "$DIRECTORY" != *$'\n'* && "$DIRECTORY" != *$'\r'* && -d "$DIRECTORY" ]] ||
  block INVALID_DIRECTORY 'Select an absolute, existing scanner checkout, not the filesystem root.'
canonical="$(cd "$DIRECTORY" && pwd -P)"
[[ "$DIRECTORY" == "$canonical" ]] || block INVALID_DIRECTORY 'Use the real checkout path without linked components.'
command -v git >/dev/null 2>&1 || block GIT_MISSING 'Git is required to verify the selected release.'
for variable in GIT_DIR GIT_COMMON_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_REPLACE_REF_BASE; do
  [[ -z "${!variable:-}" ]] || block ENVIRONMENT_CONFLICT 'A Git environment override changes the selected checkout. Review it without changing the installation.'
done
# Clients pass credentials and other settings through Git's per-command config.
# Ignore both forms for local reads so they cannot redirect checkout verification.
git_read=(env -u GIT_CONFIG_COUNT -u GIT_CONFIG_PARAMETERS git --no-optional-locks --no-replace-objects -C "$DIRECTORY")
root="$("${git_read[@]}" rev-parse --show-toplevel 2>/dev/null)" || block RELEASE_MISMATCH 'The selected directory is not a Git checkout.'
[[ "$root" == "$DIRECTORY" ]] || block RELEASE_MISMATCH 'Select the checkout root, not a subdirectory.'
head="$("${git_read[@]}" rev-parse --verify HEAD 2>/dev/null)" || block RELEASE_MISMATCH 'The checkout has no verifiable commit.'
tag="$("${git_read[@]}" rev-parse --verify "refs/tags/${SCANNER_RELEASE_TAG}^{commit}" 2>/dev/null)" ||
  block RELEASE_MISMATCH 'The supported release tag is unavailable locally. No fetch or checkout was attempted.'
[[ "$head" == "$tag" ]] || block RELEASE_MISMATCH 'Select the checkout at the supported release tag.'
# Only trust a pin in the user's private cache, never metadata supplied by the checkout.
cache_error() { block RELEASE_CACHE_INVALID 'Use a private, user-owned release cache outside the scanner checkout. Remove an invalid pin to verify it again online.'; }
cache_mode() {
  if [[ "$OSTYPE" == darwin* ]]; then stat -f '%Lp' "$1"; else stat -c '%a' "$1"; fi
}
cache_base=${XDG_CACHE_HOME:-${HOME:+"${HOME}/.cache"}}
cache_base=${cache_base%/}
cache_dir=$cache_base/mcp-zap-connect
[[ "$cache_base" == /* && "$cache_dir/" != *'/../'* && "$cache_dir/" != *'/./'* && "$cache_dir" != *'//'* ]] || cache_error
# Compare directory identity so alternate case spellings cannot select the checkout.
cache_anchor=''
ancestor=$cache_dir
while [[ -n "$ancestor" ]]; do
  [[ ! -L "$ancestor" && ! "$ancestor" -ef "$DIRECTORY" ]] || cache_error
  if [[ -z "$cache_anchor" && "$ancestor" != "$cache_dir" && -e "$ancestor" ]]; then
    cache_anchor=$ancestor
  fi
  ancestor=${ancestor%/*}
done
[[ -d "$cache_anchor" && -O "$cache_anchor" ]] || cache_error
mode="$(cache_mode "$cache_anchor")" && (( (8#$mode & 022) == 0 )) || cache_error
umask 077
mkdir -p -- "$cache_dir" 2>/dev/null || cache_error
[[ -d "$cache_dir" && -O "$cache_dir" && "$(cache_mode "$cache_dir")" == 700 ]] || cache_error
pin_file="$cache_dir/${SCANNER_RELEASE_TAG}.commit"
read_pin() {
  [[ -f "$pin_file" && ! -L "$pin_file" && -O "$pin_file" && "$(cache_mode "$pin_file")" == 600 ]] &&
    [[ "$(wc -c < "$pin_file")" -eq 41 ]] &&
    IFS= read -r release_commit < "$pin_file" && [[ "$release_commit" =~ ^[0-9a-f]{40}$ ]] || cache_error
}
cache_miss=false
if [[ -e "$pin_file" || -L "$pin_file" ]]; then
  read_pin
else
  cache_miss=true
  release_url="https://api.github.com/repos/dtkmn/mcp-zap-server/commits/refs%2Ftags%2F${SCANNER_RELEASE_TAG}"
  release_commit="$(curl --disable --fail --silent --proto '=https' --connect-timeout 4 --max-time 10 \
    --max-filesize 80 --header 'Accept: application/vnd.github.sha' -- "$release_url" 2>/dev/null)" &&
    [[ "$release_commit" =~ ^[0-9a-f]{40}$ ]] ||
    block RELEASE_UNAVAILABLE 'The official release commit could not be verified. Check curl, GitHub API availability and network access before continuing.'
fi
[[ "$head" == "$release_commit" ]] ||
  block RELEASE_MISMATCH 'The checkout or release tag differs from the supported scanner release. Preserve it and use its own deployment instructions.'

required_files=(
  .env.example docker-compose.yml build.gradle .mcp/server.json
  bin/bootstrap-local.sh bin/self-serve-doctor.sh bin/scanner-readiness.sh
  docs/getting-started/SELF_SERVE_FIRST_RUN.md
)
for directory in bin .mcp docs docs/getting-started; do
  [[ -d "$DIRECTORY/$directory" && ! -L "$DIRECTORY/$directory" ]] ||
    block MODIFIED_SETUP 'A required setup directory is missing or linked.'
done
for relative in "${required_files[@]}"; do
  file="$DIRECTORY/$relative"
  [[ -f "$file" && ! -L "$file" ]] || block MODIFIED_SETUP 'A required release file is missing, linked or not a regular file.'
  expected="$("${git_read[@]}" rev-parse "${release_commit}:${relative}" 2>/dev/null)" || block MODIFIED_SETUP 'A required file is absent from the supported release.'
  actual="$("${git_read[@]}" hash-object --no-filters -- "$file" 2>/dev/null)" || block MODIFIED_SETUP 'A required setup file could not be read.'
  [[ "$actual" == "$expected" ]] || block MODIFIED_SETUP 'Setup files or version metadata differ from the supported release. No files were replaced.'
  [[ "$relative" != bin/*.sh || -x "$file" ]] || block MODIFIED_SETUP 'A required setup helper is not executable.'
done
"${git_read[@]}" diff --cached --no-ext-diff --quiet "$release_commit" -- "${required_files[@]}" ||
  block MODIFIED_SETUP 'Staged setup changes require manual review; the index was not changed.'

for variable in COMPOSE_FILE COMPOSE_ENV_FILES COMPOSE_PROFILES; do
  [[ -z "${!variable:-}" ]] || block CUSTOM_DEPLOYMENT 'An inherited Compose override requires its existing deployment procedure.'
done
for alternate in compose.yaml compose.yml docker-compose.yaml compose.override.yaml compose.override.yml docker-compose.override.yaml docker-compose.override.yml; do
  [[ ! -e "$DIRECTORY/$alternate" && ! -L "$DIRECTORY/$alternate" ]] ||
    block CUSTOM_DEPLOYMENT 'An alternate Compose file exists. Preserve it and use the custom deployment procedure.'
done
env_file="$DIRECTORY/.env"
if [[ -e "$env_file" || -L "$env_file" ]]; then
  [[ -f "$env_file" && ! -L "$env_file" ]] || block CUSTOM_DEPLOYMENT 'The existing .env must be a regular, unlinked file.'
else
  # Bootstrap copies image selection from this verified template when creating settings.
  env_file="$DIRECTORY/.env.example"
fi
if grep -Eq '^[[:space:]]*(export[[:space:]]+)?(COMPOSE_FILE|COMPOSE_ENV_FILES|COMPOSE_PROFILES)[[:space:]]*=' "$env_file"; then
  block CUSTOM_DEPLOYMENT 'Private settings select a custom Compose configuration. No settings were changed.'
fi
command -v docker >/dev/null 2>&1 || block DOCKER_MISSING 'Docker Compose is required to resolve the selected image.'
compose=(docker compose --project-directory "$DIRECTORY" --env-file "$env_file" -f "$DIRECTORY/docker-compose.yml")
if ! images="$("${compose[@]}" config --images mcp-server 2>/dev/null)" ||
   ! zap_images="$("${compose[@]}" config --images zap 2>/dev/null)" ||
   ! bootstrap_images="$("${compose[@]}" config --images bootstrap 2>/dev/null)" ||
   ! postgres_image="$("${compose[@]}" config --images postgres 2>/dev/null)"; then
  block CONFIGURATION_INVALID 'Compose could not resolve the scanner image. Inspect its diagnostics privately; no startup was attempted.'
fi
# Compose includes dependency rows in any order. Subtract each occurrence once:
# bootstrap and mcp-server deliberately use the same image.
service_image() {
  awk '
    NR == FNR { dependencies[$0]++; next }
    dependencies[$0] > 0 { dependencies[$0]--; next }
    { image = $0; count++ }
    END {
      for (name in dependencies) if (dependencies[name] != 0) exit 1
      if (count != 1 || image == "") exit 1
      print image
    }
  ' <(printf '%s\n' "$1") <(printf '%s\n' "$2")
}
if ! image="$(service_image "$zap_images" "$images")" ||
   ! bootstrap_image="$(service_image "$postgres_image" "$bootstrap_images")" ||
   ! zap_image="$(service_image "$bootstrap_images" "$zap_images")" ||
   [[ "$bootstrap_image" != "$image" || "${image#ghcr.io/}" != "$SCANNER_RELEASE_IMAGE" ||
      "${zap_image#ghcr.io/}" == dtkmn/mcp-zap-server:* ||
      ! "$postgres_image" =~ ^(docker\.io/)?(library/)?postgres:16-alpine@sha256:[0-9a-f]{64}$ ]]; then
  block IMAGE_MISMATCH 'Compose must resolve the same supported release for bootstrap and MCP, with distinct ZAP and PostgreSQL dependencies. Preserve the installation and review the selected images.'
fi
# A user can change IMAGE_TAG while a container from an older release still
# exists. Include stopped containers, which bootstrap could otherwise recreate.
endpoint="$(docker context inspect --format '{{.Endpoints.docker.Host}}' 2>/dev/null)" ||
  block CHECK_FAILED 'Docker context inspection failed. Check the selected local engine.'
if [[ -n "${DOCKER_HOST:-}" && -z "${DOCKER_CONTEXT:-}" ]]; then endpoint="$DOCKER_HOST"; fi
[[ "$endpoint" == unix://* && "$endpoint" != *$'\n'* ]] ||
  block REMOTE_DOCKER_UNSUPPORTED 'Select the intended local Unix-socket Docker engine before checking this installation.'
scanner_id="$(docker ps -a --no-trunc --filter "label=com.docker.compose.project.working_dir=$DIRECTORY" \
  --filter 'label=com.docker.compose.service=mcp-server' --format '{{.ID}}' 2>/dev/null)" ||
  block CHECK_FAILED 'Could not inspect existing scanner containers. Check the selected local engine.'
# Compose identifies installations by project name. A different directory can
# select that same name even when its existing scanner has been stopped.
project_id="$("${compose[@]}" ps --all --quiet mcp-server 2>/dev/null)" ||
  block CHECK_FAILED 'Could not inspect the scanner in the selected Compose project.'
[[ "$project_id" == "$scanner_id" ]] ||
  block OWNERSHIP_CONFLICT 'The Compose project and selected directory identify different scanner containers. Review their ownership before setup.'
if [[ -n "$scanner_id" ]]; then
  [[ "$scanner_id" =~ ^[a-f0-9]{64}$ ]] ||
    block OWNERSHIP_CONFLICT 'The selected directory has multiple or unidentifiable scanner containers. Review their ownership.'
  installed_image="$(docker inspect --type container --format '{{.Config.Image}}' "$scanner_id" 2>/dev/null)" ||
    block CHECK_FAILED 'The selected scanner container could not be inspected.'
  # Bootstrap may have used GHCR for this start while Compose still defaults to Hub.
  [[ "$installed_image" == "$image" || "$installed_image" == "ghcr.io/$SCANNER_RELEASE_IMAGE" ]] ||
    block IMAGE_MISMATCH 'The existing scanner container uses another image. Preserve it and follow the scanner upgrade guide.'
fi
if [[ "$cache_miss" == true ]]; then
  pin_tmp="$(mktemp "$cache_dir/.commit.XXXXXXXX")" || cache_error
  trap 'rm -f -- "$pin_tmp"' EXIT
  printf '%s\n' "$release_commit" > "$pin_tmp" || cache_error
  # Install without replacing a pin published by another concurrent check.
  if ! ln "$pin_tmp" "$pin_file" 2>/dev/null; then
    read_pin
    [[ "$release_commit" == "$head" ]] || block RELEASE_MISMATCH 'The cached release commit differs from this checkout.'
  fi
fi
printf 'COMPATIBLE: scanner checkout and image match %s. No installation state was changed.\n' "$SCANNER_RELEASE_TAG"
