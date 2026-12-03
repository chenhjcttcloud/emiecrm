#!/bin/sh
set -eu
fixture_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
mkdir -p "$fixture_dir/artifacts"
compose() { docker compose --env-file /dev/null -p emiecrm-tax-http-e2e -f "$fixture_dir/compose.yaml" "$@"; }
cleanup() { if [ "${TAX_E2E_KEEP:-0}" != 1 ]; then compose down --remove-orphans; fi; }
trap cleanup EXIT INT TERM
compose build domestic-crm overseas-crm feishu-fixture
compose up -d --wait domestic-crm overseas-crm ui-proxy
compose run --rm runner
