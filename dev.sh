#!/bin/bash
# Build the local checkout with the development Compose override.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Reuse the installer's identity checks without pulling or starting a release.
source "$REPO_ROOT/bin/bootstrap-local.sh"
settings_file=""
if [[ ! -f "$ENV_FILE" || -L "$ENV_FILE" ]]; then
  echo "Restore the original private .env or run ./bin/bootstrap-local.sh for a fresh setup." >&2
  exit 1
fi
check_identity_overrides
read_storage_settings || { echo "Cannot verify storage settings. Check .env." >&2; exit 1; }
validate_upgrade
check_storage "$REPO_ROOT/docker-compose.yml,$REPO_ROOT/docker-compose.dev.yml"

echo "Building and starting the local development stack."

compose -f "$REPO_ROOT/docker-compose.dev.yml" up -d --build --wait --wait-timeout 300
"$REPO_ROOT/bin/self-serve-doctor.sh" --env-file "$REPO_ROOT/.env"

echo "Local development stack is ready."
