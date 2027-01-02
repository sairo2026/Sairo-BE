#!/usr/bin/env bash
# Fixed deploy script installed on EC2 at /opt/sairo/deploy.sh
# Invoked via SSM Run Command with a single argument: the ECR image tag (commit SHA).
# Do not add `set -x` - secrets pass through shell variables in this script.
set -euo pipefail

for command in aws jq docker curl; do
  command -v "${command}" >/dev/null 2>&1 || {
    echo "[deploy] required command not found: ${command}" >&2
    exit 1
  }
done

IMAGE_TAG="${1:?Usage: deploy.sh <IMAGE_TAG>}"

if [[ ! "${IMAGE_TAG}" =~ ^[0-9a-f]{40}$ ]]; then
  echo "[deploy] IMAGE_TAG must be a 40-character lowercase Git commit SHA" >&2
  exit 1
fi

AWS_REGION="ap-northeast-2"
ECR_REGISTRY="632154834220.dkr.ecr.ap-northeast-2.amazonaws.com"
ECR_REPOSITORY_URI="${ECR_REGISTRY}/sairo-be"
COMPOSE_DIR="${SAIRO_DEPLOY_DIR:-/opt/sairo}"
COMPOSE_FILE="${COMPOSE_DIR}/docker-compose.prod.yml"
ENV_DIR="${COMPOSE_DIR}/env"
PUBLIC_ADDRESS_DIR="${COMPOSE_DIR}/public-address"
ENV_FILE="${ENV_DIR}/app.env"
MIGRATE_ENV_FILE="${ENV_DIR}/migrate.env"
LAST_GOOD_FILE="${COMPOSE_DIR}/last-good-tag"
VERIFIED_GOOD_FILE="${COMPOSE_DIR}/last-good-verified"
EARLIER_PAIR_FILE="${COMPOSE_DIR}/earlier-good-pair"
API_DISABLED_FILE="${COMPOSE_DIR}/api-deploy-disabled"
RUNTIME_SCHEMA_FLOOR_FILE="${COMPOSE_DIR}/minimum-runtime-schema"
PENDING_SPLIT_SCHEMA_FILE="${COMPOSE_DIR}/pending-split-schema"
TERMS_NOTICE_GUARD_FROM=93

# Purchase consent rule guard. The purchase terms 1.1 revision is in force from
# 2026-12-01 00:00 KST (migration V40). Images built before the reconsent-aware
# consent check compare the consent version with the in-force version exactly,
# so against that schema they treat every 1.0 purchase consent as invalid and
# skip renewal charges. Images that carry CONSENT_RULE_LABEL have the newer
# check. Once the revision is in force, or once a labelled image has been
# deployed healthy (CONSENT_RULE_MARKER), an image without the label is refused
# both as a deploy target and as an automatic rollback target.
# ALLOW_PRE_CONSENT_RULE_IMAGE=true overrides the refusal for an emergency.
# The SSM document refuses to install a deploy script that lacks the
# CONSENT_RULE_LABEL line below and the consent_rule_allows check of IMAGE_TAG,
# so re-running an old Deploy workflow cannot replace this guard. Keep both
# lines verbatim or update deploy/ssm-document.yml together.
CONSENT_RULE_LABEL="agency.sairo.purchase-consent-rule"
CONSENT_RULE_VALUE="reconsent-aware"
CONSENT_RULE_MARKER="${COMPOSE_DIR}/consent-rule-required"
LAUNCH_GATE_LABEL="agency.sairo.launch-access-gate"
LAUNCH_GATE_VALUE="v1"
DB_SPLIT_LABEL="agency.sairo.db-runtime-split"
DB_SPLIT_VALUE="v1"
# 2026-12-01 00:00 KST. Must equal the terms 1.1 effective time that migration
# V40 sets; change both together.
CONSENT_RULE_IN_FORCE_EPOCH=1796050800
DEPLOY_NOW_EPOCH="${SAIRO_DEPLOY_NOW_EPOCH:-$(date -u +%s)}"
ALLOW_PRE_CONSENT_RULE_IMAGE="${ALLOW_PRE_CONSENT_RULE_IMAGE:-false}"
if [[ ! "${DEPLOY_NOW_EPOCH}" =~ ^[0-9]+$ ]]; then
  echo "[deploy] SAIRO_DEPLOY_NOW_EPOCH must be a non-negative integer" >&2
  exit 1
fi

CHANGE_WINDOW_RULE="kst-0000-0700"
CHANGE_WINDOW_CLOCK_URL="https://sts.${AWS_REGION}.amazonaws.com/"
change_window_now() {
  local header remote current skew
  if ! header="$(curl -sSI --max-time 5 "${CHANGE_WINDOW_CLOCK_URL}" 2>/dev/null)"; then
    [ -z "${header}" ] && return 2
    return 1
  fi
  header="$(tr -d '\r' <<<"${header}" | sed -n 's/^[Dd][Aa][Tt][Ee]: *//p')"
  [[ -n "${header}" ]] || return 1
  remote="$(date -u -d "${header}" +%s 2>/dev/null)" || return 1
  current="$(date -u +%s)" || return 1
  [[ "${remote}" =~ ^[0-9]+$ && "${current}" =~ ^[0-9]+$ ]] || return 1
  skew=$((remote - current))
  [ "${skew#-}" -le 60 ] || return 1
  printf '%s %s\n' "${remote}" "${current}"
}

PROC_DIR="${SAIRO_PROC_DIR:-/proc}"
CLOCK_AHEAD_SECONDS=0
CONFIRMED_CLOCK=0
CONFIRMED_AT=""
host_uptime() {
  local up
  read -r up _ <"${PROC_DIR}/uptime" && [[ "${up%%.*}" =~ ^[0-9]+$ ]] && echo "${up%%.*}"
} 2>/dev/null

require_change_window() {
  local need="$1" step="$2" purpose="${3:-change}" clocks now left up status=0
  clocks="$(change_window_now)" || status=$?
  if [ "${status}" -eq 0 ]; then
    CLOCK_AHEAD_SECONDS=$((${clocks% *} > ${clocks#* } ? ${clocks% *} - ${clocks#* } : 0))
    CONFIRMED_CLOCK=$((${clocks#* } + CLOCK_AHEAD_SECONDS))
    CONFIRMED_AT="$(host_uptime)" || CONFIRMED_AT=""
  elif [ "${status}" -eq 2 ] && [ "${purpose}" = "return" ] && [ -n "${CONFIRMED_AT}" ] \
    && up="$(host_uptime)" && [ "${up}" -ge "${CONFIRMED_AT}" ]; then
    clocks=$((CONFIRMED_CLOCK + up - CONFIRMED_AT + 1))
    echo "[deploy] the clock service does not answer, ${step} uses the time confirmed $((up - CONFIRMED_AT))s ago" >&2
  else
    [ "${status}" -eq 2 ] || CONFIRMED_AT=""
    echo "[deploy] refusing ${step}: the production change window clock is unavailable or disagrees" >&2
    return 1
  fi
  for now in ${clocks}; do
    # This release expires at 07:00 KST on January 11, independently of the daily window.
    if [ "${now}" -ge 1799618400 ]; then
      echo "[deploy] refusing ${step}: release authorization expired" >&2
      return 1
    fi
    left=$((25200 - (now + 32400) % 86400))
    if [ "${left}" -le 0 ]; then
      echo "[deploy] refusing ${step}: production changes are allowed only from 00:00 to 07:00 KST (${CHANGE_WINDOW_RULE})" >&2
      return 1
    fi
    if [ "${left}" -lt "${need}" ]; then
      echo "[deploy] refusing ${step}: ${left}s left in the production change window, ${need}s needed" >&2
      return 1
    fi
  done
}

if ! require_change_window 3600 "deployment start"; then
  exit 1
fi

# Zero-downtime layout. The api runs in one of two compose slots with the same
# image: `api` on host port 8080 and `api-alt` on 8081. nginx reaches the live
# slot through the `sairo_api` upstream defined in NGINX_UPSTREAM_CONF; the
# upstream also lists a backup answering 503 with a JSON body and Retry-After,
# so even a gap with no live slot is a clean, retryable 503 instead of a 502.
#
# Blue/green (start the idle slot, switch nginx, stop the old slot) runs two
# JVMs at once for about a minute, so it is used only when the host has enough
# available memory. Both versions then run against the same database for that
# time, which requires every migration to be backward compatible (expand
# first, contract in a later release): the old version must keep working
# against the schema the new version's migration produced. The migration step
# still runs before anything is switched. Otherwise the live slot is recreated
# in place, as before, with the backup 503 covering the gap.
SLOT_PRIMARY_SERVICE="api"
SLOT_PRIMARY_PORT=8080
SLOT_ALT_SERVICE="api-alt"
SLOT_ALT_PORT=8081
MAINTENANCE_PORT=8099
NGINX_DIR="${SAIRO_NGINX_DIR:-/etc/nginx}"
NGINX_UPSTREAM_CONF="${NGINX_DIR}/conf.d/sairo-api-upstream.conf"
NGINX_BACKUP_ROOT="${COMPOSE_DIR}/nginx-backup"
NGINX_LAST_GOOD_DIR="${COMPOSE_DIR}/nginx-last-good"
ZERO_DOWNTIME_DISABLED_FILE="${COMPOSE_DIR}/zero-downtime-disabled"
MEMINFO_FILE="${SAIRO_MEMINFO_FILE:-/proc/meminfo}"
DEPLOY_MODE="${DEPLOY_MODE:-auto}"
OVERLAP_MIN_AVAILABLE_MB="${OVERLAP_MIN_AVAILABLE_MB:-900}"
DRAIN_SECONDS="${DRAIN_SECONDS:-5}"
DRAIN_MAX_SECONDS="${DRAIN_MAX_SECONDS:-120}"
WORK_DRAIN_SECONDS="${WORK_DRAIN_SECONDS:-390}"
BILLING_CYCLE_WAIT_SECONDS="${BILLING_CYCLE_WAIT_SECONDS:-60}"
REQUEST_SETTLE_SECONDS=70
OPEN_TRANSACTION_SECONDS=3
NGINX_RELOAD_SECONDS=35
NGINX_CHANGE_SECONDS=210
STOP_COMMAND_SECONDS="${STOP_COMMAND_SECONDS:-160}"
START_COMMAND_SECONDS="${START_COMMAND_SECONDS:-300}"
STOP_CONFIRM_SECONDS=180
MIGRATION_LIMIT_SECONDS=1200
WAIT_QUERY_LIMIT_SECONDS=30
PAYMENT_SWITCH_WAIT_SECONDS=60
CONNECTION_WAIT_SECONDS=30
EXPORT_WAIT_SECONDS=60
OLD_WORKER_MAX_SECONDS=240
OPERATOR_START_CONNECTIONS=4
MEMBER_START_CONNECTIONS=7
OPERATOR_PAIR_CONNECTIONS=20
MEMBER_PAIR_CONNECTIONS=30
IDLE_WORK="imports:0;locks:0;charges:0"
NGINX_UNCERTAIN=false
NGINX_REVISION=0
if [[ "${DEPLOY_MODE}" != "auto" && "${DEPLOY_MODE}" != "in-place" ]]; then
  echo "[deploy] DEPLOY_MODE must be auto or in-place" >&2
  exit 1
fi
if [[ ! "${OVERLAP_MIN_AVAILABLE_MB}" =~ ^[0-9]+$ || ! "${DRAIN_SECONDS}" =~ ^[0-9]+$ \
  || ! "${DRAIN_MAX_SECONDS}" =~ ^[0-9]+$ || ! "${WORK_DRAIN_SECONDS}" =~ ^[0-9]+$ \
  || ! "${BILLING_CYCLE_WAIT_SECONDS}" =~ ^[0-9]+$ ]]; then
  echo "[deploy] OVERLAP_MIN_AVAILABLE_MB, DRAIN_SECONDS, DRAIN_MAX_SECONDS, WORK_DRAIN_SECONDS and BILLING_CYCLE_WAIT_SECONDS must be non-negative integers" >&2
  exit 1
fi

OPS_SERVICE="api-ops"
OPS_PORT=8082
OPS_ALT_SERVICE="api-ops-alt"
OPS_ALT_PORT=8083
OPS_ROUTE_PORT="${OPS_PORT}"
NGINX_ROUTE_CONF="${NGINX_DIR}/conf.d/sairo-api-route.conf"
OPS_ENV_FILE="${ENV_DIR}/ops.env"
LEGACY_ENV_FILE="${ENV_DIR}/legacy.env"
SPLIT_OVERLAP_MIN_AVAILABLE_MB="${SPLIT_OVERLAP_MIN_AVAILABLE_MB:-1700}"
OPS_OVERLAP_MIN_AVAILABLE_MB="${OPS_OVERLAP_MIN_AVAILABLE_MB:-900}"
MEMBER_HEAP_MB="${MEMBER_HEAP_MB:-1024}"
OPERATOR_HEAP_MB="${OPERATOR_HEAP_MB:-384}"
DB_CHECK_IMAGE="postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17441e191f3b72252193"
if [[ ! "${SPLIT_OVERLAP_MIN_AVAILABLE_MB}" =~ ^[0-9]+$ ]] || [[ ! "${OPS_OVERLAP_MIN_AVAILABLE_MB}" =~ ^[0-9]+$ ]] \
  || [[ ! "${MEMBER_HEAP_MB}" =~ ^[0-9]+$ ]] || [ "${MEMBER_HEAP_MB}" -lt 256 ] || [ "${MEMBER_HEAP_MB}" -gt 1536 ] \
  || [[ ! "${OPERATOR_HEAP_MB}" =~ ^[0-9]+$ ]] || [ "${OPERATOR_HEAP_MB}" -lt 192 ] || [ "${OPERATOR_HEAP_MB}" -gt 640 ]; then
  echo "[deploy] SPLIT_OVERLAP_MIN_AVAILABLE_MB and OPS_OVERLAP_MIN_AVAILABLE_MB must be non-negative integers, MEMBER_HEAP_MB 256-1536 and OPERATOR_HEAP_MB 192-640" >&2
  exit 1
fi

mkdir -p "${ENV_DIR}"
deploy_lock="${COMPOSE_DIR}/.sairo-deploy.lock"
# The SSM installer owns descriptor 9 before replacing the shared deployment files.
if ! [[ "/proc/$$/fd/9" -ef "${deploy_lock}" ]]; then
  exec 9>"${deploy_lock}"
fi
if ! flock -n 9; then
  echo "[deploy] another deployment is already running" >&2
  exit 1
fi
chmod 700 "${ENV_DIR}"
if [[ -L "${PUBLIC_ADDRESS_DIR}" ]]; then
  echo "[deploy] public address catalog directory must not be a symbolic link" >&2
  exit 1
fi
if [[ ! -d "${PUBLIC_ADDRESS_DIR}" ]]; then
  mkdir -m 0755 "${PUBLIC_ADDRESS_DIR}"
fi

MIN_FREE_DISK_MB="${MIN_FREE_DISK_MB:-3072}"
if [[ ! "${MIN_FREE_DISK_MB}" =~ ^[0-9]+$ ]]; then
  echo "[deploy] MIN_FREE_DISK_MB must be a non-negative integer" >&2
  exit 1
fi

# Removes sairo-be images that are neither in the keep list nor referenced by
# any container. Never forces removal (no -f), so docker itself also refuses to
# delete an image a container still uses. Every failure is tolerated: pruning
# must never change the outcome of a deploy or touch a running container.
prune_old_images() {
  local keep=" $* "
  local in_use tag
  in_use=$(timeout -k 5 30 docker ps -a --format '{{.Image}}' 2>/dev/null || true)
  while IFS= read -r tag; do
    [[ "${tag}" =~ ^[0-9a-f]{40}$ ]] || continue
    [[ "${keep}" == *" ${tag} "* ]] && continue
    if grep -qxF "${ECR_REPOSITORY_URI}:${tag}" <<<"${in_use}"; then
      continue
    fi
    echo "[deploy] removing old image ${tag}"
    timeout -k 5 120 docker rmi "${ECR_REPOSITORY_URI}:${tag}" >/dev/null 2>&1 \
      || echo "[deploy] could not remove image ${tag}, skipping" >&2
  done < <(timeout -k 5 30 docker image ls "${ECR_REPOSITORY_URI}" --format '{{.Tag}}' 2>/dev/null || true)
  timeout -k 5 120 docker image prune -f >/dev/null 2>&1 || true
  return 0
}

free_disk_mb() {
  local root
  root=$(docker info --format '{{.DockerRootDir}}' 2>/dev/null || true)
  if [ -z "${root}" ] || [ ! -d "${root}" ]; then
    root="${COMPOSE_DIR}"
  fi
  df -Pk "${root}" 2>/dev/null | awk 'NR==2 {print int($4 / 1024)}'
}

ensure_free_disk() {
  local free kept_tag=""
  free=$(free_disk_mb || true)
  if [[ ! "${free}" =~ ^[0-9]+$ ]]; then
    echo "[deploy] could not determine free disk space, continuing" >&2
    return 0
  fi
  if [ "${free}" -ge "${MIN_FREE_DISK_MB}" ]; then
    return 0
  fi
  echo "[deploy] free disk ${free}MB is below ${MIN_FREE_DISK_MB}MB, pruning old images"
  if [ -f "${LAST_GOOD_FILE}" ]; then
    kept_tag=$(cat "${LAST_GOOD_FILE}")
  fi
  prune_old_images "${kept_tag}" "${IMAGE_TAG}"
  free=$(free_disk_mb || true)
  if [[ "${free}" =~ ^[0-9]+$ ]] && [ "${free}" -lt "${MIN_FREE_DISK_MB}" ]; then
    echo "[deploy] free disk ${free}MB is still below ${MIN_FREE_DISK_MB}MB, aborting before any change" >&2
    exit 1
  fi
}

for state_file in "${LAST_GOOD_FILE}" "${VERIFIED_GOOD_FILE}" "${RUNTIME_SCHEMA_FLOOR_FILE}"; do
  [ -e "${state_file}" ] || continue
  if ! state_line="$(cat "${state_file}" && echo .)" || ! [[ "${state_line}" =~ ^[A-Za-z0-9._-]+$'\n.'$ ]]; then
    echo "[deploy] ${state_file} could not be read, current containers untouched" >&2
    exit 1
  fi
done

ensure_free_disk

echo "[deploy] logging in to ECR"
aws ecr get-login-password --region "${AWS_REGION}" \
  | docker login --username AWS --password-stdin "${ECR_REGISTRY}"

KAKAO_REDIRECT_URI_PROD="https://app.sairo.agency/api/auth/kakao/callback"
KAKAO_STEP_UP_REDIRECT_URI="https://app.sairo.agency/api/auth/step-up/kakao/callback"
KAKAO_LINK_REDIRECT_URI="https://app.sairo.agency/settings/login-methods/kakao-callback"
KAKAO_OPERATOR_REDIRECT_URI="https://app.sairo.agency/api/ops/auth/kakao/callback"
KAKAO_OPERATOR_INVITATION_REDIRECT_URI="https://app.sairo.agency/api/ops/auth/invitations/kakao/callback"
SAIRO_MAIL_DOMAIN="sairo.agency"
SAIRO_MAIL_FROM="noreply@${SAIRO_MAIL_DOMAIN}"
SAIRO_STORAGE_BUCKET="sairo-prod-objects-$(aws sts get-caller-identity --query Account --output text)-${AWS_REGION}"

# Base URL of the frontend that publishes the versioned terms sources the daily
# terms hash check reads. Without it the check is skipped as NOT_CONFIGURED.
# Precedence: the calling environment, then a value already in app.env (a
# manual setting survives the rewrite below), then the production frontend.
if [[ -z "${SAIRO_TERMS_SOURCE_BASE_URL:-}" && -f "${ENV_FILE}" ]]; then
  SAIRO_TERMS_SOURCE_BASE_URL=$(sed -n 's/^SAIRO_TERMS_SOURCE_BASE_URL=//p' "${ENV_FILE}" | tail -n 1)
fi
SAIRO_TERMS_SOURCE_BASE_URL="${SAIRO_TERMS_SOURCE_BASE_URL:-https://app.sairo.agency}"
if [[ ! "${SAIRO_TERMS_SOURCE_BASE_URL}" =~ ^https://[A-Za-z0-9.-]+(:[0-9]+)?(/[A-Za-z0-9._~/-]*)?$ ]]; then
  echo "[deploy] SAIRO_TERMS_SOURCE_BASE_URL must be an https URL without query or fragment" >&2
  exit 1
fi

echo "[deploy] fetching secrets from Secrets Manager"
APP_SECRET_JSON=$(aws secretsmanager get-secret-value --region "${AWS_REGION}" \
  --secret-id sairo/db/app --query SecretString --output text)
MIGRATOR_SECRET_JSON=$(aws secretsmanager get-secret-value --region "${AWS_REGION}" \
  --secret-id sairo/db/migrator --query SecretString --output text)
APP_SECRETS_JSON=$(aws secretsmanager get-secret-value --region "${AWS_REGION}" \
  --secret-id sairo/be/app-secrets --query SecretString --output text)

validate_secret_shape() {
  local json="$1"
  local label="$2"
  jq -e '
    (.host | type == "string" and length > 0) and
    (
      .port |
      (type == "number" and . > 0) or
      (type == "string" and test("^[0-9]+$"))
    ) and
    (.dbname | type == "string" and length > 0) and
    (.username | type == "string" and length > 0) and
    (.password | type == "string" and length > 0)
  ' >/dev/null <<<"${json}" || {
    echo "[deploy] invalid ${label} secret structure" >&2
    exit 1
  }
}

validate_secret_shape "${APP_SECRET_JSON}" "app"
validate_secret_shape "${MIGRATOR_SECRET_JSON}" "migrator"

validate_app_secrets_shape() {
  local json="$1"
  jq -e '
    (.restApiKey | type == "string" and length > 0) and
    (.clientSecret | type == "string" and length > 0) and
    (.hmacSecret | type == "string" and length > 0) and
    (.adminKey | type == "string" and length > 0) and
    (.appId | (type == "string" and length > 0) or (type == "number" and . > 0)) and
    (.authTicketSecret | type == "string" and length > 0) and
    (.authRateLimitHmacSecret | type == "string" and length > 0) and
    (.authKakaoKeyHmacSecret | type == "string" and length > 0) and
    (.authUnsubscribeSecret | type == "string" and length > 0) and
    (.authKakaoKeyEncryptionSecret | type == "string" and length > 0) and
    (.billingKeyEncryptionSecret | type == "string" and length > 0)
  ' >/dev/null <<<"${json}" || {
    echo "[deploy] invalid sairo/be/app-secrets structure" >&2
    exit 1
  }
}

validate_app_secrets_shape "${APP_SECRETS_JSON}"

for key in host port dbname; do
  app_value=$(jq -r --arg key "${key}" '.[$key]' <<<"${APP_SECRET_JSON}")
  migrator_value=$(jq -r --arg key "${key}" '.[$key]' <<<"${MIGRATOR_SECRET_JSON}")

  if [[ "${app_value}" != "${migrator_value}" ]]; then
    echo "[deploy] app and migrator secrets reference different ${key} values" >&2
    exit 1
  fi
done

DB_HOST=$(jq -r .host <<<"${APP_SECRET_JSON}")
DB_PORT=$(jq -r .port <<<"${APP_SECRET_JSON}")
DB_NAME=$(jq -r .dbname <<<"${APP_SECRET_JSON}")
DB_APP_USERNAME=$(jq -r .username <<<"${APP_SECRET_JSON}")
DB_APP_PASSWORD=$(jq -r .password <<<"${APP_SECRET_JSON}")
DB_MIGRATOR_USERNAME=$(jq -r .username <<<"${MIGRATOR_SECRET_JSON}")
DB_MIGRATOR_PASSWORD=$(jq -r .password <<<"${MIGRATOR_SECRET_JSON}")

KAKAO_REST_API_KEY=$(jq -r .restApiKey <<<"${APP_SECRETS_JSON}")
KAKAO_CLIENT_SECRET=$(jq -r .clientSecret <<<"${APP_SECRETS_JSON}")
KAKAO_ADMIN_KEY=$(jq -r .adminKey <<<"${APP_SECRETS_JSON}")
KAKAO_APP_ID=$(jq -r .appId <<<"${APP_SECRETS_JSON}")
PUBLIC_LINK_HMAC_SECRET=$(jq -r .hmacSecret <<<"${APP_SECRETS_JSON}")
AUTH_TICKET_SECRET=$(jq -r .authTicketSecret <<<"${APP_SECRETS_JSON}")
AUTH_RATE_LIMIT_HMAC_SECRET=$(jq -r .authRateLimitHmacSecret <<<"${APP_SECRETS_JSON}")
AUTH_KAKAO_KEY_HMAC_SECRET=$(jq -r .authKakaoKeyHmacSecret <<<"${APP_SECRETS_JSON}")
GUEST_CONSENT_SUBJECT_HMAC_SECRET=$(jq -r '.guestConsentSubjectHmacSecret // ""' <<<"${APP_SECRETS_JSON}")
AUTH_UNSUBSCRIBE_SECRET=$(jq -r .authUnsubscribeSecret <<<"${APP_SECRETS_JSON}")
AUTH_KAKAO_KEY_ENCRYPTION_SECRET=$(jq -r .authKakaoKeyEncryptionSecret <<<"${APP_SECRETS_JSON}")
BILLING_KEY_ENCRYPTION_SECRET=$(jq -r .billingKeyEncryptionSecret <<<"${APP_SECRETS_JSON}")
if ! jq -e 'has("mailProvider")' <<<"${APP_SECRETS_JSON}" >/dev/null; then
  echo "[deploy] mailProvider is required in the app secret (ses or resend)" >&2
  exit 1
fi
SAIRO_MAIL_PROVIDER=$(jq -r '.mailProvider | tostring' <<<"${APP_SECRETS_JSON}")
SAIRO_MAIL_SES_CONFIGURATION_SET=$(jq -r '.mailSesConfigurationSet // "sairo-transactional" | tostring' <<<"${APP_SECRETS_JSON}")
SAIRO_MAIL_FEEDBACK_ENABLED=$(jq -er 'if has("mailFeedbackEnabled") then
  (.mailFeedbackEnabled | if type == "boolean" then tostring else error("mailFeedbackEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
SAIRO_MAIL_FEEDBACK_QUEUE_URL=$(jq -r '.mailFeedbackQueueUrl // ""' <<<"${APP_SECRETS_JSON}")
SAIRO_MAIL_FEEDBACK_TOPIC_ARN=$(jq -r '.mailFeedbackTopicArn // ""' <<<"${APP_SECRETS_JSON}")
SAIRO_MAIL_APPLICATION_FEEDBACK_ENABLED=$(jq -er 'if has("mailApplicationFeedbackEnabled") then
  (.mailApplicationFeedbackEnabled | if type == "boolean" then tostring else error("mailApplicationFeedbackEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
SAIRO_PRIVACY_GUEST_FOLLOWUP_ENABLED=$(jq -er 'if has("privacyGuestFollowupEnabled") then
  (.privacyGuestFollowupEnabled | if type == "boolean" then tostring else error("privacyGuestFollowupEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
PUBLIC_ADDRESS_ENABLED=$(jq -er 'if has("publicAddressCatalogEnabled") then
  (.publicAddressCatalogEnabled | if type == "boolean" then tostring else error("publicAddressCatalogEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
SAIRO_PUBLIC_LINK_FRAGMENT_URL_ENABLED=$(jq -er 'if has("publicLinkFragmentUrlEnabled") then
  (.publicLinkFragmentUrlEnabled | if type == "boolean" then tostring else error("publicLinkFragmentUrlEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
SAIRO_LEGAL_TOS_12_NOTICE_ENABLED=$(jq -er 'if has("tos12NoticeEnabled") then
  (.tos12NoticeEnabled | if type == "boolean" then tostring else error("tos12NoticeEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
SAIRO_LEGAL_TOS_12_PUBLICATION_ENABLED=$(jq -er 'if has("tos12PublicationEnabled") then
  (.tos12PublicationEnabled | if type == "boolean" then tostring else error("tos12PublicationEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
if [[ "${SAIRO_LEGAL_TOS_12_PUBLICATION_ENABLED}" == "true" && "${SAIRO_LEGAL_TOS_12_NOTICE_ENABLED}" != "true" ]]; then
  echo "[deploy] terms 1.2 publication requires the approved notice stage" >&2
  exit 1
fi
SAIRO_PROPERTY_ADDRESS_CATALOG_PATH=""
if [[ "${PUBLIC_ADDRESS_ENABLED}" == "true" ]]; then
  public_address_file="${PUBLIC_ADDRESS_DIR}/catalog.sqlite"
  public_address_sha=$(jq -r '.publicAddressCatalogSha256 // ""' <<<"${APP_SECRETS_JSON}")
  if [[ ! "${public_address_sha}" =~ ^[0-9a-f]{64}$ || ! -r "${public_address_file}" || ! -f "${public_address_file}" || -L "${public_address_file}" ]]; then
    echo "[deploy] public address search requires a verified local catalog and SHA-256" >&2
    exit 1
  fi
  actual_public_address_sha=$(sha256sum -- "${public_address_file}")
  if [[ "${actual_public_address_sha%% *}" != "${public_address_sha}" ]]; then
    echo "[deploy] public address catalog fingerprint differs from the approved file" >&2
    exit 1
  fi
  SAIRO_PROPERTY_ADDRESS_CATALOG_PATH="/var/sairo/public-address/catalog.sqlite"
fi
SAIRO_PROPERTY_BUILDING_LOOKUP_ENABLED=$(jq -er 'if has("buildingLookupEnabled") then
  (.buildingLookupEnabled | if type == "boolean" then tostring else error("buildingLookupEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
SAIRO_PROPERTY_BUILDING_LOOKUP_BUILDING_HUB_API_KEY=""
SAIRO_PROPERTY_BUILDING_LOOKUP_JUSO_SEARCH_API_KEY=""
if [[ "${SAIRO_PROPERTY_BUILDING_LOOKUP_ENABLED}" == "true" ]]; then
  SAIRO_PROPERTY_BUILDING_LOOKUP_BUILDING_HUB_API_KEY=$(jq -r '.buildingHubApiKey // "" | tostring' <<<"${APP_SECRETS_JSON}")
  SAIRO_PROPERTY_BUILDING_LOOKUP_JUSO_SEARCH_API_KEY=$(jq -r '.jusoSearchApiKey // "" | tostring' <<<"${APP_SECRETS_JSON}")
  if [[ -z "${SAIRO_PROPERTY_BUILDING_LOOKUP_BUILDING_HUB_API_KEY}" || -z "${SAIRO_PROPERTY_BUILDING_LOOKUP_JUSO_SEARCH_API_KEY}" ]]; then
    echo "[deploy] building lookup requires both approved API keys" >&2
    exit 1
  fi
  if [[ ! "${SAIRO_PROPERTY_BUILDING_LOOKUP_BUILDING_HUB_API_KEY}" =~ ^[A-Za-z0-9%+/=_.~-]{16,255}$ ]]; then
    echo "[deploy] buildingHubApiKey has an unsupported format" >&2
    exit 1
  fi
  if [[ ! "${SAIRO_PROPERTY_BUILDING_LOOKUP_JUSO_SEARCH_API_KEY}" =~ ^[A-Za-z0-9%+/=_.~-]{16,255}$ ]]; then
    echo "[deploy] jusoSearchApiKey has an unsupported format" >&2
    exit 1
  fi
fi
SAIRO_SUPPORT_ENTERPRISE_QUOTE_ACCEPTANCE_ENABLED=$(jq -er 'if has("enterpriseQuoteAcceptanceEnabled") then
  (.enterpriseQuoteAcceptanceEnabled | if type == "boolean" then tostring else error("enterpriseQuoteAcceptanceEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
SAIRO_SUPPORT_ENTERPRISE_LEAD_INTAKE_ENABLED=$(jq -er 'if has("enterpriseLeadIntakeEnabled") then
  (.enterpriseLeadIntakeEnabled | if type == "boolean" then tostring else error("enterpriseLeadIntakeEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
SAIRO_WARMUP_ENABLED=$(jq -er 'if has("startupWarmupEnabled") then
  (.startupWarmupEnabled | if type == "boolean" then tostring else error("startupWarmupEnabled must be a boolean") end)
  else "true" end' <<<"${APP_SECRETS_JSON}")
SAIRO_VISIT_DEFERRED_CUSTOMER_ENABLED=$(jq -er 'if has("visitDeferredCustomerEnabled") then
  (.visitDeferredCustomerEnabled | if type == "boolean" then tostring else error("visitDeferredCustomerEnabled must be a boolean") end)
  else "false" end' <<<"${APP_SECRETS_JSON}")
SAIRO_SMS_PROVIDER=$(jq -r '.smsProvider // "none"' <<<"${APP_SECRETS_JSON}")
if [[ "${SAIRO_MAIL_PROVIDER}" != "ses" && "${SAIRO_MAIL_PROVIDER}" != "resend" ]]; then
  echo "[deploy] mailProvider must be ses or resend" >&2
  exit 1
fi
RESEND_API_KEY=""
if [[ "${SAIRO_MAIL_PROVIDER}" == "resend" ]]; then
  RESEND_API_KEY=$(jq -r '.resendApiKey // ""' <<<"${APP_SECRETS_JSON}")
  if [[ -z "${RESEND_API_KEY}" ]]; then
    echo "[deploy] mailProvider resend requires resendApiKey" >&2
    exit 1
  fi
fi
if [[ ! "${SAIRO_MAIL_SES_CONFIGURATION_SET}" =~ ^[A-Za-z0-9_-]{1,64}$ ]]; then
  echo "[deploy] mailSesConfigurationSet must be 1 to 64 letters, digits, underscore or hyphen" >&2
  exit 1
fi
if [[ "${SAIRO_MAIL_FEEDBACK_ENABLED}" == "true" ]] &&
  { [[ "${SAIRO_MAIL_PROVIDER}" != "ses" ]] ||
    [[ ! "${SAIRO_MAIL_FEEDBACK_QUEUE_URL}" =~ ^https://sqs\.ap-northeast-2\.amazonaws\.com/[0-9]{12}/[A-Za-z0-9_-]{1,80}$ ]] ||
    [[ ! "${SAIRO_MAIL_FEEDBACK_TOPIC_ARN}" =~ ^arn:aws:sns:ap-northeast-2:[0-9]{12}:[A-Za-z0-9_-]{1,80}$ ]]; }; then
  echo "[deploy] SES feedback requires a Seoul queue and topic" >&2
  exit 1
fi
if [[ "${SAIRO_MAIL_FEEDBACK_ENABLED}" == "false" ]]; then
  if [[ "${SAIRO_MAIL_APPLICATION_FEEDBACK_ENABLED}" == "true" ]]; then
    echo "[deploy] application mail tracking requires the SES feedback consumer" >&2
    exit 1
  fi
  SAIRO_MAIL_FEEDBACK_QUEUE_URL=""
  SAIRO_MAIL_FEEDBACK_TOPIC_ARN=""
fi
SOLAPI_API_KEY=$(jq -r '.solapiApiKey // ""' <<<"${APP_SECRETS_JSON}")
SOLAPI_API_SECRET=$(jq -r '.solapiApiSecret // ""' <<<"${APP_SECRETS_JSON}")
SOLAPI_SENDER_NUMBER=$(jq -r '.solapiSenderNumber // ""' <<<"${APP_SECRETS_JSON}")
TOSS_SECRET_KEY=$(jq -r '.tossSecretKey // "" | tostring' <<<"${APP_SECRETS_JSON}")
TOSS_WEBHOOK_SECRET=$(jq -r '.tossWebhookSecret // "" | tostring' <<<"${APP_SECRETS_JSON}")
if [[ -n "${TOSS_SECRET_KEY}" && ! "${TOSS_SECRET_KEY}" =~ ^test_sk_[A-Za-z0-9_-]+$ ]]; then
  echo "[deploy] tossSecretKey must start with test_sk_ followed by letters, digits, underscore or hyphen. LIVE requires routing by the recorded payment environment and merchant." >&2
  exit 1
fi
if [[ "${TOSS_WEBHOOK_SECRET}" == *$'\n'* || "${TOSS_WEBHOOK_SECRET}" == *$'\r'* ]]; then
  echo "[deploy] tossWebhookSecret must be a single line" >&2
  exit 1
fi
# LIVE credentials are a separate gateway. The router picks it by the recorded payment environment
# and merchant, so a LIVE key never replaces the TEST key. Three independent gates keep real
# charging closed: the key (this block), tossLiveRoutingEnabled, and billingChargingStarted.
TOSS_LIVE_SECRET_KEY=$(jq -r '.tossLiveSecretKey // "" | tostring' <<<"${APP_SECRETS_JSON}")
TOSS_LIVE_MERCHANT_ID=$(jq -r '.tossLiveMerchantId // "" | tostring' <<<"${APP_SECRETS_JSON}")
# Public client keys are not secrets. The API returns the one that matches the routed environment so the
# browser key follows the server switch.
TOSS_CLIENT_KEY=$(jq -r '.tossClientKey // "" | tostring' <<<"${APP_SECRETS_JSON}")
TOSS_LIVE_CLIENT_KEY=$(jq -r '.tossLiveClientKey // "" | tostring' <<<"${APP_SECRETS_JSON}")
if [[ -n "${TOSS_CLIENT_KEY}" && ! "${TOSS_CLIENT_KEY}" =~ ^test_ck_[A-Za-z0-9_-]+$ ]]; then
  echo "[deploy] tossClientKey must start with test_ck_ followed by letters, digits, underscore or hyphen" >&2
  exit 1
fi
if [[ -n "${TOSS_LIVE_CLIENT_KEY}" && ! "${TOSS_LIVE_CLIENT_KEY}" =~ ^live_ck_[A-Za-z0-9_-]+$ ]]; then
  echo "[deploy] tossLiveClientKey must start with live_ck_ followed by letters, digits, underscore or hyphen" >&2
  exit 1
fi
TOSS_LIVE_ROUTING_ENABLED=$(jq -r 'if .tossLiveRoutingEnabled == null then "false" else (.tossLiveRoutingEnabled | tostring) end' <<<"${APP_SECRETS_JSON}")
if [[ -n "${TOSS_LIVE_SECRET_KEY}" && ! "${TOSS_LIVE_SECRET_KEY}" =~ ^live_sk_[A-Za-z0-9_-]+$ ]]; then
  echo "[deploy] tossLiveSecretKey must start with live_sk_ followed by letters, digits, underscore or hyphen" >&2
  exit 1
fi
if [[ -n "${TOSS_LIVE_SECRET_KEY}" && ! "${TOSS_LIVE_MERCHANT_ID}" =~ ^[A-Za-z0-9_-]+$ ]]; then
  echo "[deploy] tossLiveMerchantId is required with tossLiveSecretKey and must contain only letters, digits, underscore or hyphen" >&2
  exit 1
fi
if [[ "${TOSS_LIVE_ROUTING_ENABLED}" != "true" && "${TOSS_LIVE_ROUTING_ENABLED}" != "false" ]]; then
  echo "[deploy] tossLiveRoutingEnabled must be true or false" >&2
  exit 1
fi
if [[ "${TOSS_LIVE_ROUTING_ENABLED}" == "true" && -z "${TOSS_LIVE_SECRET_KEY}" ]]; then
  echo "[deploy] tossLiveRoutingEnabled requires tossLiveSecretKey" >&2
  exit 1
fi
if [[ "${TOSS_LIVE_ROUTING_ENABLED}" == "true" && -z "${TOSS_LIVE_CLIENT_KEY}" ]]; then
  echo "[deploy] tossLiveRoutingEnabled requires tossLiveClientKey so card registration uses the matching public key" >&2
  exit 1
fi
BILLING_BLOCKED_CARD_ISSUERS=$(jq -r '.billingBlockedCardIssuers // [] | if type == "array" then map(tostring) | join(",") else tostring end' <<<"${APP_SECRETS_JSON}")
if [[ "${BILLING_BLOCKED_CARD_ISSUERS}" == *$'\n'* || "${BILLING_BLOCKED_CARD_ISSUERS}" == *$'\r'* || ${#BILLING_BLOCKED_CARD_ISSUERS} -gt 200 ]]; then
  echo "[deploy] billingBlockedCardIssuers must be a short single line" >&2
  exit 1
fi
SECRET_HEALTH_WAIT_SECONDS=$(jq -r '.healthWaitSeconds // "" | tostring' <<<"${APP_SECRETS_JSON}")
SAIRO_BATCH_ENABLED=$(jq -r 'if .batchEnabled == null then "" else (.batchEnabled | tostring) end' <<<"${APP_SECRETS_JSON}")
if [[ -n "${SAIRO_BATCH_ENABLED}" && "${SAIRO_BATCH_ENABLED}" != "true" && "${SAIRO_BATCH_ENABLED}" != "false" ]]; then
  echo "[deploy] batchEnabled must be true or false" >&2
  exit 1
fi
SAIRO_FILE_RETENTION_DELETE_ENABLED=$(jq -r 'if .fileRetentionDeleteEnabled == null then "false" else (.fileRetentionDeleteEnabled | tostring) end' <<<"${APP_SECRETS_JSON}")
if [[ "${SAIRO_FILE_RETENTION_DELETE_ENABLED}" != "true" && "${SAIRO_FILE_RETENTION_DELETE_ENABLED}" != "false" ]]; then
  echo "[deploy] fileRetentionDeleteEnabled must be true or false" >&2
  exit 1
fi
SAIRO_LEGAL_NOTICE_ENFORCED=$(jq -r 'if .legalNoticeEnforced == null then "false" else (.legalNoticeEnforced | tostring) end' <<<"${APP_SECRETS_JSON}")
if [[ "${SAIRO_LEGAL_NOTICE_ENFORCED}" != "true" && "${SAIRO_LEGAL_NOTICE_ENFORCED}" != "false" ]]; then
  echo "[deploy] legalNoticeEnforced must be true or false" >&2
  exit 1
fi
SAIRO_BILLING_CHARGING_STARTED=$(jq -r 'if .billingChargingStarted == null then "false" else (.billingChargingStarted | tostring) end' <<<"${APP_SECRETS_JSON}")
if [[ "${SAIRO_BILLING_CHARGING_STARTED}" != "true" && "${SAIRO_BILLING_CHARGING_STARTED}" != "false" ]]; then
  echo "[deploy] billingChargingStarted must be true or false" >&2
  exit 1
fi
LAUNCH_ENV_LINES=$(jq -er --arg routing "${TOSS_LIVE_ROUTING_ENABLED}" --arg charging "${SAIRO_BILLING_CHARGING_STARTED}" '
  def allowed($key):
    if .[$key] == null then false
    elif (.[$key] | type) == "boolean" then .[$key]
    else error($key + " must be a boolean") end;
  def statement_version($key):
    if .[$key] == null then "V1"
    elif .[$key] == "V2" and (allowed("refundSubscriptionEndEnabled") | not)
    then error("launchPaidPromotionStatementVersion V2 requires refundSubscriptionEndEnabled")
    elif (.[$key] | type) == "string" and (.[$key] == "V1" or .[$key] == "V2") then .[$key]
    else error($key + " must be V1 or V2") end;
  def promotion_available_at:
    if .launchPromotionServiceAvailableAt == null then ""
    elif (.launchPromotionServiceAvailableAt | type) == "string"
         and (.launchPromotionServiceAvailableAt | test("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$"))
    then .launchPromotionServiceAvailableAt
    else error("launchPromotionServiceAvailableAt must be a UTC instant") end;
  def test_office_ids($key):
    if .[$key] == null then ""
    elif (.[$key] | type) == "array"
         and (.[$key] | length) <= 20
         and (.[$key] | all(type == "number" and . == floor and . > 0))
    then (.[$key] | map(tostring) | join(","))
    else error($key + " must be at most 20 positive integers") end;
  def privacy_grace_ends_on:
    if .privacySubprocessingGraceEndsOn == null then ""
    elif (.privacySubprocessingGraceEndsOn | type) == "string"
         and (.privacySubprocessingGraceEndsOn | test("^[0-9]{4}-[0-9]{2}-[0-9]{2}$"))
    then .privacySubprocessingGraceEndsOn
    else error("privacySubprocessingGraceEndsOn must be a date") end;
  def privacy_effective_on:
    if .privacySubprocessingEffectiveOn == null then ""
    elif (.privacySubprocessingEffectiveOn | type) == "string"
         and (.privacySubprocessingEffectiveOn | test("^[0-9]{4}-[0-9]{2}-[0-9]{2}$"))
    then .privacySubprocessingEffectiveOn
    else error("privacySubprocessingEffectiveOn must be a date") end;
  def privacy_post_grace_policy:
    if .privacySubprocessingPostGracePolicy == null then "UNDECIDED"
    elif (.privacySubprocessingPostGracePolicy | type) == "string"
         and (.privacySubprocessingPostGracePolicy | test("^[A-Z_]{1,60}$"))
    then .privacySubprocessingPostGracePolicy
    else error("privacySubprocessingPostGracePolicy must be an upper-case code") end;
  def calendar_day:
    type == "string" and length == 10 and test("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
    and ((split("-") | map(tonumber)) as $day
      | $day[0] >= 2000 and $day[1] >= 1 and $day[1] <= 12 and $day[2] >= 1
        and $day[2] <= ([31, (if $day[0] % 4 == 0 and ($day[0] % 100 != 0 or $day[0] % 400 == 0) then 29 else 28 end),
                         31, 30, 31, 30, 31, 31, 30, 31, 30, 31][$day[1] - 1]));
  def followup_from:
    if .contractFollowupExtendedFrom == null or .contractFollowupExtendedFrom == "" then ""
    elif (.contractFollowupExtendedFrom | calendar_day) then .contractFollowupExtendedFrom
    else error("contractFollowupExtendedFrom must be a yyyy-MM-dd date") end;
  def preview_slots:
    if .migrationPreviewSlots == null then 2
    elif .migrationPreviewSlots == 1 or .migrationPreviewSlots == 2 then .migrationPreviewSlots
    else error("migrationPreviewSlots must be 1 or 2") end;
  def large_upload_max_bytes:
    if .importLargeUploadMaxBytes == null then 52428800
    elif (.importLargeUploadMaxBytes | type) == "number"
         and (.importLargeUploadMaxBytes | . == floor and . >= 1 and . <= 209715200)
    then .importLargeUploadMaxBytes | floor
    else error("importLargeUploadMaxBytes must be an integer from 1 to 209715200") end;
  def push_project:
    if .pushFcmProjectId == null or .pushFcmProjectId == "" then ""
    elif (.pushFcmProjectId | type) == "string"
         and (.pushFcmProjectId | test("\\A[a-z][a-z0-9-]{4,28}[a-z0-9]\\z"))
    then .pushFcmProjectId
    else error("pushFcmProjectId must be a Firebase project id") end;
  def push_account:
    push_project as $project |
    if .pushFcmServiceAccount == null or .pushFcmServiceAccount == "" then ""
    elif (.pushFcmServiceAccount | type) == "string"
         and (.pushFcmServiceAccount | length) <= 16384
         and (.pushFcmServiceAccount | test("\\A[A-Za-z0-9+/]+={0,2}\\z"))
         and (.pushFcmServiceAccount
              | try (@base64d | fromjson
                     | .type == "service_account" and .project_id == $project
                       and (.client_email | type) == "string" and (.client_email | length) > 0
                       and (.private_key | type) == "string" and (.private_key | startswith("-----BEGIN ")))
                catch false)
    then .pushFcmServiceAccount
    else error("pushFcmServiceAccount must be the base64 service account of pushFcmProjectId") end;
  def push_audience:
    if .pushAudience == null then "LISTED"
    elif .pushAudience == "LISTED" or .pushAudience == "ALL" then .pushAudience
    else error("pushAudience must be LISTED or ALL") end;
  if (push_project == "") != (push_account == "")
  then error("pushFcmProjectId and pushFcmServiceAccount must be set together")
  else . end |
  if allowed("pushEnabled") and push_account == ""
  then error("pushEnabled requires pushFcmProjectId and pushFcmServiceAccount")
  else . end |
  if allowed("contractFollowupExtendedEnabled") and followup_from == ""
  then error("contractFollowupExtendedEnabled requires contractFollowupExtendedFrom")
  else . end |
  if allowed("importLargeUploadEnabled") and (allowed("migrationSessionsEnabled") | not)
  then error("importLargeUploadEnabled requires migrationSessionsEnabled")
  else . end |
  if allowed("legacyPurchaseEnabled")
  then error("legacyPurchaseEnabled cannot be true for a production deployment")
  else . end |
  if allowed("publicLiveBillingEnabled") and test_office_ids("liveBillingTestOfficeIds") != ""
  then error("publicLiveBillingEnabled conflicts with liveBillingTestOfficeIds")
  else . end |
  if allowed("launchPaidPromotionEnabled") and $charging != "true"
  then error("launchPaidPromotionEnabled requires billingChargingStarted")
  else . end |
  if allowed("launchPaidPromotionEnabled") and $routing != "true"
  then error("launchPaidPromotionEnabled requires tossLiveRoutingEnabled")
  else . end |
  if allowed("launchPaidPromotionEnabled") and (allowed("publicLiveBillingEnabled") | not)
  then error("launchPaidPromotionEnabled requires publicLiveBillingEnabled")
  else . end |
  if allowed("publicLiveBillingEnabled") and $routing != "true"
  then error("publicLiveBillingEnabled requires tossLiveRoutingEnabled")
  else . end |
  if allowed("privacyGuestConsentEnabled")
     and (((.guestConsentSubjectHmacSecret // "") | tostring | gsub("\\s"; "")) == "")
  then error("privacyGuestConsentEnabled requires guestConsentSubjectHmacSecret")
  else . end |
  if allowed("launchCustomerIntake")
     and ((allowed("privacySubprocessingConsentEnabled") | not)
          or privacy_post_grace_policy != "RESTRICT_NEW_CUSTOMER_DATA_WRITES"
          or privacy_grace_ends_on == "" or privacy_effective_on == "")
  then error("launchCustomerIntake requires an active subprocessing restriction with effective and grace dates")
  else . end |
  "SAIRO_LAUNCH_MEMBER_SIGNUP=\(allowed("launchMemberSignup"))",
  "SAIRO_LAUNCH_OFFICE_ADMISSION=\(allowed("launchOfficeAdmission"))",
  "SAIRO_LAUNCH_CUSTOMER_INTAKE=\(allowed("launchCustomerIntake"))",
  "SAIRO_LAUNCH_CUSTOMER_EMAIL_VERIFICATION=\(allowed("launchCustomerEmailVerification"))",
  "SAIRO_PRIVACY_SUBPROCESSING_CONSENT_ENABLED=\(allowed("privacySubprocessingConsentEnabled"))",
  "SAIRO_PRIVACY_SUBPROCESSING_CONSENT_CUSTOMER_EMAIL_GATE=\(allowed("privacySubprocessingCustomerEmailGate"))",
  "SAIRO_PRIVACY_SUBPROCESSING_CONSENT_GRACE_ENDS_ON=\(privacy_grace_ends_on)",
  "SAIRO_PRIVACY_SUBPROCESSING_CONSENT_EFFECTIVE_ON=\(privacy_effective_on)",
  "SAIRO_PRIVACY_SUBPROCESSING_CONSENT_POST_GRACE_POLICY=\(privacy_post_grace_policy)",
  "SAIRO_PRIVACY_GUEST_CONSENT_ENABLED=\(allowed("privacyGuestConsentEnabled"))",
  "SAIRO_PRIVACY_GUEST_CONSENT_CUSTOMER_EMAIL_GATE=\(allowed("privacyGuestConsentCustomerEmailGate"))",
  "SAIRO_PRIVACY_RETENTION_EXTENDED_TARGETS_ENABLED=\(allowed("privacyRetentionExtendedTargetsEnabled"))",
  "SAIRO_PROPERTY_PHOTO_PART_UPLOAD_ENABLED=\(allowed("propertyPhotoPartUploadEnabled"))",
  "SAIRO_PROPERTY_PHOTO_DELETION_RETRY_ENABLED=\(allowed("propertyPhotoDeletionRetryEnabled"))",
  "SAIRO_MIGRATION_SESSIONS_ENABLED=\(allowed("migrationSessionsEnabled"))",
  "SAIRO_IMPORT_LARGE_UPLOAD_ENABLED=\(allowed("importLargeUploadEnabled"))",
  "SAIRO_IMPORT_XLS_CHUNKS_ENABLED=\(allowed("importXlsChunksEnabled"))",
  "SAIRO_IMPORT_LARGE_UPLOAD_MAX_BYTES=\(large_upload_max_bytes)",
  "SAIRO_MIGRATION_PREVIEW_SLOTS=\(preview_slots)",
  "SAIRO_MIGRATION_NEW_FIELDS_ENABLED=\(allowed("migrationNewFieldsEnabled"))",
  "SAIRO_MIGRATION_PROPERTY_DEAL_FIELDS_ENABLED=\(allowed("migrationPropertyDealFieldsEnabled"))",
  "SAIRO_MIGRATION_CUSTOMER_DEMAND_FIELDS_ENABLED=\(allowed("migrationCustomerDemandFieldsEnabled"))",
  "SAIRO_MIGRATION_CONTRACT_IMPORT_ENABLED=\(allowed("migrationContractImportEnabled"))",
  "SAIRO_PROPERTY_ACTIVATION_ENABLED=\(allowed("propertyActivationEnabled"))",
  "SAIRO_IMPORT_ACTIVATION_UNDO_ENABLED=\(allowed("importActivationUndoEnabled"))",
  "SAIRO_NOTIFICATION_VISIT_EVENTS_ENABLED=\(allowed("notificationVisitEventsEnabled"))",
  "SAIRO_NOTIFICATION_IMPORT_RESULT_ENABLED=\(allowed("notificationImportResultEnabled"))",
  "SAIRO_DEMAND_CONDITION_END_ENABLED=\(allowed("demandConditionEndEnabled"))",
  "SAIRO_TASK_SITE_VISIT_KIND_ENABLED=\(allowed("taskSiteVisitKindEnabled"))",
  "SAIRO_WORK_ASSIGNED_EDIT_ONLY=\(allowed("workAssignedEditOnly"))",
  "SAIRO_EXPORT_SCHEDULE_ENABLED=\(allowed("exportScheduleEnabled"))",
  "SAIRO_EXPORT_STANDARD_WORKBOOKS_ENABLED=\(allowed("exportStandardWorkbooksEnabled"))",
  "SAIRO_MIGRATION_RELATION_RECOVERY_ENABLED=\(allowed("migrationRelationRecoveryEnabled"))",
  "SAIRO_TASK_STORED_VIEWS_ENABLED=\(allowed("taskStoredViewsEnabled"))",
  "SAIRO_MOBILE_DEVICE_REGISTRATION_ENABLED=\(allowed("mobileDeviceRegistrationEnabled"))",
  "SAIRO_PUSH_ENABLED=\(allowed("pushEnabled"))",
  "SAIRO_PUSH_AUDIENCE=\(push_audience)",
  "SAIRO_PUSH_OFFICE_IDS=\(test_office_ids("pushOfficeIds"))",
  "SAIRO_PUSH_FCM_PROJECT_ID=\(push_project)",
  "SAIRO_PUSH_FCM_SERVICE_ACCOUNT=\(push_account)",
  "SAIRO_CONTRACT_FOLLOWUP_EXTENDED_ENABLED=\(allowed("contractFollowupExtendedEnabled"))",
  "SAIRO_CONTRACT_FOLLOWUP_EXTENDED_FROM=\(followup_from)",
  "SAIRO_CONTRACT_NOTICE_TIMING_ENABLED=\(allowed("contractNoticeTimingEnabled"))",
  "SAIRO_OFFICE_CO_OWNER_ENABLED=\(allowed("officeCoOwnerEnabled"))",
  "SAIRO_AUTH_ACCOUNT_MERGE_ENABLED=\(allowed("authAccountMergeEnabled"))",
  "SAIRO_MEMBERSHIP_RESULT_NOTICE_ENABLED=\(allowed("membershipResultNoticeEnabled"))",
  "SAIRO_OFFICE_REGISTRATION_RESULT_NOTICE_ENABLED=\(allowed("officeRegistrationResultNoticeEnabled"))",
  "SAIRO_OFFICE_PRIVATE_INVITATIONS_ENABLED=\(allowed("officePrivateInvitationsEnabled"))",
  "APP_OPS_TRUSTED_DEVICE_ENABLED=\(allowed("operatorTrustedDeviceEnabled"))",
  "SAIRO_BILLING_FLAT_RATE_QUOTE_ACCEPTANCE_ENABLED=\(allowed("flatRateQuoteAcceptanceEnabled"))",
  "SAIRO_BILLING_FLAT_RATE_CONTRACT_CONFIRMATION_ENABLED=\(allowed("flatRateContractConfirmationEnabled"))",
  "SAIRO_BILLING_LAUNCH_OFFER_PUBLISHED=\(allowed("launchOfferPublished"))",
  "SAIRO_BILLING_LAUNCH_PROMOTION_ENABLED=\(allowed("launchPromotionEnabled"))",
  "SAIRO_BILLING_LAUNCH_TRIAL_ENTITLEMENT_ENABLED=\(allowed("launchTrialEntitlementEnabled"))",
  "SAIRO_BILLING_FLAT_RATE_PAID_CONVERSION_ENABLED=\(allowed("flatRatePaidConversionEnabled"))",
  "SAIRO_BILLING_FLAT_RATE_GENERAL_FIRST_PAID_ENABLED=\(allowed("flatRateGeneralFirstPaidEnabled"))",
  "SAIRO_BILLING_LAUNCH_PAID_PROMOTION_ENABLED=\(allowed("launchPaidPromotionEnabled"))",
  "SAIRO_BILLING_LEGACY_PURCHASE_ENABLED=\(allowed("legacyPurchaseEnabled"))",
  "SAIRO_BILLING_LAUNCH_PAID_PROMOTION_TEST_OFFICE_IDS=\(test_office_ids("launchPaidPromotionTestOfficeIds"))",
  "SAIRO_BILLING_PUBLIC_LIVE_BILLING_ENABLED=\(allowed("publicLiveBillingEnabled"))",
  "SAIRO_BILLING_LIVE_BILLING_TEST_OFFICE_IDS=\(test_office_ids("liveBillingTestOfficeIds"))",
  "SAIRO_BILLING_REFUND_SUBSCRIPTION_END_ENABLED=\(allowed("refundSubscriptionEndEnabled"))",
  "SAIRO_BILLING_HELD_ORDER_RELEASE_ENABLED=\(allowed("heldOrderReleaseEnabled"))",
  "SAIRO_BILLING_REVOKED_OFFICE_SETTLEMENT_ENABLED=\(allowed("revokedOfficeSettlementEnabled"))",
  "SAIRO_BILLING_INTERNAL_TEST_OFFICE_CLASSIFIABLE_IDS=\(test_office_ids("internalTestOfficeClassifiableIds"))",
  "SAIRO_BILLING_LAUNCH_CONVERSION_NOTICE_ENABLED=\(allowed("launchConversionNoticeEnabled"))",
  "SAIRO_BILLING_LAUNCH_PAID_PROMOTION_STATEMENT_VERSION=\(statement_version("launchPaidPromotionStatementVersion"))",
  "SAIRO_BILLING_LAUNCH_PROMOTION_SERVICE_AVAILABLE_AT=\(promotion_available_at)"
' <<<"${APP_SECRETS_JSON}")
SAIRO_DB_RUNTIME_SPLIT=$(jq -r '
  if .dbRuntimeSplit == null then false
  elif (.dbRuntimeSplit | type) == "boolean" then .dbRuntimeSplit
  else error("dbRuntimeSplit must be a boolean") end
' <<<"${APP_SECRETS_JSON}") || {
  echo "[deploy] dbRuntimeSplit must be a boolean" >&2
  exit 1
}
if [[ "${SAIRO_MAIL_FEEDBACK_ENABLED}" == "true" && "${SAIRO_DB_RUNTIME_SPLIT}" != "true" ]]; then
  echo "[deploy] SES feedback requires the separated member runtime" >&2
  exit 1
fi
if [[ "${SAIRO_PRIVACY_GUEST_FOLLOWUP_ENABLED}" == "true" && "${SAIRO_DB_RUNTIME_SPLIT}" != "true" ]]; then
  echo "[deploy] guest privacy follow-ups require the separated database runtimes" >&2
  exit 1
fi
if [[ "${SAIRO_SUPPORT_ENTERPRISE_QUOTE_ACCEPTANCE_ENABLED}" == "true" && "${SAIRO_DB_RUNTIME_SPLIT}" != "true" ]]; then
  echo "[deploy] enterprise quote acceptance requires the separated database runtimes" >&2
  exit 1
fi
if [[ "${SAIRO_SUPPORT_ENTERPRISE_LEAD_INTAKE_ENABLED}" == "true" && "${SAIRO_DB_RUNTIME_SPLIT}" != "true" ]]; then
  echo "[deploy] enterprise lead intake requires the separated database runtimes" >&2
  exit 1
fi
if [ "${SAIRO_DB_RUNTIME_SPLIT}" = "true" ]; then
  MEMBER_SECRET_JSON=$(aws secretsmanager get-secret-value --region "${AWS_REGION}" \
    --secret-id sairo/db/member-runtime --query SecretString --output text)
  OPERATOR_SECRET_JSON=$(aws secretsmanager get-secret-value --region "${AWS_REGION}" \
    --secret-id sairo/db/operator-runtime --query SecretString --output text)
  validate_secret_shape "${MEMBER_SECRET_JSON}" "member-runtime"
  validate_secret_shape "${OPERATOR_SECRET_JSON}" "operator-runtime"
  for key in host port dbname; do
    app_value=$(jq -r --arg key "${key}" '.[$key]' <<<"${APP_SECRET_JSON}")
    for runtime_json in "${MEMBER_SECRET_JSON}" "${OPERATOR_SECRET_JSON}"; do
      if [[ "$(jq -r --arg key "${key}" '.[$key]' <<<"${runtime_json}")" != "${app_value}" ]]; then
        echo "[deploy] runtime and app secrets reference different ${key} values" >&2
        exit 1
      fi
    done
  done
  DB_MEMBER_USERNAME=$(jq -r .username <<<"${MEMBER_SECRET_JSON}")
  DB_MEMBER_PASSWORD=$(jq -r .password <<<"${MEMBER_SECRET_JSON}")
  DB_OPERATOR_USERNAME=$(jq -r .username <<<"${OPERATOR_SECRET_JSON}")
  DB_OPERATOR_PASSWORD=$(jq -r .password <<<"${OPERATOR_SECRET_JSON}")
  if [ "${DB_MEMBER_USERNAME}" != "sairo_member_runtime" ] || [ "${DB_OPERATOR_USERNAME}" != "sairo_operator_runtime" ]; then
    echo "[deploy] runtime secrets must name sairo_member_runtime and sairo_operator_runtime" >&2
    exit 1
  fi
  for runtime_password in "${DB_MEMBER_PASSWORD}" "${DB_OPERATOR_PASSWORD}"; do
    if [[ ! "${runtime_password}" =~ ^[A-Za-z0-9_-]{32,}$ ]]; then
      echo "[deploy] runtime passwords must be at least 32 characters of letters, digits, underscore or hyphen" >&2
      exit 1
    fi
  done
  unset MEMBER_SECRET_JSON OPERATOR_SECRET_JSON runtime_json runtime_password
fi
SPLIT_MIGRATOR_PASSWORD="${DB_MIGRATOR_PASSWORD}"
SAIRO_LEASE_PERIOD_SCAN_CRON=$(jq -r '.leasePeriodScanCron // "" | tostring' <<<"${APP_SECRETS_JSON}")
if [[ -n "${SAIRO_LEASE_PERIOD_SCAN_CRON}" && ! "${SAIRO_LEASE_PERIOD_SCAN_CRON}" =~ ^[0-9*/,?-]+(\ [0-9*/,?-]+){5}$ ]]; then
  echo "[deploy] leasePeriodScanCron must be a six-field cron expression using digits and the characters * / , ? -" >&2
  exit 1
fi
SAIRO_CLIENT_IP_EDGE_TOKEN=$(jq -r '.edgeToken // "" | tostring' <<<"${APP_SECRETS_JSON}")
if [[ -n "${SAIRO_CLIENT_IP_EDGE_TOKEN}" && ! "${SAIRO_CLIENT_IP_EDGE_TOKEN}" =~ ^[A-Za-z0-9_-]{32,}$ ]]; then
  echo "[deploy] edgeToken must be at least 32 characters of letters, digits, underscore or hyphen" >&2
  exit 1
fi
REDIS_PASSWORD=$(jq -r '.redisPassword // "" | tostring' <<<"${APP_SECRETS_JSON}")
# Redis holds session state and must never run unauthenticated. Refuse before any
# env file is written or container is touched so the running slot stays as it is.
if [[ -z "${REDIS_PASSWORD}" ]]; then
  echo "[deploy] redisPassword is required in the app secrets; Redis must not run without authentication" >&2
  exit 1
fi
if [[ ! "${REDIS_PASSWORD}" =~ ^[A-Za-z0-9_-]{32,}$ ]]; then
  echo "[deploy] redisPassword must be at least 32 characters of letters, digits, underscore or hyphen" >&2
  exit 1
fi
SAIRO_BOOTSTRAP_OPERATOR_ENABLED=$(jq -r 'if .bootstrapOperatorEnabled == null then "" else (.bootstrapOperatorEnabled | tostring) end' <<<"${APP_SECRETS_JSON}")
SAIRO_BOOTSTRAP_OPERATOR_EMAIL=$(jq -r '.bootstrapOperatorEmail // ""' <<<"${APP_SECRETS_JSON}")
SAIRO_OPS_ALERT_EMAIL=$(jq -r '.opsAlertEmail // "" | tostring' <<<"${APP_SECRETS_JSON}")
SAIRO_SUPPORT_LEAD_NOTIFY_EMAIL=$(jq -r '.supportLeadNotifyEmail // "" | tostring' <<<"${APP_SECRETS_JSON}")
if [[ -n "${SAIRO_SUPPORT_LEAD_NOTIFY_EMAIL}" && ! "${SAIRO_SUPPORT_LEAD_NOTIFY_EMAIL}" =~ ^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$ ]]; then
  echo "[deploy] supportLeadNotifyEmail must be a single email address" >&2
  exit 1
fi
if [[ -n "${SAIRO_OPS_ALERT_EMAIL}" && ! "${SAIRO_OPS_ALERT_EMAIL}" =~ ^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$ ]]; then
  echo "[deploy] opsAlertEmail must be a single email address" >&2
  exit 1
fi
if [[ -n "${SAIRO_BOOTSTRAP_OPERATOR_ENABLED}" && "${SAIRO_BOOTSTRAP_OPERATOR_ENABLED}" != "true"&& "${SAIRO_BOOTSTRAP_OPERATOR_ENABLED}" != "false" ]]; then
  echo "[deploy] bootstrapOperatorEnabled must be true or false" >&2
  exit 1
fi

COMPANY_ENV_LINES=()
for pair in \
  companyContactPhone:COMPANY_CONTACT_PHONE \
  companyEcommerceNotice:COMPANY_ECOMMERCE_NOTICE \
  companySupportEmail:COMPANY_SUPPORT_EMAIL \
  companyPrivacyContact:COMPANY_PRIVACY_CONTACT \
  companyPrivacyRequestPath:COMPANY_PRIVACY_REQUEST_PATH; do
  company_field="${pair%%:*}"
  company_name="${pair##*:}"
  company_value=$(jq -r --arg field "${company_field}" '.[$field] // "" | tostring' <<<"${APP_SECRETS_JSON}")
  if [[ "${company_value}" == *$'\n'* || "${company_value}" == *$'\r'* ]]; then
    echo "[deploy] ${company_field} must be a single line" >&2
    exit 1
  fi
  if [[ -n "${company_value}" ]]; then
    COMPANY_ENV_LINES+=("${company_name}=${company_value}")
  fi
done

APP_ENV_TARGET="${ENV_FILE}"
if [ "${SAIRO_DB_RUNTIME_SPLIT}" = "true" ]; then
  APP_ENV_TARGET="${LEGACY_ENV_FILE}"
fi
umask 077
{
  echo "DB_HOST=${DB_HOST}"
  echo "DB_PORT=${DB_PORT}"
  echo "DB_NAME=${DB_NAME}"
  echo "DB_APP_USERNAME=${DB_APP_USERNAME}"
  echo "DB_APP_PASSWORD=${DB_APP_PASSWORD}"
  echo "KAKAO_REST_API_KEY=${KAKAO_REST_API_KEY}"
  echo "KAKAO_CLIENT_SECRET=${KAKAO_CLIENT_SECRET}"
  echo "KAKAO_ADMIN_KEY=${KAKAO_ADMIN_KEY}"
  echo "KAKAO_APP_ID=${KAKAO_APP_ID}"
  echo "KAKAO_REDIRECT_URI_PROD=${KAKAO_REDIRECT_URI_PROD}"
  echo "KAKAO_STEP_UP_REDIRECT_URI=${KAKAO_STEP_UP_REDIRECT_URI}"
  echo "KAKAO_LINK_REDIRECT_URI=${KAKAO_LINK_REDIRECT_URI}"
  echo "KAKAO_OPERATOR_REDIRECT_URI=${KAKAO_OPERATOR_REDIRECT_URI}"
  echo "KAKAO_OPERATOR_INVITATION_REDIRECT_URI=${KAKAO_OPERATOR_INVITATION_REDIRECT_URI}"
  echo "PUBLIC_LINK_HMAC_SECRET=${PUBLIC_LINK_HMAC_SECRET}"
  echo "AUTH_TICKET_SECRET=${AUTH_TICKET_SECRET}"
  echo "AUTH_RATE_LIMIT_HMAC_SECRET=${AUTH_RATE_LIMIT_HMAC_SECRET}"
  echo "SAIRO_PRIVACY_GUEST_CONSENT_SUBJECT_HMAC_SECRET=${GUEST_CONSENT_SUBJECT_HMAC_SECRET}"
  echo "AUTH_KAKAO_KEY_HMAC_SECRET=${AUTH_KAKAO_KEY_HMAC_SECRET}"
  echo "AUTH_UNSUBSCRIBE_SECRET=${AUTH_UNSUBSCRIBE_SECRET}"
  echo "AUTH_KAKAO_KEY_ENCRYPTION_SECRET=${AUTH_KAKAO_KEY_ENCRYPTION_SECRET}"
  echo "BILLING_KEY_ENCRYPTION_SECRET=${BILLING_KEY_ENCRYPTION_SECRET}"
  echo "SAIRO_MAIL_PROVIDER=${SAIRO_MAIL_PROVIDER}"
  echo "SAIRO_MAIL_SES_CONFIGURATION_SET=${SAIRO_MAIL_SES_CONFIGURATION_SET}"
  echo "SAIRO_MAIL_FEEDBACK_ENABLED=${SAIRO_MAIL_FEEDBACK_ENABLED}"
  echo "SAIRO_MAIL_APPLICATION_FEEDBACK_ENABLED=${SAIRO_MAIL_APPLICATION_FEEDBACK_ENABLED}"
  echo "SAIRO_PRIVACY_GUEST_FOLLOWUP_ENABLED=${SAIRO_PRIVACY_GUEST_FOLLOWUP_ENABLED}"
  echo "SAIRO_PUBLIC_LINK_FRAGMENT_URL_ENABLED=${SAIRO_PUBLIC_LINK_FRAGMENT_URL_ENABLED}"
  echo "SAIRO_LEGAL_TOS_12_NOTICE_ENABLED=${SAIRO_LEGAL_TOS_12_NOTICE_ENABLED}"
  echo "SAIRO_LEGAL_TOS_12_PUBLICATION_ENABLED=${SAIRO_LEGAL_TOS_12_PUBLICATION_ENABLED}"
  echo "SAIRO_PROPERTY_ADDRESS_CATALOG_PATH=${SAIRO_PROPERTY_ADDRESS_CATALOG_PATH}"
  echo "SAIRO_PROPERTY_BUILDING_LOOKUP_ENABLED=${SAIRO_PROPERTY_BUILDING_LOOKUP_ENABLED}"
  echo "SAIRO_PROPERTY_BUILDING_LOOKUP_BUILDING_HUB_API_KEY=${SAIRO_PROPERTY_BUILDING_LOOKUP_BUILDING_HUB_API_KEY}"
  echo "SAIRO_PROPERTY_BUILDING_LOOKUP_JUSO_SEARCH_API_KEY=${SAIRO_PROPERTY_BUILDING_LOOKUP_JUSO_SEARCH_API_KEY}"
  echo "SAIRO_SUPPORT_ENTERPRISE_QUOTE_ACCEPTANCE_ENABLED=${SAIRO_SUPPORT_ENTERPRISE_QUOTE_ACCEPTANCE_ENABLED}"
  echo "SAIRO_SUPPORT_ENTERPRISE_LEAD_INTAKE_ENABLED=${SAIRO_SUPPORT_ENTERPRISE_LEAD_INTAKE_ENABLED}"
  echo "SAIRO_WARMUP_ENABLED=${SAIRO_WARMUP_ENABLED}"
  echo "SAIRO_VISIT_DEFERRED_CUSTOMER_ENABLED=${SAIRO_VISIT_DEFERRED_CUSTOMER_ENABLED}"
  echo "SAIRO_MAIL_FEEDBACK_QUEUE_URL=${SAIRO_MAIL_FEEDBACK_QUEUE_URL}"
  echo "SAIRO_MAIL_FEEDBACK_TOPIC_ARN=${SAIRO_MAIL_FEEDBACK_TOPIC_ARN}"
  echo "SAIRO_SMS_PROVIDER=${SAIRO_SMS_PROVIDER}"
  echo "RESEND_API_KEY=${RESEND_API_KEY}"
  echo "SOLAPI_API_KEY=${SOLAPI_API_KEY}"
  echo "SOLAPI_API_SECRET=${SOLAPI_API_SECRET}"
  echo "SOLAPI_SENDER_NUMBER=${SOLAPI_SENDER_NUMBER}"
  echo "TOSS_SECRET_KEY=${TOSS_SECRET_KEY}"
  echo "TOSS_WEBHOOK_SECRET=${TOSS_WEBHOOK_SECRET}"
  echo "TOSS_LIVE_SECRET_KEY=${TOSS_LIVE_SECRET_KEY}"
  echo "TOSS_LIVE_MERCHANT_ID=${TOSS_LIVE_MERCHANT_ID}"
  echo "TOSS_LIVE_ROUTING_ENABLED=${TOSS_LIVE_ROUTING_ENABLED}"
  echo "TOSS_CLIENT_KEY=${TOSS_CLIENT_KEY}"
  echo "TOSS_LIVE_CLIENT_KEY=${TOSS_LIVE_CLIENT_KEY}"
  echo "SAIRO_BILLING_BLOCKED_CARD_ISSUERS=${BILLING_BLOCKED_CARD_ISSUERS}"
  echo "SAIRO_BILLING_CHARGING_STARTED=${SAIRO_BILLING_CHARGING_STARTED}"
  echo "SAIRO_FILE_RETENTION_DELETE_ENABLED=${SAIRO_FILE_RETENTION_DELETE_ENABLED}"
  echo "SAIRO_LEGAL_NOTICE_ENFORCED=${SAIRO_LEGAL_NOTICE_ENFORCED}"
  printf '%s\n' "${LAUNCH_ENV_LINES}"
  echo "SAIRO_MAIL_FROM=${SAIRO_MAIL_FROM}"
  echo "SAIRO_STORAGE_BUCKET=${SAIRO_STORAGE_BUCKET}"
  echo "SAIRO_TERMS_SOURCE_BASE_URL=${SAIRO_TERMS_SOURCE_BASE_URL}"
  if [[ -n "${SAIRO_BATCH_ENABLED}" ]]; then
    echo "SAIRO_BATCH_ENABLED=${SAIRO_BATCH_ENABLED}"
  fi
  if [[ -n "${SAIRO_LEASE_PERIOD_SCAN_CRON}" ]]; then
    echo "SAIRO_LEASE_PERIOD_SCAN_CRON=${SAIRO_LEASE_PERIOD_SCAN_CRON}"
  fi
  if [[ -n "${SAIRO_CLIENT_IP_EDGE_TOKEN}" ]]; then
    echo "SAIRO_CLIENT_IP_EDGE_TOKEN=${SAIRO_CLIENT_IP_EDGE_TOKEN}"
  fi
  if [[ -n "${REDIS_PASSWORD}" ]]; then
    echo "REDIS_PASSWORD=${REDIS_PASSWORD}"
    # Same value under Spring's own property name so images built before the
    # REDIS_PASSWORD mapping existed can still authenticate during a rollback.
    echo "SPRING_DATA_REDIS_PASSWORD=${REDIS_PASSWORD}"
  fi
  if [[ -n "${SAIRO_BOOTSTRAP_OPERATOR_ENABLED}" ]]; then
    echo "SAIRO_BOOTSTRAP_OPERATOR_ENABLED=${SAIRO_BOOTSTRAP_OPERATOR_ENABLED}"
  fi
  if [[ -n "${SAIRO_BOOTSTRAP_OPERATOR_EMAIL}" ]]; then
    echo "SAIRO_BOOTSTRAP_OPERATOR_EMAIL=${SAIRO_BOOTSTRAP_OPERATOR_EMAIL}"
  fi
  if [[ -n "${SAIRO_OPS_ALERT_EMAIL}" ]]; then
    echo "SAIRO_OPS_ALERT_EMAIL=${SAIRO_OPS_ALERT_EMAIL}"
  fi
  if [[ -n "${SAIRO_SUPPORT_LEAD_NOTIFY_EMAIL}" ]]; then
    echo "SAIRO_SUPPORT_LEAD_NOTIFY_EMAIL=${SAIRO_SUPPORT_LEAD_NOTIFY_EMAIL}"
  fi
  if [[ ${#COMPANY_ENV_LINES[@]} -gt 0 ]]; then
    printf '%s\n' "${COMPANY_ENV_LINES[@]}"
  fi
} > "${APP_ENV_TARGET}"
chmod 600 "${APP_ENV_TARGET}"

MEMBER_ONLY_SWITCHES='SAIRO_PROPERTY_PHOTO_PART_UPLOAD_ENABLED|SAIRO_AUTH_ACCOUNT_MERGE_ENABLED|SAIRO_MEMBERSHIP_RESULT_NOTICE_ENABLED|SAIRO_OFFICE_PRIVATE_INVITATIONS_ENABLED|SAIRO_TASK_STORED_VIEWS_ENABLED|SAIRO_MOBILE_DEVICE_REGISTRATION_ENABLED|SAIRO_NOTIFICATION_VISIT_EVENTS_ENABLED|SAIRO_PUSH_ENABLED|SAIRO_PUSH_AUDIENCE|SAIRO_PUSH_OFFICE_IDS|SAIRO_PUSH_FCM_PROJECT_ID|SAIRO_PUSH_FCM_SERVICE_ACCOUNT'
OPERATOR_ONLY_SWITCHES='SAIRO_PROPERTY_PHOTO_DELETION_RETRY_ENABLED|SAIRO_OFFICE_REGISTRATION_RESULT_NOTICE_ENABLED'

shared_switches_match() {
  local name default member operator
  for name in SAIRO_OFFICE_CO_OWNER_ENABLED SAIRO_CONTRACT_FOLLOWUP_EXTENDED_ENABLED \
    SAIRO_CONTRACT_FOLLOWUP_EXTENDED_FROM SAIRO_CONTRACT_NOTICE_TIMING_ENABLED \
    SAIRO_MIGRATION_SESSIONS_ENABLED SAIRO_IMPORT_LARGE_UPLOAD_ENABLED SAIRO_IMPORT_XLS_CHUNKS_ENABLED \
    SAIRO_IMPORT_LARGE_UPLOAD_MAX_BYTES SAIRO_MIGRATION_PREVIEW_SLOTS \
    SAIRO_MIGRATION_NEW_FIELDS_ENABLED SAIRO_MIGRATION_PROPERTY_DEAL_FIELDS_ENABLED \
    SAIRO_MIGRATION_CUSTOMER_DEMAND_FIELDS_ENABLED SAIRO_MIGRATION_CONTRACT_IMPORT_ENABLED \
    SAIRO_PROPERTY_ACTIVATION_ENABLED SAIRO_IMPORT_ACTIVATION_UNDO_ENABLED \
    SAIRO_NOTIFICATION_VISIT_EVENTS_ENABLED SAIRO_NOTIFICATION_IMPORT_RESULT_ENABLED \
    SAIRO_DEMAND_CONDITION_END_ENABLED SAIRO_TASK_SITE_VISIT_KIND_ENABLED SAIRO_WORK_ASSIGNED_EDIT_ONLY \
    SAIRO_EXPORT_SCHEDULE_ENABLED SAIRO_EXPORT_STANDARD_WORKBOOKS_ENABLED SAIRO_MIGRATION_RELATION_RECOVERY_ENABLED; do
    case "${name}" in
      SAIRO_CONTRACT_FOLLOWUP_EXTENDED_FROM) default="${name}=" ;;
      SAIRO_IMPORT_LARGE_UPLOAD_MAX_BYTES) default="${name}=52428800" ;;
      SAIRO_MIGRATION_PREVIEW_SLOTS) default="${name}=2" ;;
      *) default="${name}=false" ;;
    esac
    member="$(grep "^${name}=" "$1")" || member="${default}"
    operator="$(grep "^${name}=" "$2")" || operator="${default}"
    if [ "${member}" != "${operator}" ]; then
      echo "[deploy] ${name} differs between the member and operator runtimes" >&2
      return 1
    fi
  done
}

write_runtime_env() {
  local target="$1" mode="$2" username="$3" password="$4" heap_mb="$5" pool="$6" min_idle="$7"
  local excluded='^(DB_APP_USERNAME|DB_APP_PASSWORD|SAIRO_DB_RUNTIME_MODE|JAVA_TOOL_OPTIONS|SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE|SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE|SAIRO_INDEPENDENT_POOL_MAXIMUM_SIZE)='
  local other_switches="${MEMBER_ONLY_SWITCHES}" java_options="-Xmx${heap_mb}m -XX:+ExitOnOutOfMemoryError"
  if [ "${mode}" = "MEMBER" ]; then
    java_options+=" -XX:+UnlockDiagnosticVMOptions -XX:GCLockerRetryAllocationCount=1000"
    other_switches="${OPERATOR_ONLY_SWITCHES}"
    excluded='^(DB_APP_USERNAME|DB_APP_PASSWORD|SAIRO_DB_RUNTIME_MODE|JAVA_TOOL_OPTIONS|SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE|SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE|SAIRO_BATCH_ENABLED|SAIRO_BOOTSTRAP_OPERATOR_ENABLED|SAIRO_BOOTSTRAP_OPERATOR_EMAIL)='
  fi
  umask 077
  {
    grep -vE "${excluded}" "${LEGACY_ENV_FILE}" | grep -vE "^(${other_switches})="
    echo "DB_APP_USERNAME=${username}"
    echo "DB_APP_PASSWORD=${password}"
    echo "SAIRO_DB_RUNTIME_MODE=${mode}"
    if [ "${mode}" = "MEMBER" ]; then
      echo "SAIRO_BATCH_ENABLED=false"
      echo "SAIRO_BOOTSTRAP_OPERATOR_ENABLED=false"
    else
      echo "SAIRO_INDEPENDENT_POOL_MAXIMUM_SIZE=3"
    fi
    echo "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=${pool}"
    echo "SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE=${min_idle}"
    echo "JAVA_TOOL_OPTIONS=${java_options}"
  } > "${target}"
  chmod 600 "${target}"
}

if [ "${SAIRO_DB_RUNTIME_SPLIT}" = "true" ]; then
  write_runtime_env "${ENV_FILE}.next" MEMBER "${DB_MEMBER_USERNAME}" "${DB_MEMBER_PASSWORD}" "${MEMBER_HEAP_MB}" 10 5
  write_runtime_env "${OPS_ENV_FILE}.next" OPERATOR "${DB_OPERATOR_USERNAME}" "${DB_OPERATOR_PASSWORD}" "${OPERATOR_HEAP_MB}" 5 1
  if ! shared_switches_match "${ENV_FILE}.next" "${OPS_ENV_FILE}.next"; then
    exit 1
  fi
fi

umask 077
{
  echo "DB_HOST=${DB_HOST}"
  echo "DB_PORT=${DB_PORT}"
  echo "DB_NAME=${DB_NAME}"
  echo "DB_MIGRATOR_USERNAME=${DB_MIGRATOR_USERNAME}"
  echo "DB_MIGRATOR_PASSWORD=${DB_MIGRATOR_PASSWORD}"
} > "${MIGRATE_ENV_FILE}"
chmod 600 "${MIGRATE_ENV_FILE}"

REDIS_ENV_FILE="${ENV_DIR}/redis.env"
umask 077
{
  if [[ -n "${REDIS_PASSWORD}" ]]; then
    echo "REDIS_PASSWORD=${REDIS_PASSWORD}"
  fi
} > "${REDIS_ENV_FILE}"
chmod 600 "${REDIS_ENV_FILE}"

unset REDIS_PASSWORD APP_SECRET_JSON MIGRATOR_SECRET_JSON APP_SECRETS_JSON DB_APP_PASSWORD DB_MIGRATOR_PASSWORD \
  KAKAO_REST_API_KEY KAKAO_CLIENT_SECRET KAKAO_ADMIN_KEY KAKAO_APP_ID PUBLIC_LINK_HMAC_SECRET \
  AUTH_TICKET_SECRET AUTH_RATE_LIMIT_HMAC_SECRET AUTH_KAKAO_KEY_HMAC_SECRET GUEST_CONSENT_SUBJECT_HMAC_SECRET \
  AUTH_UNSUBSCRIBE_SECRET AUTH_KAKAO_KEY_ENCRYPTION_SECRET BILLING_KEY_ENCRYPTION_SECRET \
  RESEND_API_KEY SOLAPI_API_KEY SOLAPI_API_SECRET SOLAPI_SENDER_NUMBER \
  TOSS_SECRET_KEY TOSS_WEBHOOK_SECRET TOSS_LIVE_SECRET_KEY TOSS_LIVE_MERCHANT_ID TOSS_LIVE_ROUTING_ENABLED TOSS_CLIENT_KEY TOSS_LIVE_CLIENT_KEY \
  BILLING_BLOCKED_CARD_ISSUERS SAIRO_BILLING_CHARGING_STARTED SAIRO_CLIENT_IP_EDGE_TOKEN COMPANY_ENV_LINES

HEALTH_WAIT_SECONDS="${HEALTH_WAIT_SECONDS:-${SECRET_HEALTH_WAIT_SECONDS:-180}}"
HEALTH_INTERVAL_SECONDS=3
if [[ ! "${HEALTH_WAIT_SECONDS}" =~ ^[0-9]+$ ]] \
  || [ "${HEALTH_WAIT_SECONDS}" -lt 30 ] || [ "${HEALTH_WAIT_SECONDS}" -gt 900 ]; then
  echo "[deploy] health wait must be an integer between 30 and 900 seconds" >&2
  exit 1
fi
HEALTH_ATTEMPTS=$(( (HEALTH_WAIT_SECONDS + HEALTH_INTERVAL_SECONDS - 1) / HEALTH_INTERVAL_SECONDS ))

PREVIOUS_TAG=""
if [ -f "${LAST_GOOD_FILE}" ]; then
  PREVIOUS_TAG=$(cat "${LAST_GOOD_FILE}")
fi
ROLLBACK_TAG=""
if [ -n "${PREVIOUS_TAG}" ] && [ -f "${VERIFIED_GOOD_FILE}" ]; then
  if ! ROLLBACK_TAG="$(cat "${VERIFIED_GOOD_FILE}")"; then
    echo "[deploy] ${VERIFIED_GOOD_FILE} could not be read, current containers untouched" >&2
    exit 1
  fi
  if [ "${ROLLBACK_TAG}" != "${PREVIOUS_TAG}" ]; then
    ROLLBACK_TAG=""
  fi
fi

pull_migrate_image() {
  local tag="$1"
  echo "[deploy] pulling migrate image ${tag}"
  IMAGE_TAG="${tag}" ECR_REPOSITORY_URI="${ECR_REPOSITORY_URI}" \
    timeout -k 5s 600s docker compose -f "${COMPOSE_FILE}" --project-directory "${COMPOSE_DIR}" pull migrate
}

image_has_consent_rule() {
  local label
  label="$(timeout -k 2 10 docker image inspect --format "{{index .Config.Labels \"${CONSENT_RULE_LABEL}\"}}" \
    "${ECR_REPOSITORY_URI}:$1" 2>/dev/null)" || return 1
  [ "${label}" = "${CONSENT_RULE_VALUE}" ]
}

# Succeeds when the image may run against the current schema and date. The
# image must already be pulled.
consent_rule_allows() {
  local tag="$1"
  if image_has_consent_rule "${tag}"; then
    return 0
  fi
  if [ -f "${CONSENT_RULE_MARKER}" ] || [ "${DEPLOY_NOW_EPOCH}" -ge "${CONSENT_RULE_IN_FORCE_EPOCH}" ]; then
    if [ "${ALLOW_PRE_CONSENT_RULE_IMAGE}" = "true" ]; then
      echo "[deploy] WARNING: ${tag} predates the reconsent-aware purchase consent check, allowed by ALLOW_PRE_CONSENT_RULE_IMAGE" >&2
      return 0
    fi
    echo "[deploy] ${tag} predates the reconsent-aware purchase consent check and would treat existing purchase consents as invalid" >&2
    return 1
  fi
  return 0
}

image_has_class() (
  container=""
  work_dir="$(mktemp -d)" || exit 2
  trap 'if [ -n "${container}" ]; then docker rm "${container}" >/dev/null 2>&1 || true; fi
        rm -rf -- "${work_dir}"' EXIT
  container="$(docker create --network none "${ECR_REPOSITORY_URI}:$1")" || exit 2
  timeout -k 5s 120s docker cp "${container}:/app/app.jar" "${work_dir}/app.jar" >/dev/null || exit 2
  LC_ALL=C grep -aqF "BOOT-INF/classes/$2.class" "${work_dir}/app.jar"
)

contract_switches_allow() {
  local tag="$1" switch class known
  for switch in SAIRO_CONTRACT_FOLLOWUP_EXTENDED_ENABLED:com/sairo/be/global/config/ContractFollowupSettings \
    SAIRO_CONTRACT_NOTICE_TIMING_ENABLED:com/sairo/be/domain/contract/service/ContractNoticeTimings; do
    class="${switch#*:}"
    grep -qx "${switch%%:*}=true" <<<"${LAUNCH_ENV_LINES}" || continue
    if [ -z "${PREVIOUS_TAG}" ] || [ "${PREVIOUS_TAG}" = "${tag}" ]; then
      continue
    fi
    known=0
    image_has_class "${tag}" "${class}" || known=$?
    if [ "${known}" -eq 1 ]; then
      echo "[deploy] WARNING: ${tag} does not know ${switch%%:*}, the switch has no effect on it" >&2
      continue
    fi
    if [ "${known}" -ne 0 ] || ! image_has_class "${PREVIOUS_TAG}" "${class}"; then
      echo "[deploy] ${switch%%:*} must stay off until the image to return to (${PREVIOUS_TAG}) also knows it" >&2
      return 1
    fi
  done
}

launch_gate_allows() {
  local tag="$1" label
  label="$(timeout -k 2 10 docker image inspect --format "{{index .Config.Labels \"${LAUNCH_GATE_LABEL}\"}}" \
    "${ECR_REPOSITORY_URI}:${tag}" 2>/dev/null)" || label=""
  if [ "${label}" != "${LAUNCH_GATE_VALUE}" ]; then
    echo "[deploy] ${tag} cannot enforce the external launch gates" >&2
    return 1
  fi
}

db_split_allows() {
  local tag="$1" label
  label="$(timeout -k 2 10 docker image inspect --format "{{index .Config.Labels \"${DB_SPLIT_LABEL}\"}}" \
    "${ECR_REPOSITORY_URI}:${tag}" 2>/dev/null)" || label=""
  if [ "${label}" != "${DB_SPLIT_VALUE}" ]; then
    echo "[deploy] ${tag} cannot run the separated member and operator database runtimes" >&2
    return 1
  fi
}

runtime_schema_through() {
  local label
  if ! label="$(timeout -k 2 10 docker image inspect --format '{{index .Config.Labels "agency.sairo.runtime-schema-through"}}' \
    "${ECR_REPOSITORY_URI}:$1" 2>/dev/null)"; then
    echo "[deploy] the runtime schema version of $1 could not be read" >&2
    return 1
  fi
  if [[ "${label}" =~ ^[1-9][0-9]{0,3}$ ]]; then
    printf '%s\n' "${label}"
  else
    printf '0\n'
  fi
}

runtime_schema_allows() {
  local floor through
  if [ ! -f "${RUNTIME_SCHEMA_FLOOR_FILE}" ]; then
    return 0
  fi
  floor="$(cat "${RUNTIME_SCHEMA_FLOOR_FILE}")" || return 1
  through="${TARGET_SCHEMA}"
  if [ "$1" != "${IMAGE_TAG}" ]; then
    through="$(runtime_schema_through "$1")" || return 1
  fi
  if ! [[ "${floor}" =~ ^[1-9][0-9]{0,3}$ ]] || [ "${through}" -lt "${floor}" ]; then
    echo "[deploy] $1 cannot serve the database runtime schema required by this deployment" >&2
    return 1
  fi
}

refuse_disabled_api_with_live_slots() {
  local status running port answer
  if [ ! -f "${API_DISABLED_FILE}" ] || [ "${SPLIT_ACTIVE}" != "true" ]; then
    return 0
  fi
  for status in running paused restarting; do
    running="$(compose_run ps --all --status "${status}" -q \
      "${SLOT_PRIMARY_SERVICE}" "${SLOT_ALT_SERVICE}" "${OPS_SERVICE}" "${OPS_ALT_SERVICE}")" || return 1
    if [ -n "${running}" ]; then
      echo "[deploy] old API runtime slots are still running while ${API_DISABLED_FILE} exists; this deployment would stop every one of them" >&2
      return 1
    fi
  done
  for port in "${SLOT_PRIMARY_PORT}" "${SLOT_ALT_PORT}" "${OPS_PORT}" "${OPS_ALT_PORT}"; do
    status=0
    answer="$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' --max-time 5 \
      "http://127.0.0.1:${port}/actuator/health/readiness" 2>/dev/null)" || status=$?
    if [ "${answer}" != "000" ] || { [ "${status}" -ne 0 ] && [ "${status}" -ne 7 ]; }; then
      echo "[deploy] port ${port} still answers while ${API_DISABLED_FILE} exists; this deployment would stop every API instance" >&2
      return 1
    fi
  done
}

wait_for_exports() {
  local waited=0 started="${SECONDS}" state
  while :; do
    if ! state="$(DB_QUERY_LIMIT_SECONDS="${WAIT_QUERY_LIMIT_SECONDS}" db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}" <<'SQL'
SELECT 'exports:' || count(*) || ':' || COALESCE(ceil(extract(epoch FROM now() - min(created_at)) / 60)::int, 0)
  FROM public.export_job WHERE status = 'PENDING';
SQL
    )"; then
      state=""
    fi
    waited="$(longer_wait "${waited}" "${started}")"
    if [ "${state}" = "exports:0:0" ]; then
      return 0
    fi
    if [[ ! "${state}" =~ ^exports:[0-9]+:[0-9]+$ ]]; then
      echo "[deploy] running exports could not be checked" >&2
      return 1
    fi
    if [ "${waited}" -ge "${EXPORT_WAIT_SECONDS}" ]; then
      echo "[deploy] exports are still being generated after ${waited}s (${state}, count and oldest minutes)" >&2
      return 1
    fi
    sleep 5
    waited=$((waited + 5))
  done
}

sync_path() {
  sync "$1" 2>/dev/null || sync
}

SCHEMA_RISES=false
prepare_runtime_schema_transition() {
  local planned current running pending status container guard listed="" member operator
  runtime_schema_allows "${IMAGE_TAG}" || return 1
  planned="${TARGET_SCHEMA}"
  if [ "${planned}" -gt 0 ] && [ "${SAIRO_SSM_RUNTIME_SCHEMA_GUARD:-}" != "1" ]; then
    echo "[deploy] this runtime schema upgrade requires the default SSM installer with runtime schema protection" >&2
    return 1
  fi
  if [ "${SPLIT_FLOW}" != "split" ]; then
    [ "${planned}" -eq 0 ] && return 0
    echo "[deploy] this runtime schema upgrade requires separated database roles" >&2
    return 1
  fi
  current="$(db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}" <<'SQL'
SELECT COALESCE(max(version::int), 0) FROM public.flyway_schema_history
  WHERE success AND version ~ '^[0-9]+$';
SQL
  )" || return 1
  if ! [[ "${current}" =~ ^(0|[1-9][0-9]{0,3})$ ]]; then
    echo "[deploy] the current Flyway version is unverified" >&2
    return 1
  fi
  if [ "${planned}" -eq 0 ] && [ "${current}" -lt 66 ]; then
    return 0
  fi
  if [ "${current}" -gt "${planned}" ]; then
    echo "[deploy] the current Flyway version exceeds the target runtime coverage" >&2
    return 1
  fi
  if [ "${current}" -lt 66 ] && [ "${planned}" -ge 66 ]; then
    if [ ! -f "${API_DISABLED_FILE}" ]; then
      echo "[deploy] stop all older API slots and enable migration-only mode before crossing Flyway V66" >&2
      return 1
    fi
    for status in running paused restarting; do
      running="$(compose_run ps --all --status "${status}" -q \
        "${SLOT_PRIMARY_SERVICE}" "${SLOT_ALT_SERVICE}" "${OPS_SERVICE}" "${OPS_ALT_SERVICE}")" || return 1
      if [ -n "${running}" ]; then
        echo "[deploy] old API runtime slots are still running, paused or restarting; migration was not started" >&2
        return 1
      fi
    done
  fi
  if [ "${planned}" -gt "${current}" ] && [ "${planned}" -gt "${TERMS_NOTICE_GUARD_FROM}" ]; then
    for status in running paused restarting; do
      running="$(compose_run ps --all --status "${status}" -q \
        "${SLOT_PRIMARY_SERVICE}" "${SLOT_ALT_SERVICE}" "${OPS_SERVICE}" "${OPS_ALT_SERVICE}")" || return 1
      listed="${listed} ${running//$'\n'/ } "
      while IFS= read -r container; do
        [ -n "${container}" ] || continue
        guard="$(timeout -k 2 10 docker inspect --format '{{index .Config.Labels "agency.sairo.tos-1-2-notice-guard"}}' \
          "${container}")" || return 1
        if [ "${guard}" != "true" ]; then
          echo "[deploy] every existing API slot needs the terms 1.2 notice guard before this Flyway upgrade" >&2
          return 1
        fi
      done <<<"${running}"
    done
    read -r member operator _ <<<"${CONFIRMED_PAIR}"
    if [ -n "${CONFIRMED_PAIR}" ] && { [[ "${listed}" != *" ${member} "* ]] || [[ "${listed}" != *" ${operator} "* ]]; }; then
      echo "[deploy] the existing API slots could not be listed, their terms 1.2 notice guard is unknown" >&2
      return 1
    fi
  fi
  if [ "${planned}" -gt "${current}" ]; then
    SCHEMA_RISES=true
  fi
  if [ "${SCHEMA_RISES}" = "true" ] && [ "${ROUTE_BROKEN}" = "true" ] && [ ! -f "${API_DISABLED_FILE}" ]; then
    echo "[deploy] the routed instances do not answer or run different images, repair them before the database is changed" >&2
    return 1
  fi
  if [ "${SCHEMA_RISES}" = "true" ] && [ "${current}" -ge 66 ]; then
    wait_for_exports || return 1
    if split_overlap_requested && ! payment_switch_ready; then
      return 1
    fi
  fi
  if [ "${SCHEMA_RISES}" = "true" ] && split_overlap_requested && [ ! -f "${API_DISABLED_FILE}" ]; then
    status=0
    confirmed_pair_unchanged || status=$?
    if [ "${status}" -eq 2 ]; then
      echo "[deploy] the routed instances could not be read after the waits, the database is not changed" >&2
      return 1
    elif [ "${status}" -ne 0 ]; then
      echo "[deploy] the routed instances changed or are not healthy after the waits, repair them before the database is changed" >&2
      return 1
    fi
  fi
  if [ "${planned}" -ge 115 ] && [ "${current}" -lt "${planned}" ] &&
      [ "${RESUME_V115_GRANTS:-false}" = "false" ]; then
    pending="$(mktemp "${PENDING_SPLIT_SCHEMA_FILE}.XXXXXX")" || return 1
    printf '%s %s %s\n' "${current}" "${planned}" "${IMAGE_TAG}" > "${pending}" && sync_path "${pending}" &&
      mv -f "${pending}" "${PENDING_SPLIT_SCHEMA_FILE}" || return 1
  fi
  pending="$(mktemp "${RUNTIME_SCHEMA_FLOOR_FILE}.XXXXXX")" || return 1
  printf '%s\n' "${planned}" > "${pending}" && sync_path "${pending}" && mv -f "${pending}" "${RUNTIME_SCHEMA_FLOOR_FILE}" \
    && sync_path "${COMPOSE_DIR}"
}

db_split_query() {
  local username="$1" password="$2"
  shift 2
  PGHOST="${DB_HOST}" PGPORT="${DB_PORT}" PGDATABASE="${DB_NAME}" PGUSER="${username}" PGPASSWORD="${password}" \
    PGSSLMODE=require PGCONNECT_TIMEOUT=10 \
    timeout -k 5s "${DB_QUERY_LIMIT_SECONDS:-90}s" docker run --rm -i \
      -e PGHOST -e PGPORT -e PGDATABASE -e PGUSER -e PGPASSWORD -e PGSSLMODE -e PGCONNECT_TIMEOUT \
      "${DB_CHECK_IMAGE}" psql -X -qAt -v ON_ERROR_STOP=1 "$@" -f -
}

DB_SPLIT_ROLE_CHECK_SQL=$(cat <<'SQL'
SELECT current_user = :'role' AND session_user = :'role'
   AND r.rolcanlogin AND NOT r.rolsuper AND NOT r.rolcreatedb AND NOT r.rolcreaterole
   AND NOT r.rolreplication AND NOT r.rolbypassrls
   AND NOT EXISTS (SELECT FROM pg_auth_members m WHERE m.member = r.oid)
   AND NOT EXISTS (SELECT FROM pg_class c WHERE c.relowner = r.oid)
   AND NOT EXISTS (SELECT FROM pg_proc p WHERE p.proowner = r.oid)
   AND NOT EXISTS (SELECT FROM pg_namespace n WHERE n.nspowner = r.oid)
   AND NOT EXISTS (SELECT FROM pg_database d WHERE d.datdba = r.oid)
   AND NOT has_database_privilege('public', current_database(), 'CREATE,TEMP')
   AND NOT has_schema_privilege('public', 'public', 'CREATE')
   AND NOT has_database_privilege(current_database(), 'CREATE,TEMP')
   AND NOT has_schema_privilege('public', 'CREATE')
   AND has_table_privilege('public.office', 'SELECT')
   AND has_table_privilege('public.operator_invitation', 'SELECT') = :operator
   AND has_table_privilege('public.password_reset_token', 'SELECT') <> :operator
   AND NOT has_table_privilege('public.flyway_schema_history', 'SELECT')
   AND (:operator OR COALESCE(has_function_privilege(
     to_regprocedure('public.sairo_lock_promotion_campaign(bigint)'), 'EXECUTE'), false))
   AND (to_regclass('public.operator_trusted_device') IS NULL OR
     has_table_privilege(to_regclass('public.operator_trusted_device'), 'SELECT') = :operator)
FROM pg_roles r WHERE r.rolname = current_user;
SQL
)

DB_SPLIT_COVERAGE_SQL=$(cat <<'SQL'
SELECT COALESCE(substring(obj_description('public.flyway_schema_history'::regclass, 'pg_class')
         FROM '^sairo-split-grants-through=([0-9]+)$')::int, -1)
   = (SELECT COALESCE(max(version::int), 0) FROM public.flyway_schema_history
      WHERE success AND version ~ '^[0-9]+$')
   AND NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success);
SQL
)

db_split_coverage() {
  local result
  result=$(db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}" <<<"${DB_SPLIT_COVERAGE_SQL}") || result=""
  if [ "${result}" != "t" ]; then
    if [ "${1:-}" != "quiet" ]; then
      echo "[deploy] the runtime grants do not cover every applied migration; run deploy/db-runtime/split-apply.sh apply first" >&2
    fi
    return 1
  fi
}

run_reviewed_split() (
  local bundle_dir image_container=""
  bundle_dir="$(mktemp -d)" || exit 1
  trap 'if [ -n "${image_container}" ]; then docker rm "${image_container}" >/dev/null 2>&1 || true; fi
        rm -rf -- "${bundle_dir}"' EXIT
  image_container="$(docker create --network none "${ECR_REPOSITORY_URI}:${IMAGE_TAG}")" || exit 1
  docker cp "${image_container}:/app/runtime-grants/." "${bundle_dir}" || exit 1
  PGHOST="${DB_HOST}" PGPORT="${DB_PORT}" PGDATABASE="${DB_NAME}" PGSSLMODE=require \
    SAIRO_DB_MIGRATOR_USER="${DB_MIGRATOR_USERNAME}" \
    SAIRO_DB_MIGRATOR_PASSWORD="${SPLIT_MIGRATOR_PASSWORD}" \
    timeout -k 10s 600s bash "${bundle_dir}/split-apply.sh" "$@"
)

reviewed_resume_number() {
  [[ "$1" =~ ^[1-9][0-9]{2,3}$ ]] && [ "$1" -ge 115 ] || return 1
  case "$1" in 129 | 155 | 164) return 1 ;; esac
}

db_split_can_resume_v115() {
  local result target floor starting=-1 minimum=115 recorded_target recorded_tag extra
  [ "${SAIRO_SSM_RUNTIME_SCHEMA_GUARD:-}" = "1" ] || return 1
  target="${TARGET_SCHEMA}"
  reviewed_resume_number "${target}" || return 1
  [ -f "${RUNTIME_SCHEMA_FLOOR_FILE}" ] || return 1
  floor="$(cat "${RUNTIME_SCHEMA_FLOOR_FILE}")" || return 1
  reviewed_resume_number "${floor}" || return 1
  if [ "${target}" -ge 146 ]; then
    # Only the recorded expansion for the very same image is resumable.
    [ "${floor}" = "${target}" ] && [ -f "${PENDING_SPLIT_SCHEMA_FILE}" ] \
      && [ ! -L "${PENDING_SPLIT_SCHEMA_FILE}" ] || return 1
    read -r starting extra < "${PENDING_SPLIT_SCHEMA_FILE}" || return 1
    [[ "${starting}" =~ ^[1-9][0-9]{2,3}$ ]] && [ "${starting}" -ge 132 ] || return 1
    printf '%s %s %s\n' "${starting}" "${target}" "${IMAGE_TAG}" \
      | cmp -s - "${PENDING_SPLIT_SCHEMA_FILE}" || return 1
  fi
  [ "${floor}" -le "${target}" ] || return 1
  if [ -e "${PENDING_SPLIT_SCHEMA_FILE}" ]; then
    read -r starting recorded_target recorded_tag extra < "${PENDING_SPLIT_SCHEMA_FILE}" || return 1
    [[ "${starting}" =~ ^[1-9][0-9]{1,3}$ ]] || return 1
    [ "${starting}" -ge 52 ] && [ "${starting}" -lt "${target}" ] || return 1
    [ "${recorded_target}" = "${target}" ] && [ "${recorded_tag}" = "${IMAGE_TAG}" ] &&
      [ -z "${extra:-}" ] || return 1
    minimum=$((starting + 1))
  fi
  result="$(db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}" <<SQL
WITH applied AS (
  SELECT max(version::int) AS version FROM public.flyway_schema_history
  WHERE success AND version ~ '^[0-9]+$'
), coverage AS (
  SELECT coalesce(substring(obj_description('public.flyway_schema_history'::regclass, 'pg_class')
         FROM '^sairo-split-grants-through=([0-9]+)$')::int, -1) AS version
)
SELECT applied.version BETWEEN ${minimum} AND ${target}
   AND coverage.version BETWEEN 52 AND applied.version - 1
   AND (${starting} < 0 OR coverage.version = ${starting})
   AND NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success)
   AND (applied.version < 115 OR to_regclass('public.customer_exact_phone_pair') IS NOT NULL)
FROM applied CROSS JOIN coverage;
SQL
  )" || return 1
  [ "${result}" = "t" ]
}

db_split_preflight() {
  local result
  echo "[deploy] checking the database prerequisites of the separated runtimes"
  if ! timeout -k 5s 300s docker pull -q "${DB_CHECK_IMAGE}" >/dev/null 2>&1; then
    echo "[deploy] could not pull the database check image" >&2
    return 1
  fi
  if [ "${SPLIT_ACTIVE}" = "true" ] && split_overlap_requested && ! connection_limits_allow; then
    return 1
  fi
  result=$(db_split_query "${DB_MEMBER_USERNAME}" "${DB_MEMBER_PASSWORD}" \
    -v role=sairo_member_runtime -v operator=false <<<"${DB_SPLIT_ROLE_CHECK_SQL}") || result=""
  if [ "${result}" != "t" ]; then
    echo "[deploy] sairo_member_runtime failed the login, attribute, PUBLIC privilege or grant check" >&2
    return 1
  fi
  result=$(db_split_query "${DB_OPERATOR_USERNAME}" "${DB_OPERATOR_PASSWORD}" \
    -v role=sairo_operator_runtime -v operator=true <<<"${DB_SPLIT_ROLE_CHECK_SQL}") || result=""
  if [ "${result}" != "t" ]; then
    echo "[deploy] sairo_operator_runtime failed the login, attribute, PUBLIC privilege or grant check" >&2
    return 1
  fi
}

run_migration() {
  local tag="$1"
  local status=0 leftover container
  local -a migration_env=()
  if [ "${SPLIT_FLOW}" = "split" ] && [ "${TARGET_SCHEMA}" -ge 115 ]; then
    migration_env=(-e "SPRING_FLYWAY_INIT_SQLS=SET lock_timeout = '3s'; SET statement_timeout = '900s'; SET sairo.defer_customer_phone_pair_backfill = 'on'")
  fi
  echo "[deploy] running migration for ${tag}"
  IMAGE_TAG="${tag}" ECR_REPOSITORY_URI="${ECR_REPOSITORY_URI}" \
    timeout -k 60s "${MIGRATION_LIMIT_SECONDS}s" \
    docker compose -f "${COMPOSE_FILE}" --project-directory "${COMPOSE_DIR}" run --rm "${migration_env[@]}" migrate \
    || status=$?
  if [ "${status}" -ne 0 ]; then
    leftover="$(docker ps -q --filter label=com.docker.compose.service=migrate 2>/dev/null || true)"
    if [ -n "${leftover}" ]; then
      echo "[deploy] stopping the unfinished migration, its open transaction rolls back" >&2
      while IFS= read -r container; do
        docker stop -t 30 "${container}" >/dev/null 2>&1 \
          || echo "[deploy] ACTION REQUIRED: migration container ${container} may still be running" >&2
      done <<<"${leftover}"
    fi
  fi
  return "${status}"
}

compose_run() {
  IMAGE_TAG="${IMAGE_TAG}" ECR_REPOSITORY_URI="${ECR_REPOSITORY_URI}" \
    timeout -k 5 30 docker compose -f "${COMPOSE_FILE}" --project-directory "${COMPOSE_DIR}" "$@"
}

deploy_tag() {
  local tag="$1"
  local service="$2" status=0
  echo "[deploy] pulling ${tag} for ${service}"
  IMAGE_TAG="${tag}" ECR_REPOSITORY_URI="${ECR_REPOSITORY_URI}" \
    timeout -k 5s 600s docker compose -f "${COMPOSE_FILE}" --project-directory "${COMPOSE_DIR}" pull "${service}"
  if [ "${tag}" = "${IMAGE_TAG}" ] && ! require_change_window $((HEALTH_WAIT_SECONDS + 120)) "starting ${service}"; then
    return 1
  fi
  echo "[deploy] starting ${tag} as ${service}"
  IMAGE_TAG="${tag}" ECR_REPOSITORY_URI="${ECR_REPOSITORY_URI}" \
    timeout -k 5 "${START_COMMAND_SECONDS}" docker compose -f "${COMPOSE_FILE}" --project-directory "${COMPOSE_DIR}" up -d "${service}" \
    || status=$?
  if { [ "${status}" -eq 124 ] || [ "${status}" -eq 137 ]; } && [ "${SPLIT_FLOW}" = "split" ]; then
    PAIR_UNREAD=true
    echo "[deploy] ACTION REQUIRED: the start of ${service} was not confirmed in ${START_COMMAND_SECONDS}s and may still finish, no instance is stopped" >&2
  fi
  return "${status}"
}

SPLIT_RELEASE_DIGEST=""
VERIFIED_RUNTIME_DIGEST=""
RUNTIME_UNREAD=false
PAIR_UNREAD=false

report_runtime() {
  VERIFIED_RUNTIME_DIGEST=""
  RUNTIME_UNREAD=false
  local container_id image_id expected_id actual_image expected_image image_digest java_release
  expected_image="${ECR_REPOSITORY_URI}:${IMAGE_TAG}"
  container_id="$(
    IMAGE_TAG="${IMAGE_TAG}" ECR_REPOSITORY_URI="${ECR_REPOSITORY_URI}" \
      timeout -k 5s 15s docker compose -f "${COMPOSE_FILE}" --project-directory "${COMPOSE_DIR}" ps -q "$1" 2>/dev/null
  )" || { RUNTIME_UNREAD=true; container_id=""; }
  if [ -z "${container_id}" ]; then
    echo "[deploy] runtime identity unavailable: no container ID for $1"
    return
  fi
  actual_image="$(timeout -k 5s 15s docker inspect --format '{{.Config.Image}}|' "${container_id}" 2>/dev/null)" || { RUNTIME_UNREAD=true; actual_image=""; }
  image_id="$(timeout -k 5s 15s docker inspect --format '{{.Image}}' "${container_id}" 2>/dev/null)" || { RUNTIME_UNREAD=true; image_id=""; }
  expected_id="$(timeout -k 5s 15s docker image inspect --format '{{.Id}}' "${expected_image}" 2>/dev/null)" || { RUNTIME_UNREAD=true; expected_id=""; }
  if ! [[ "${actual_image}" == *"|" && "${image_id}" =~ ^sha256:[0-9a-f]{64}$ && "${expected_id}" =~ ^sha256:[0-9a-f]{64}$ ]]; then
    RUNTIME_UNREAD=true
  fi
  actual_image="${actual_image%|}"
  image_digest="$(timeout -k 5s 15s docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "${expected_image}" 2>/dev/null)" \
    || { RUNTIME_UNREAD=true; image_digest=""; }
  image_digest="$(awk -v prefix="${ECR_REPOSITORY_URI}@sha256:" 'index($0, prefix) == 1 { print; exit }' <<<"${image_digest}")"
  if [ "${actual_image}" != "${expected_image}" ] || [ -z "${image_id}" ] \
    || [ "${image_id}" != "${expected_id}" ]; then
    echo "[deploy] runtime identity UNVERIFIED: container image differs from requested tag"
    return
  fi
  echo "[deploy] runtime image ID: ${image_id}"
  echo "[deploy] runtime image digest: ${image_digest:-unavailable}"
  java_release="$(timeout -k 5s 15s docker exec "${container_id}" cat /opt/java/openjdk/release 2>/dev/null)" \
    || { RUNTIME_UNREAD=true; java_release=""; }
  java_release="$(grep -E '^(IMPLEMENTOR|JAVA_RUNTIME_VERSION|JAVA_VERSION)=' <<<"${java_release}" || true)"
  if [ -z "${java_release}" ]; then
    echo "[deploy] runtime JVM release metadata unavailable"
    return
  fi
  printf '%s\n' "${java_release}" | sed 's/^/[deploy] runtime JVM: /'
  if [ -z "${image_digest}" ] \
    || ! grep -Fqx 'IMPLEMENTOR="Eclipse Adoptium"' <<<"${java_release}" \
    || ! grep -Fqx 'JAVA_RUNTIME_VERSION="21.0.13.1+2-LTS"' <<<"${java_release}"; then
    echo "[deploy] runtime identity UNVERIFIED: digest or patched JVM metadata is missing"
    return
  fi
  VERIFIED_RUNTIME_DIGEST="${image_digest##*@}"
  echo "[deploy] runtime identity VERIFIED for requested image and patched JVM"
}

# Both live routes must serve the same immutable build. A health probe alone
# cannot distinguish a stale container or a tag resolved to different images.
verify_split_slot() {
  local service="$1" phase="$2"
  report_runtime "${service}" || return 1
  if [ "${RUNTIME_UNREAD}" = "true" ]; then
    PAIR_UNREAD=true
    echo "[deploy] ACTION REQUIRED: ${service} could not be read for ${phase}, no instance is stopped" >&2
    return 2
  fi
  if [[ ! "${VERIFIED_RUNTIME_DIGEST}" =~ ^sha256:[a-f0-9]{64}$ ]] \
    || { [ -n "${SPLIT_RELEASE_DIGEST}" ] && [ "${VERIFIED_RUNTIME_DIGEST}" != "${SPLIT_RELEASE_DIGEST}" ]; }; then
    echo "[deploy] refusing ${phase}: ${service} runtime identity missing or inconsistent" >&2
    return 1
  fi
  SPLIT_RELEASE_DIGEST="${VERIFIED_RUNTIME_DIGEST}"
  echo "[deploy] verified ${phase} ${service} ${IMAGE_TAG} ${SPLIT_RELEASE_DIGEST}"
}

verify_switch_pair() {
  verify_split_slot "${TARGET_SERVICE}" member-ready \
    && verify_split_slot "${OPS_TARGET_SERVICE}" operator-live \
    && check_slot_health "${OPS_TARGET_PORT}" /actuator/health/readiness \
    && probe_slot "${OPS_TARGET_PORT}" /api/ops/me 401
}

# Only reports healthy once the slot's own port answers both the aggregate
# health and the readiness probe on HEALTH_STABLE_PASSES consecutive checks, so
# an instance that answers once and then drops out again is not promoted.
HEALTH_STABLE_PASSES=3
check_slot_health() {
  local port="$1" path="$2" result
  result="$(curl -fsS --max-time 5 --noproxy '*' --max-filesize 32768 \
    -w '\n%{response_code}' "http://127.0.0.1:${port}${path}" 2>/dev/null)" || return 1
  [[ "${result}" == *$'\n200' ]] || return 1
  jq -se 'length == 1 and .[0].status == "UP"' \
    >/dev/null 2>&1 <<<"${result%$'\n200'}" || return 1
}

WATCHED_PORTS=""
LIVE_FAILED=false
instance_gone() {
  local code status=0
  code="$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' --max-time 5 \
    "http://127.0.0.1:$1/actuator/health/readiness" 2>/dev/null)" || status=$?
  [ "${code:-000}" = "000" ] && { [ "${status}" -eq 7 ] || [ "${status}" -eq 52 ] || [ "${status}" -eq 56 ]; }
}

watched_instances_answer() {
  local port
  for port in ${WATCHED_PORTS}; do
    if ! check_slot_health "${port}" /actuator/health/readiness; then
      echo "[deploy] the new instance on port ${port} is not ready, the previous one is not stopped" >&2
      return 1
    fi
  done
}

live_instance_failed() {
  local port misses
  [ -n "${WATCHED_PORTS}" ] || return 1
  [ "${LIVE_FAILED}" != "true" ] || return 0
  for port in ${WATCHED_PORTS}; do
    misses=0
    while instance_gone "${port}"; do
      misses=$((misses + 1))
      if [ "${misses}" -ge 3 ]; then
        LIVE_FAILED=true
        echo "[deploy] the new instance on port ${port} stopped answering after it received requests" >&2
        return 0
      fi
      sleep 2
    done
  done
  return 1
}

watched_sleep() {
  local left="$1" part
  while [ "${left}" -gt 0 ]; do
    if live_instance_failed; then
      return 1
    fi
    part=$((left < 5 ? left : 5))
    sleep "${part}"
    left=$((left - part))
  done
}

wait_for_healthy() {
  local port="$1"
  local passes=0 deadline=$((SECONDS + HEALTH_WAIT_SECONDS + 15))
  for _ in $(seq 1 "${HEALTH_ATTEMPTS}"); do
    if [ "${SECONDS}" -ge "${deadline}" ] || live_instance_failed; then
      return 1
    fi
    if check_slot_health "${port}" /actuator/health \
      && check_slot_health "${port}" /actuator/health/readiness; then
      passes=$((passes + 1))
      if [ "${passes}" -ge "${HEALTH_STABLE_PASSES}" ]; then
        return 0
      fi
    else
      passes=0
    fi
    sleep "${HEALTH_INTERVAL_SECONDS}"
  done
  return 1
}

probe_slot() {
  local port="$1" path="$2" expected="$3" code
  code="$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' --max-time 10 "http://127.0.0.1:${port}${path}" 2>/dev/null)" || return 1
  if [ "${code}" != "${expected}" ]; then
    echo "[deploy] port ${port} answered ${code:-nothing} for ${path}, ${expected} expected" >&2
    return 1
  fi
}

member_slot_ready() {
  wait_for_healthy "$1" && probe_slot "$1" /api/me 401
}

operator_slot_ready() {
  wait_for_healthy "$1" && probe_slot "$1" /api/ops/me 401
}

established_connections() {
  local listing
  listing="$(ss -Htn state established dst "127.0.0.1:$1" 2>/dev/null)" || return 1
  grep -c . <<<"${listing}" || true
}

old_nginx_workers() {
  { grep -las '^nginx: worker process is shutting down' "${PROC_DIR}"/[0-9]*/cmdline 2>/dev/null || true; } | wc -l | tr -d ' '
}

drain_connections() {
  local port="$1" waited=0 started active workers limit settled=false
  watched_sleep "${DRAIN_SECONDS}" || return 1
  started="${SECONDS}"
  while :; do
    if live_instance_failed; then
      return 1
    fi
    if ! active="$(established_connections "${port}")"; then
      echo "[deploy] open connections to port ${port} could not be checked" >&2
      return 1
    fi
    workers="$(old_nginx_workers)"
    if [ "${active}" = "0" ] && [ "${workers}" = "0" ]; then
      if [ "${settled}" = "true" ]; then
        return 0
      fi
      watched_sleep "${REQUEST_SETTLE_SECONDS}" || return 1
      settled=true
      continue
    fi
    settled=false
    limit="${DRAIN_MAX_SECONDS}"
    if [ "${active}" = "0" ]; then
      limit="${OLD_WORKER_MAX_SECONDS}"
    fi
    waited="$(longer_wait "${waited}" "${started}")"
    if [ "${waited}" -ge "${limit}" ]; then
      echo "[deploy] ${active} connections to port ${port} and ${workers} nginx workers of an earlier route remain after ${waited}s" >&2
      return 1
    fi
    sleep 1
    waited=$((waited + 1))
  done
}

port_can_stop() {
  watched_instances_answer && route_serves_without "$1" 1 && [ "$(old_nginx_workers)" = "0" ] \
    && [ "$(established_connections "$1")" = "0" ]
}

sending_payments() {
  cat <<'SQL'
((SELECT count(*) FROM pg_locks l JOIN pg_stat_activity s ON s.pid = l.pid
   WHERE l.locktype = 'advisory' AND l.granted AND l.mode = 'ShareLock'
     AND s.application_name = 'sairo-payment-send-lock') +
 (SELECT count(*) FROM public.billing_charge_attempt a
   WHERE a.result = 'PROCESSING' AND a.attempted_at >= now() - interval '5 minutes') +
 (SELECT count(*) FROM public.refund_request f
   WHERE f.status = 'PROCESSING' AND f.pg_requested_at >= now() - interval '5 minutes') +
 (SELECT count(*) FROM public.system_job_run j
   WHERE j.job_name = 'import-support-payment' AND j.status = 'RUNNING'
     AND j.started_at >= now() - interval '70 minutes'))
SQL
}

work_query() {
  cat <<SQL
SELECT 'imports:' || (SELECT count(*) FROM public.import_batch b
         WHERE b.status = 'EXECUTING'
           AND (b.updated_at >= now() - interval '60 minutes'
             OR EXISTS (SELECT 1 FROM public.import_row_result r
                         WHERE r.batch_id = b.id AND r.updated_at >= now() - interval '60 minutes'))) ||
       ';locks:' || (SELECT count(*) FROM public.shedlock l
         WHERE l.locked_by IN ($1)
           AND (l.lock_until > timezone('utc', now())
             OR (l.name = 'billing-cycle' AND l.lock_until - l.locked_at >= interval '29 minutes'
               AND l.lock_until > timezone('utc', now()) - interval '60 minutes'))) ||
       ';charges:' || $(sending_payments);
SQL
}

longer_wait() {
  local elapsed=$((SECONDS - $2))
  if [ "${elapsed}" -gt "$1" ]; then echo "${elapsed}"; else echo "$1"; fi
}

payment_switch_ready() {
  local waited=0 started="${SECONDS}" state
  while :; do
    if live_instance_failed; then
      return 1
    fi
    if ! state="$(DB_QUERY_LIMIT_SECONDS="${WAIT_QUERY_LIMIT_SECONDS}" db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}" <<SQL
SELECT CASE WHEN $(sending_payments) > 0 THEN 'payment-gate:busy' ELSE 'payment-gate:idle' END;
SQL
    )"; then
      state=""
    fi
    waited="$(longer_wait "${waited}" "${started}")"
    case "${state}" in
      payment-gate:idle) return 0 ;;
      payment-gate:busy) ;;
      *)
        echo "[deploy] payment state is unavailable, refusing route change" >&2
        return 1
        ;;
    esac
    if [ "${waited}" -ge "${PAYMENT_SWITCH_WAIT_SECONDS}" ]; then
      echo "[deploy] a payment is still being sent after ${waited}s, refusing route change" >&2
      return 1
    fi
    sleep 5
    waited=$((waited + 5))
  done
}

connection_limits_allow() {
  local limits
  limits="$(DB_QUERY_LIMIT_SECONDS="${WAIT_QUERY_LIMIT_SECONDS}" db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}" <<'SQL'
SELECT 'connection-limits:' || COALESCE(max(rolconnlimit) FILTER (WHERE rolname = 'sairo_member_runtime'), 0) ||
       ':' || COALESCE(max(rolconnlimit) FILTER (WHERE rolname = 'sairo_operator_runtime'), 0)
  FROM pg_roles;
SQL
  )" || limits=""
  if [[ ! "${limits}" =~ ^connection-limits:(-?[0-9]+):(-?[0-9]+)$ ]]; then
    echo "[deploy] the database connection limits of the runtime roles could not be checked" >&2
    return 1
  fi
  if { [ "${BASH_REMATCH[1]}" -ge 0 ] && [ "${BASH_REMATCH[1]}" -lt "${MEMBER_PAIR_CONNECTIONS}" ]; } \
    || { [ "${BASH_REMATCH[2]}" -ge 0 ] && [ "${BASH_REMATCH[2]}" -lt "${OPERATOR_PAIR_CONNECTIONS}" ]; }; then
    echo "[deploy] ACTION REQUIRED: raise the limits first with ALTER ROLE sairo_member_runtime CONNECTION LIMIT 35 and ALTER ROLE sairo_operator_runtime CONNECTION LIMIT 25" >&2
    echo "[deploy] two instances need ${MEMBER_PAIR_CONNECTIONS} member and ${OPERATOR_PAIR_CONNECTIONS} operator database connections, the role limits are ${BASH_REMATCH[1]} and ${BASH_REMATCH[2]}" >&2
    return 1
  fi
}

wait_for_connections() {
  local role="$1" need="$2" waited=0 started="${SECONDS}" state
  while :; do
    if live_instance_failed; then
      return 1
    fi
    if ! state="$(DB_QUERY_LIMIT_SECONDS="${WAIT_QUERY_LIMIT_SECONDS}" db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}" <<SQL
SELECT 'free-connections:' || CASE WHEN r.rolconnlimit < 0 THEN 1000
         ELSE greatest(r.rolconnlimit - (SELECT count(*) FROM pg_stat_activity a WHERE a.usesysid = r.oid), 0) END
  FROM pg_roles r WHERE r.rolname = '${role}';
SQL
    )"; then
      state=""
    fi
    waited="$(longer_wait "${waited}" "${started}")"
    if [[ ! "${state}" =~ ^free-connections:([0-9]+)$ ]]; then
      echo "[deploy] free database connections of ${role} could not be checked" >&2
      return 1
    fi
    if [ "${BASH_REMATCH[1]}" -ge "${need}" ]; then
      return 0
    fi
    if [ "${waited}" -ge "${CONNECTION_WAIT_SECONDS}" ]; then
      echo "[deploy] ${role} has ${BASH_REMATCH[1]} free database connections after ${waited}s, a second instance needs ${need}" >&2
      return 1
    fi
    sleep 5
    waited=$((waited + 5))
  done
}

billing_cycle_state() {
  DB_QUERY_LIMIT_SECONDS="${WAIT_QUERY_LIMIT_SECONDS}" db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}" <<'SQL'
SELECT 'billing-cycle:' || COALESCE((SELECT CASE
         WHEN l.lock_until > timezone('utc', now())
           THEN 'running:' || ceil(extract(epoch FROM l.lock_until - timezone('utc', now())))::int
         WHEN l.lock_until - l.locked_at >= interval '29 minutes'
           AND l.lock_until > timezone('utc', now()) - interval '60 minutes' THEN 'overrun'
         ELSE 'idle' END
  FROM public.shedlock l WHERE l.name = 'billing-cycle'), 'idle');
SQL
}

wait_for_billing_cycle() {
  local waited=0 started="${SECONDS}" state
  while :; do
    state="$(billing_cycle_state)" || state=""
    waited="$(longer_wait "${waited}" "${started}")"
    case "${state}" in
      billing-cycle:idle) return 0 ;;
      billing-cycle:running:* | billing-cycle:overrun) ;;
      *)
        echo "[deploy] the previous billing cycle could not be checked" >&2
        return 1
        ;;
    esac
    if [ "${waited}" -ge "${BILLING_CYCLE_WAIT_SECONDS}" ]; then
      echo "[deploy] the previous billing cycle has not ended after ${waited}s (${state})" >&2
      return 1
    fi
    sleep 5
    waited=$((waited + 5))
  done
}

running_work() {
  work_query "$1" | DB_QUERY_LIMIT_SECONDS="${WAIT_QUERY_LIMIT_SECONDS}" db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}"
}

wait_until_stopped() {
  local started="$2" left
  for _ in $(seq 1 "$((STOP_CONFIRM_SECONDS / 3))"); do
    left="$(slot_container "$1")" || return 1
    if [ -z "${left}" ] || [ $((SECONDS - started)) -ge "${STOP_CONFIRM_SECONDS}" ]; then
      break
    fi
    sleep 3
  done
  echo "${left}"
}

# Scheduled jobs, imports, charges and refunds each commit a row before their
# work starts. Holding these tables from the last idle check until the container
# is gone leaves no moment in which the instance being stopped can start one.
# Transactions already open when the hold begins must end first, otherwise the
# hold is released and tried again. No row changes, and the hold ends with this
# connection if the script dies.
stop_without_new_jobs() {
  local service="$1" hosts="$2" port="${3:-}" answer="" opened="" remaining="" held="" left="" status=1 asked fence_pid fence_in fence_out
  trap '' PIPE
  coproc WORK_FENCE { DB_QUERY_LIMIT_SECONDS=420 db_split_query "${DB_MIGRATOR_USERNAME}" "${SPLIT_MIGRATOR_PASSWORD}"; }
  fence_pid="${WORK_FENCE_PID}"
  exec {fence_out}<&"${WORK_FENCE[0]}" {fence_in}>&"${WORK_FENCE[1]}"
  eval "exec ${WORK_FENCE[1]}>&-"
  { {
    echo "BEGIN; SET LOCAL idle_in_transaction_session_timeout = '200s'; SET LOCAL statement_timeout = '30s'; LOCK TABLE public.shedlock, public.import_batch, public.billing_charge_attempt, public.refund_request, public.system_job_run IN SHARE ROW EXCLUSIVE MODE NOWAIT;"
    work_query "${hosts}"
    echo "SELECT 'opened:' || COALESCE(string_agg(quote_literal(l.virtualtransaction), ','), quote_literal('none')) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid WHERE l.locktype = 'virtualxid' AND l.granted AND a.datname = current_database() AND a.usename NOT IN (session_user, 'rdsadmin');"
  } >&"${fence_in}"; } 2>/dev/null || true
  read -r -t 45 answer <&"${fence_out}" || answer=""
  read -r -t 15 opened <&"${fence_out}" || opened=""
  if [ "${answer}" = "${IDLE_WORK}" ] && [[ "${opened}" =~ ^opened:([0-9a-z/\',]+)$ ]]; then
    sleep "${OPEN_TRANSACTION_SECONDS}"
    { echo "SELECT 'remaining:' || count(*) FROM pg_locks WHERE locktype = 'virtualxid' AND granted AND virtualtransaction IN (${BASH_REMATCH[1]});" >&"${fence_in}"; } 2>/dev/null || true
    read -r -t 15 remaining <&"${fence_out}" || remaining=""
  fi
  if [ "${remaining}" = "remaining:0" ] && { [ -z "${port}" ] || port_can_stop "${port}"; }; then
    { echo "SELECT 'held';" >&"${fence_in}"; } 2>/dev/null || true
    read -r -t 15 held <&"${fence_out}" || held=""
  fi
  if [ "${held}" = "held" ] && [ "${NGINX_UNCERTAIN}" = "true" ]; then
    stop_service "${service}" || status=2
  elif [ "${held}" = "held" ]; then
    asked="${SECONDS}"
    stop_service "${service}" || left="$(wait_until_stopped "${service}" "${asked}")" || left=unknown
    { echo "SELECT 'held';" >&"${fence_in}"; } 2>/dev/null || true
    read -r -t 15 held <&"${fence_out}" || held=""
    status=0
    if [ "${left}" = "unknown" ]; then
      status=3
      echo "[deploy] ACTION REQUIRED: the stop of ${service} could not be confirmed, check its state and its last jobs" >&2
    elif [ "${held}" != "held" ]; then
      status=3
      echo "[deploy] ACTION REQUIRED: the scheduled job hold ended before ${service} stopped, check its last jobs" >&2
    elif [ -n "${left}" ]; then
      status=3
    fi
  fi
  exec {fence_in}>&- {fence_out}<&-
  wait "${fence_pid}" 2>/dev/null || true
  trap - PIPE
  return "${status}"
}


drain_work_and_stop() {
  local service="$1" containers="$2" purpose="$3" port="${4:-}" waited=0 started="${SECONDS}" outcome answer first=true container host hosts=""
  while IFS= read -r container; do
    [ -n "${container}" ] || continue
    host="$(timeout -k 2 10 docker inspect --format '{{.Config.Hostname}}|' "${container}")" || return 1
    if ! [[ "${host}" =~ ^[A-Za-z0-9._-]+\|$ ]]; then
      echo "[deploy] the host name of ${service} could not be read" >&2
      return 1
    fi
    hosts="${hosts:+${hosts},}'${host%|}'"
  done <<<"${containers}"
  while :; do
    if live_instance_failed; then
      return 1
    fi
    answer="$(running_work "${hosts}")" || answer=""
    if [[ ! "${answer}" =~ ^imports:[0-9]+\;locks:[0-9]+\;charges:[0-9]+$ ]]; then
      echo "[deploy] running imports, scheduled jobs and charges could not be checked" >&2
      return 1
    fi
    if [ "${answer}" = "${IDLE_WORK}" ]; then
      if ! require_change_window 240 "stopping ${service} (${purpose})"; then
        return 1
      fi
      outcome=0
      stop_without_new_jobs "${service}" "${hosts}" "${port}" || outcome=$?
      if [ "${outcome}" -ne 1 ]; then
        return "${outcome}"
      fi
    fi
    if [ "${first}" = "true" ]; then
      echo "[deploy] waiting for running imports, scheduled jobs and charges to finish"
      first=false
    fi
    waited="$(longer_wait "${waited}" "${started}")"
    if [ "${waited}" -ge "${WORK_DRAIN_SECONDS}" ]; then
      echo "[deploy] running imports, scheduled jobs or charges remain after ${waited}s" >&2
      return 1
    fi
    sleep 5
    waited=$((waited + 5))
  done
}

STOPPED_UNPROTECTED=false
retire_service() {
  local port="$1" service="$2" purpose="${3:-release}" containers outcome
  if [ "${NGINX_UNCERTAIN}" != "true" ] && [ "${PAIR_UNREAD}" != "true" ] \
    && containers="$(compose_run ps --status running --status restarting --status paused -q "${service}")"; then
    if [ -z "${containers}" ]; then
      return 0
    fi
    if route_serves_without "${port}" 3 && drain_connections "${port}"; then
      outcome=0
      drain_work_and_stop "${service}" "${containers}" "${purpose}" "${port}" || outcome=$?
      if [ "${outcome}" -eq 0 ]; then
        return 0
      fi
      if [ "${outcome}" -eq 3 ]; then
        STOPPED_UNPROTECTED=true
        if containers="$(slot_container "${service}")" && [ -z "${containers}" ]; then
          echo "[deploy] ACTION REQUIRED: ${service} is stopped but was not protected until it ended" >&2
        else
          echo "[deploy] ACTION REQUIRED: ${service} was asked to stop and may still end without protection" >&2
        fi
        return 3
      fi
    fi
  fi
  echo "[deploy] ACTION REQUIRED: ${service} is left running; stop it once it has no traffic and no running work" >&2
  return 1
}

stop_service() {
  if [ "${NGINX_UNCERTAIN}" = "true" ]; then
    echo "[deploy] ACTION REQUIRED: the live nginx route is not confirmed, $* left running" >&2
    return 1
  fi
  IMAGE_TAG="${IMAGE_TAG}" ECR_REPOSITORY_URI="${ECR_REPOSITORY_URI}" \
    timeout -k 5 "${STOP_COMMAND_SECONDS}" docker compose -f "${COMPOSE_FILE}" --project-directory "${COMPOSE_DIR}" stop "$@"
}

service_for_port() {
  if [ "$1" = "${SLOT_ALT_PORT}" ]; then
    echo "${SLOT_ALT_SERVICE}"
  else
    echo "${SLOT_PRIMARY_SERVICE}"
  fi
}

operator_for_port() {
  if [ "$1" = "${OPS_ALT_PORT}" ]; then
    echo "${OPS_ALT_SERVICE}"
  else
    echo "${OPS_SERVICE}"
  fi
}

other_port() {
  if [ "$1" = "${SLOT_ALT_PORT}" ]; then
    echo "${SLOT_PRIMARY_PORT}"
  else
    echo "${SLOT_ALT_PORT}"
  fi
}

available_memory_mb() {
  local available
  available="$(awk '/^MemAvailable:/ && $2 ~ /^[0-9]+$/ && $3 == "kB" {print int($2 / 1024)}' "${MEMINFO_FILE}" 2>/dev/null)" \
    || available=""
  echo "${available}"
}

# ---- nginx upstream management ------------------------------------------------
# Every nginx change is validated with `nginx -t` before the reload and is
# restored automatically when validation, the reload or the post-reload probe
# fails. None of these functions may fail a deploy by themselves.

nginx_reload() {
  if command -v systemctl >/dev/null 2>&1; then
    timeout -k 5s 30s systemctl reload nginx
  else
    timeout -k 5s 30s nginx -s reload
  fi
}

render_upstream_conf() {
  local port="$1"
  local state="${2:-}"
  NGINX_REVISION=$((NGINX_REVISION + 1))
  cat <<EOF
# Managed by deploy.sh from the Sairo-BE repository. Do not edit by hand.
# sairo_api points at the live api slot. The backup server below only answers
# when that slot refuses connections, so a deploy gap is a retryable 503.
upstream sairo_api {
    server 127.0.0.1:${port} max_fails=0${state:+ ${state}};
    server 127.0.0.1:${MAINTENANCE_PORT} backup;
}

server {
    listen 127.0.0.1:${MAINTENANCE_PORT};
    access_log off;

    location = /route {
        default_type text/plain;
        return 200 "route-${IMAGE_TAG:0:12}-${port}-${OPS_ROUTE_PORT}-${NGINX_REVISION}";
    }

    location / {
        default_type application/json;
        add_header Retry-After 5 always;
        add_header Cache-Control "no-store" always;
        return 503 '{"code":"SERVICE_UNAVAILABLE","message":"서버를 업데이트하는 중입니다. 잠시 후 다시 시도해 주세요."}';
    }
}
EOF
}

nginx_current_port() {
  sed -n 's/^[[:space:]]*server 127\.0\.0\.1:\([0-9][0-9]*\) max_fails=0\( down\)\{0,1\};.*/\1/p' \
    "${NGINX_UPSTREAM_CONF}" 2>/dev/null | head -n 1
}

nginx_current_ops_port() {
  sed -n '/upstream sairo_ops/,/}/s/^[[:space:]]*server 127\.0\.0\.1:\([0-9][0-9]*\) max_fails=0\( down\)\{0,1\};.*/\1/p' \
    "${NGINX_ROUTE_CONF}" 2>/dev/null | head -n 1
}

nginx_open_port() {
  sed -n '/upstream '"$1"' /,/}/s/^[[:space:]]*server 127\.0\.0\.1:\([0-9][0-9]*\) max_fails=0;.*/\1/p' \
    "$2" 2>/dev/null | head -n 1
}

nginx_route_marker() {
  sed -n 's/^ *return 200 "\(route-[0-9a-z-]*\)";$/\1/p' "${NGINX_UPSTREAM_CONF}" 2>/dev/null || true
}

route_serves_without() {
  local stopping="$1" attempts="$2" marker running member operator=""
  marker="$(nginx_route_marker)"
  if [ -n "${marker}" ]; then
    running="$(curl -s --max-time 3 "http://127.0.0.1:${MAINTENANCE_PORT}/route" 2>/dev/null)" || running=""
    if [ -z "${running}" ]; then
      echo "[deploy] the running nginx route could not be read" >&2
      return 2
    elif [ "${running}" != "${marker}" ]; then
      echo "[deploy] the running nginx route differs from its configuration" >&2
      return 1
    fi
  elif [ "${SPLIT_ACTIVE}" = "true" ] || [ "${FIRST_SPLIT_COMMITTED}" = "true" ]; then
    echo "[deploy] the route marker could not be read from the nginx configuration" >&2
    return 2
  fi
  if [ -z "$(nginx_current_port || true)" ]; then
    echo "[deploy] the live member port could not be read from nginx" >&2
    return 2
  fi
  member="$(nginx_open_port sairo_api "${NGINX_UPSTREAM_CONF}" || true)"
  if [ -f "${NGINX_ROUTE_CONF}" ]; then
    operator="$(nginx_open_port sairo_ops "${NGINX_ROUTE_CONF}" || true)"
    if [ -z "$(nginx_current_ops_port || true)" ]; then
      echo "[deploy] the live operator port could not be read from nginx" >&2
      return 2
    fi
  elif [ "${SPLIT_FLOW}" = "split" ] && [ "${FIRST_SPLIT}" != "true" ]; then
    echo "[deploy] the operator route file is missing" >&2
    return 2
  fi
  if [ "${member}" = "${stopping}" ] || [ "${operator}" = "${stopping}" ]; then
    echo "[deploy] nginx still routes to port ${stopping}" >&2
    return 1
  fi
  if [ "${ROUTE_BROKEN}" = "true" ]; then
    return 0
  fi
  while :; do
    if { [ -z "${member}" ] || { check_slot_health "${member}" /actuator/health/readiness && probe_slot "${member}" /api/me 401; }; } \
      && { [ -z "${operator}" ] || { check_slot_health "${operator}" /actuator/health/readiness && probe_slot "${operator}" /api/ops/me 401; }; }; then
      return 0
    fi
    attempts=$((attempts - 1))
    if [ "${attempts}" -le 0 ]; then
      echo "[deploy] a routed instance does not answer, port ${stopping} is kept" >&2
      return 1
    fi
    sleep 2
  done
}

nginx_file_complete() {
  [ "$(tail -n 1 "$1" 2>/dev/null)" = "}" ] \
    && grep -qE "^[[:space:]]*server 127\.0\.0\.1:$2 max_fails=0( down)?;" "$1"
}

install_nginx_file() {
  local source="$1" target temp
  target="$(readlink -f "$2")" || return 1
  temp="$(mktemp "${target%/*}/.${target##*/}.XXXXXX")" || return 1
  if cp -p "${source}" "${temp}" && { sync "${temp}" 2>/dev/null || sync; } && mv -f "${temp}" "${target}"; then
    sync "${target%/*}" 2>/dev/null || true
    return 0
  fi
  rm -f "${temp}"
  return 1
}

keep_nginx_files() {
  mkdir -p "${NGINX_LAST_GOOD_DIR}" \
    && install_nginx_file "${NGINX_UPSTREAM_CONF}" "${NGINX_LAST_GOOD_DIR}/upstream" \
    && install_nginx_file "${NGINX_ROUTE_CONF}" "${NGINX_LAST_GOOD_DIR}/route"
}

recover_nginx_files() {
  local kept_member kept_operator running
  rm -f "${NGINX_UPSTREAM_CONF%/*}"/.sairo-api-*.conf.??????
  if [ ! -f "${NGINX_LAST_GOOD_DIR}/upstream" ] || [ ! -f "${NGINX_LAST_GOOD_DIR}/route" ]; then
    return 0
  fi
  if nginx_file_complete "${NGINX_UPSTREAM_CONF}" '[0-9]+' && nginx_file_complete "${NGINX_ROUTE_CONF}" '[0-9]+'; then
    return 0
  fi
  kept_member="$(nginx_open_port sairo_api "${NGINX_LAST_GOOD_DIR}/upstream" || true)"
  kept_operator="$(nginx_open_port sairo_ops "${NGINX_LAST_GOOD_DIR}/route" || true)"
  if ! nginx_file_complete "${NGINX_LAST_GOOD_DIR}/upstream" "${kept_member:-none}" \
    || ! nginx_file_complete "${NGINX_LAST_GOOD_DIR}/route" "${kept_operator:-none}"; then
    echo "[deploy] ACTION REQUIRED: the nginx route files and their kept copies are both incomplete" >&2
    return 1
  fi
  running="$(curl -s --max-time 3 "http://127.0.0.1:${MAINTENANCE_PORT}/route" 2>/dev/null || true)"
  if [ -n "${running}" ] && [[ ! "${running}" =~ ^route-[0-9a-f]{12}-${kept_member}-${kept_operator}-[0-9]+$ ]]; then
    echo "[deploy] ACTION REQUIRED: the nginx route files are incomplete and nginx runs another route than the kept copies" >&2
    return 1
  fi
  require_change_window 300 "restoring the nginx route files" || return 1
  echo "[deploy] the nginx route files are incomplete, restoring the last confirmed ones" >&2
  install_nginx_file "${NGINX_LAST_GOOD_DIR}/upstream" "${NGINX_UPSTREAM_CONF}" \
    && install_nginx_file "${NGINX_LAST_GOOD_DIR}/route" "${NGINX_ROUTE_CONF}"
}

nginx_routing_ready() {
  [ -f "${NGINX_UPSTREAM_CONF}" ] \
    && grep -rqE 'proxy_pass[[:space:]]+http://(sairo_api|[$]sairo_upstream)' "${NGINX_DIR}" 2>/dev/null
}

# Succeeds only when nginx accepts the config, reloads, and the backup
# listener of the freshly loaded config answers 503.
nginx_time_left() {
  local now
  [ "${MAINTENANCE_ACTIVE}" != "true" ] || return 0
  now="$(date -u +%s)" || return 1
  now=$((now + CLOCK_AHEAD_SECONDS))
  if [ "$((25200 - (now + 32400) % 86400))" -lt "$1" ] || [ "$((1799618400 - now))" -lt "$1" ]; then
    echo "[deploy] less than $1s left in the production change window, nginx is not changed" >&2
    return 1
  fi
}

NGINX_RELOADED=false
ROUTE_BROKEN=false
nginx_validate_and_reload() {
  timeout -k 5s 20s nginx -t >/dev/null 2>&1 || return 1
  nginx_time_left "${NGINX_RELOAD_SECONDS}" || return 1
  NGINX_RELOADED=true
  nginx_reload >/dev/null 2>&1 || return 1
  # During a graceful reload different workers can still answer on the
  # old route. A single hit on the new marker is not a settled handoff.
  local code expected stable=0
  expected="$(nginx_route_marker)"
  if [ -z "${expected}" ] && [ "${SPLIT_ACTIVE}" = "true" ]; then
    echo "[deploy] the route marker could not be read from the nginx configuration" >&2
    return 1
  fi
  for _ in 1 2 3 4 5; do
    code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 \
      "http://127.0.0.1:${MAINTENANCE_PORT}/" 2>/dev/null || true)
    if [ "${code}" = "503" ] && { [ -z "${expected}" ] \
      || [ "$(curl -s --max-time 3 "http://127.0.0.1:${MAINTENANCE_PORT}/route" 2>/dev/null || true)" = "${expected}" ]; }; then
      stable=$((stable + 1))
      if [ "${stable}" -ge 3 ]; then
        NGINX_UNCERTAIN=false
        return 0
      fi
    else
      stable=0
    fi
    sleep 1
  done
  return 1
}

nginx_switch_port() {
  local port="$1"
  local state="${2:-}"
  local saved
  # Called inside `if`, where `set -e` does not apply: check each step.
  saved=$(mktemp "${COMPOSE_DIR}/sairo-api-upstream.conf.XXXXXX") || return 1
  if ! cp -p "${NGINX_UPSTREAM_CONF}" "${saved}"; then
    rm -f "${saved}"
    return 1
  fi
  if { render_upstream_conf "${port}" "${state}" > "${saved}.next" \
    && nginx_file_complete "${saved}.next" "${port}" \
    && chmod 644 "${saved}.next" \
    && install_nginx_file "${saved}.next" "${NGINX_UPSTREAM_CONF}" \
    && nginx_validate_and_reload; }; then
    rm -f "${saved}" "${saved}.next"
    return 0
  fi
  rm -f "${saved}.next"
  echo "[deploy] nginx did not accept the switch to port ${port}, restoring the previous upstream" >&2
  if ! install_nginx_file "${saved}" "${NGINX_UPSTREAM_CONF}"; then
    NGINX_UNCERTAIN=true
    echo "[deploy] ACTION REQUIRED: the previous nginx upstream could not be restored, it is kept in ${saved}" >&2
    return 1
  fi
  rm -f "${saved}"
  if ! nginx_validate_and_reload; then
    NGINX_UNCERTAIN=true
    echo "[deploy] ACTION REQUIRED: nginx could not be confirmed on the restored upstream, check it manually" >&2
  fi
  return 1
}

render_route_conf() {
  local state="${1:-}"
  cat <<'EOF'
map "$request_method:$uri" $sairo_upstream {
    ~^[^:]+:/api/ops(?:/|$)  sairo_ops;
    "POST:/api/archive-grants"  sairo_ops;
    default  sairo_api;
}

EOF
  cat <<EOF
upstream sairo_ops {
    server 127.0.0.1:${OPS_ROUTE_PORT} max_fails=0${state:+ ${state}};
    server 127.0.0.1:${MAINTENANCE_PORT} backup;
}
EOF
}

nginx_site_files() {
  grep -rlE 'proxy_pass[[:space:]]+http://(sairo_api|[$]sairo_upstream)' "${NGINX_DIR}" 2>/dev/null \
    | grep -vxF -e "${NGINX_UPSTREAM_CONF}" -e "${NGINX_ROUTE_CONF}" || true
}

nginx_apply() {
  local port="$1" state="$2" ops_state="$3" routing="$4"
  local saved file index=0 applied=true tab=$'\t' saved_index saved_file
  local files=()
  while IFS= read -r file; do
    if [ -n "${file}" ]; then
      files+=("${file}")
    fi
  done < <(nginx_site_files)
  if [ "${#files[@]}" -eq 0 ] || [ ! -f "${NGINX_UPSTREAM_CONF}" ]; then
    echo "[deploy] no nginx proxy_pass to the managed upstream found" >&2
    return 1
  fi
  if [ "${routing}" = "split" ] \
    && grep -qE 'proxy_pass[[:space:]]+http://(sairo_api|[$]sairo_upstream)[^;[:space:]]' "${files[@]}"; then
    echo "[deploy] an nginx proxy_pass to the managed upstream carries a URI, path routing is refused" >&2
    return 1
  fi
  NGINX_RELOADED=false
  saved=$(mktemp -d "${COMPOSE_DIR}/nginx-routing.XXXXXX") || return 1
  if ! cp -p "${NGINX_UPSTREAM_CONF}" "${saved}/upstream" || ! : > "${saved}/manifest"; then
    rm -rf "${saved}"
    return 1
  fi
  if [ -f "${NGINX_ROUTE_CONF}" ] && ! cp -p "${NGINX_ROUTE_CONF}" "${saved}/route"; then
    rm -rf "${saved}"
    return 1
  fi
  for file in "${files[@]}"; do
    if ! cp -p "${file}" "${saved}/${index}"; then
      rm -rf "${saved}"
      return 1
    fi
    printf '%s\t%s\n' "${index}" "${file}" >> "${saved}/manifest"
    index=$((index + 1))
  done
  { render_upstream_conf "${port}" "${state}" > "${saved}/next-upstream" \
    && nginx_file_complete "${saved}/next-upstream" "${port}" \
    && chmod 644 "${saved}/next-upstream"; } || applied=false
  if [ "${routing}" = "split" ]; then
    { render_route_conf "${ops_state}" > "${saved}/next-route" \
      && nginx_file_complete "${saved}/next-route" "${OPS_ROUTE_PORT}" \
      && chmod 644 "${saved}/next-route"; } || applied=false
  fi
  if [ "${applied}" = "true" ] && ! nginx_time_left "${NGINX_CHANGE_SECONDS}"; then
    rm -rf "${saved}"
    return 1
  fi
  if [ "${applied}" = "true" ]; then
    install_nginx_file "${saved}/next-upstream" "${NGINX_UPSTREAM_CONF}" || applied=false
  fi
  if [ "${applied}" = "true" ] && [ "${routing}" = "split" ]; then
    install_nginx_file "${saved}/next-route" "${NGINX_ROUTE_CONF}" || applied=false
    for file in "${files[@]}"; do
      sed -i -E "s#(proxy_pass[[:space:]]+http://)sairo_api([[:space:]]*;)#\\1\$sairo_upstream\\2#" "${file}" || applied=false
    done
  elif [ "${applied}" = "true" ]; then
    rm -f "${NGINX_ROUTE_CONF}" || applied=false
    for file in "${files[@]}"; do
      sed -i -E 's#(proxy_pass[[:space:]]+http://)[$]sairo_upstream([[:space:]]*;)#\1sairo_api\2#' "${file}" || applied=false
    done
  fi
  if [ "${applied}" = "true" ] && nginx_validate_and_reload; then
    rm -rf "${saved}"
    if [ "${routing}" != "split" ]; then
      rm -rf "${NGINX_LAST_GOOD_DIR}"
    elif ! keep_nginx_files; then
      echo "[deploy] WARNING: the confirmed nginx route files could not be kept in ${NGINX_LAST_GOOD_DIR}" >&2
    fi
    return 0
  fi
  echo "[deploy] nginx did not accept the ${routing} routing change, restoring the previous configuration" >&2
  applied=true
  install_nginx_file "${saved}/upstream" "${NGINX_UPSTREAM_CONF}" || applied=false
  if [ -f "${saved}/route" ]; then
    install_nginx_file "${saved}/route" "${NGINX_ROUTE_CONF}" || applied=false
  else
    rm -f "${NGINX_ROUTE_CONF}" || applied=false
  fi
  while IFS="${tab}" read -r saved_index saved_file; do
    cmp -s "${saved}/${saved_index}" "${saved_file}" \
      || install_nginx_file "${saved}/${saved_index}" "${saved_file}" || applied=false
  done < "${saved}/manifest"
  if [ "${applied}" != "true" ]; then
    NGINX_UNCERTAIN=true
    echo "[deploy] ACTION REQUIRED: the previous nginx configuration could not be restored, it is kept in ${saved}" >&2
    return 1
  fi
  rm -rf "${saved}"
  if [ "${NGINX_RELOADED}" != "true" ] && ! nginx_time_left $((NGINX_RELOAD_SECONDS + 25)); then
    echo "[deploy] nginx was not reloaded and its files are the previous ones again" >&2
  elif ! nginx_validate_and_reload; then
    NGINX_UNCERTAIN=true
    echo "[deploy] ACTION REQUIRED: nginx could not be confirmed on the restored configuration, check it manually" >&2
  fi
  return 1
}

# One-time (idempotent) switch of the existing `proxy_pass http://127.0.0.1:8080`
# lines to the managed upstream. Only touches files that match exactly, keeps
# a copy of each, and puts everything back if nginx rejects the result.
nginx_bootstrap() {
  if ! command -v nginx >/dev/null 2>&1 || [ ! -d "${NGINX_DIR}" ]; then
    echo "[deploy] nginx not found, skipping nginx upstream management"
    return 1
  fi
  if nginx_routing_ready; then
    return 0
  fi
  if [ -f "${ZERO_DOWNTIME_DISABLED_FILE}" ]; then
    echo "[deploy] ${ZERO_DOWNTIME_DISABLED_FILE} exists, nginx upstream management is off"
    return 1
  fi
  local files=() file
  while IFS= read -r file; do
    if [ -n "${file}" ] && [ "${file}" != "${NGINX_UPSTREAM_CONF}" ]; then
      files+=("${file}")
    fi
  done < <(grep -rlE 'proxy_pass[[:space:]]+http://(127\.0\.0\.1|localhost):8080' "${NGINX_DIR}" 2>/dev/null || true)
  if [ "${#files[@]}" -eq 0 ]; then
    echo "[deploy] no nginx proxy_pass to 127.0.0.1:8080 found, skipping nginx upstream management" >&2
    return 1
  fi
  for file in "${files[@]}"; do
    # The upstream name changes the default Host header, so only rewrite files
    # that set it explicitly.
    if ! grep -qE 'proxy_set_header[[:space:]]+Host[[:space:]]' "${file}"; then
      echo "[deploy] ${file} does not set the Host header explicitly, skipping nginx upstream management" >&2
      return 1
    fi
  done

  local backup_dir index=0
  backup_dir="${NGINX_BACKUP_ROOT}/$(date -u +%Y%m%dT%H%M%SZ)"
  # This function runs inside an `if`, where `set -e` does not apply, so every
  # step that matters checks its own result.
  if ! mkdir -p "${backup_dir}" || ! : > "${backup_dir}/manifest"; then
    echo "[deploy] could not create ${backup_dir}, skipping nginx upstream management" >&2
    return 1
  fi
  for file in "${files[@]}"; do
    if ! cp -p "${file}" "${backup_dir}/${index}"; then
      echo "[deploy] could not back up ${file}, skipping nginx upstream management" >&2
      return 1
    fi
    printf '%s\t%s\n' "${index}" "${file}" >> "${backup_dir}/manifest"
    index=$((index + 1))
  done

  echo "[deploy] pointing nginx at the managed sairo_api upstream, originals saved in ${backup_dir}"
  local tab=$'\t' saved_index saved_file applied=true restored=true
  for file in "${files[@]}"; do
    sed -i -E 's#(proxy_pass[[:space:]]+http://)(127\.0\.0\.1|localhost):8080#\1sairo_api#' "${file}" \
      || applied=false
  done
  if [ "${applied}" = "true" ]; then
    { render_upstream_conf "${SLOT_PRIMARY_PORT}" > "${NGINX_UPSTREAM_CONF}" \
      && chmod 644 "${NGINX_UPSTREAM_CONF}" \
      && nginx_validate_and_reload; } && return 0
  fi

  echo "[deploy] nginx rejected the upstream change, restoring the previous configuration" >&2
  while IFS="${tab}" read -r saved_index saved_file; do
    cp -p "${backup_dir}/${saved_index}" "${saved_file}" || restored=false
  done < "${backup_dir}/manifest"
  rm -f "${NGINX_UPSTREAM_CONF}" || restored=false
  if [ "${restored}" != "true" ] || ! { nginx -t >/dev/null 2>&1 && nginx_reload >/dev/null 2>&1; }; then
    NGINX_UNCERTAIN=true
    echo "[deploy] ACTION REQUIRED: nginx could not be reloaded with the restored configuration, check it manually" >&2
  fi
  return 1
}

# While the live slot is recreated in place, its published port accepts a
# connection before the application listens and then resets it. nginx retries
# such a failure on the backup only for requests it may safely repeat, so a
# POST would end as a 502. Marking the slot `down` for the duration sends every
# request to the backup, which answers the retryable 503 for all methods.
MAINTENANCE_ACTIVE=false

enter_maintenance() {
  if nginx_switch_port "$1" down; then
    MAINTENANCE_ACTIVE=true
    echo "[deploy] nginx answers 503 with Retry-After while the api is recreated"
  else
    echo "[deploy] could not enable the maintenance answer in nginx" >&2
    return 1
  fi
}

leave_maintenance() {
  [ "${MAINTENANCE_ACTIVE}" = "true" ] || return 0
  for _ in 1 2 3; do
    if nginx_switch_port "$1"; then
      MAINTENANCE_ACTIVE=false
      echo "[deploy] nginx routes to port $1 again"
      return 0
    fi
    sleep 1
  done
  echo "[deploy] WARNING: nginx still answers the maintenance 503, deploy again or restore ${NGINX_UPSTREAM_CONF} by hand" >&2
  return 0
}

if ! recover_nginx_files; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current api containers untouched" >&2
  exit 1
fi
SPLIT_ACTIVE=false
if [ -f "${NGINX_ROUTE_CONF}" ]; then
  SPLIT_ACTIVE=true
elif [ -d "${NGINX_DIR}" ]; then
  status=0
  grep -rqE 'proxy_pass[[:space:]]+http://[$]sairo_upstream' "${NGINX_DIR}" 2>/dev/null || status=$?
  if [ "${status}" -ne 1 ]; then
    echo "[deploy] refusing ${IMAGE_TAG} before migration: nginx sites use the split route or could not be read, and ${NGINX_ROUTE_CONF} is missing without a kept copy" >&2
    exit 1
  fi
fi
if [ "${SAIRO_DB_RUNTIME_SPLIT}" = "true" ] && [ "${SPLIT_ACTIVE}" != "true" ] \
  && ! grep -rqE 'proxy_pass[[:space:]]+http://(sairo_api|127\.0\.0\.1:8080|localhost:8080)' "${NGINX_DIR}" 2>/dev/null \
  && { [ -e "${LAST_GOOD_FILE}" ] || [ -e "${VERIFIED_GOOD_FILE}" ] || [ -e "${RUNTIME_SCHEMA_FLOOR_FILE}" ] \
    || [ -n "$(timeout -k 2 10 docker ps -q 2>/dev/null || echo unread)" ]; }; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration: the nginx sites in ${NGINX_DIR} could not be found on a server that already runs releases" >&2
  exit 1
fi
SPLIT_FLOW="none"
if [ "${SAIRO_DB_RUNTIME_SPLIT}" = "true" ]; then
  SPLIT_FLOW="split"
elif [ "${SPLIT_ACTIVE}" = "true" ]; then
  SPLIT_FLOW="unsplit"
fi
FIRST_SPLIT=false
FIRST_SPLIT_COMMITTED=false
FIRST_SPLIT_ABANDONED=false
if [ "${SPLIT_FLOW}" = "split" ] && [ "${SPLIT_ACTIVE}" != "true" ]; then
  FIRST_SPLIT=true
fi
OPS_SWITCHED=false
CONFIRMED_ROUTE=""
CONFIRMED_PAIR=""
OPS_ACTIVE_PORT="${OPS_PORT}"
OPS_ACTIVE_SERVICE="${OPS_SERVICE}"
OPS_TARGET_PORT="${OPS_PORT}"
OPS_TARGET_SERVICE="${OPS_SERVICE}"

split_overlap_requested() {
  [ "${SPLIT_FLOW}" = "split" ] && [ "${SPLIT_ACTIVE}" = "true" ] \
    && [ "${DEPLOY_MODE}" = "auto" ] && [ ! -f "${ZERO_DOWNTIME_DISABLED_FILE}" ]
}

slot_serves() {
  check_slot_health "$1" /actuator/health/readiness && probe_slot "$1" "$2" 401
}

slot_answers() {
  check_slot_health "$1" /actuator/health && slot_serves "$1" "$2"
}

slot_container() {
  IMAGE_TAG="${IMAGE_TAG}" ECR_REPOSITORY_URI="${ECR_REPOSITORY_URI}" timeout -k 2 10 \
    docker compose -f "${COMPOSE_FILE}" --project-directory "${COMPOSE_DIR}" \
    ps --status running --status restarting --status paused -q "$1"
}

container_image() {
  local image
  [ -n "$1" ] || return 0
  image="$(timeout -k 2 10 docker inspect --format '{{.Config.Image}} {{.Image}}' "$1" 2>/dev/null)" || return 1
  [[ "${image}" =~ ^[^[:space:]]+\ sha256:[0-9a-f]{64}$ ]] && echo "${image}"
}

serving_pair() {
  local member operator member_image operator_image
  if ! member="$(slot_container "$(service_for_port "$1")")" || ! operator="$(slot_container "$(operator_for_port "$2")")" \
    || ! member_image="$(container_image "${member}")" || ! operator_image="$(container_image "${operator}")"; then
    return 2
  fi
  [ -n "${member_image}" ] && [ "${member_image}" = "${operator_image}" ] \
    && [[ "${member} ${operator}" =~ ^[A-Za-z0-9_-]+\ [A-Za-z0-9_-]+$ ]] \
    && slot_answers "$1" /api/me && slot_answers "$2" /api/ops/me && echo "${member} ${operator} ${member_image}"
}

confirmed_pair_unchanged() {
  local serving
  [ -n "${CONFIRMED_PAIR}" ] || return 1
  serving="$(serving_pair "${CONFIRMED_ROUTE%:*}" "${CONFIRMED_ROUTE#*:}")" || return $?
  [ "${serving}" = "${CONFIRMED_PAIR}" ]
}

only_this_release_waits() {
  local waiting="$1" release container image member operator status
  if ! release="$(timeout -k 2 10 docker image inspect --format '{{.Id}}' "${ECR_REPOSITORY_URI}:${IMAGE_TAG}" 2>/dev/null)" \
    || ! [[ "${release}" =~ ^sha256:[0-9a-f]{64}$ ]]; then
    echo "[deploy] the identity of ${IMAGE_TAG} could not be read, no waiting instance is stopped" >&2
    return 1
  fi
  while IFS= read -r container; do
    image="$(container_image "${container}")" || return 1
    [ "${image}" = "${ECR_REPOSITORY_URI}:${IMAGE_TAG} ${release}" ] || return 1
  done <<<"${waiting}"
  for member in "${SLOT_PRIMARY_PORT}" "${SLOT_ALT_PORT}"; do
    for operator in "${OPS_PORT}" "${OPS_ALT_PORT}"; do
      status=0
      serving_pair "${member}" "${operator}" >/dev/null || status=$?
      if [ "${status}" -eq 2 ]; then
        echo "[deploy] the instances on ports ${member} and ${operator} could not be read, no waiting instance is stopped" >&2
      fi
      [ "${status}" -eq 1 ] || return 1
    done
  done
}

new_pair_unread() {
  PAIR_UNREAD=true
  echo "[deploy] ACTION REQUIRED: ${TARGET_SERVICE} and ${OPS_TARGET_SERVICE} could not be read, refusing route change and leaving both running" >&2
}

joint_switch_ready() {
  local pair now status=0
  pair="$(serving_pair "${TARGET_PORT}" "${OPS_TARGET_PORT}")" || status=$?
  if [ "${status}" -eq 2 ]; then
    new_pair_unread
    return 2
  elif [ "${status}" -ne 0 ]; then
    echo "[deploy] the new instances are not one healthy pair, refusing route change" >&2
    return 1
  fi
  for _ in 1 2 3; do
    payment_switch_ready || return 1
    now="$(serving_pair "${TARGET_PORT}" "${OPS_TARGET_PORT}")" || status=$?
    if [ "${status}" -eq 2 ]; then
      new_pair_unread
      return 2
    elif [ "${status}" -ne 0 ] || [ "${now}" != "${pair}" ]; then
      echo "[deploy] the new instances changed or are not healthy after the payment wait, refusing route change" >&2
      return 1
    fi
    if PAYMENT_SWITCH_WAIT_SECONDS=0 payment_switch_ready; then
      return 0
    fi
  done
  return 1
}

record_earlier_pair() {
  local pair="$1" member operator temp
  read -r member operator _ <<<"${pair}"
  temp="$(mktemp "${EARLIER_PAIR_FILE}.XXXXXX")" \
    && printf '%s %s\n' "${member}" "${operator}" > "${temp}" && sync_path "${temp}" \
    && mv -f "${temp}" "${EARLIER_PAIR_FILE}" && sync_path "${COMPOSE_DIR}" && return 0
  echo "[deploy] the serving pair could not be recorded before the switch, ${OPS_ACTIVE_SERVICE} and ${ACTIVE_SERVICE} keep serving" >&2
  return 1
}

instance_meets_schema_floor() {
  local image floor through
  [ -f "${RUNTIME_SCHEMA_FLOOR_FILE}" ] || return 1
  floor="$(cat "${RUNTIME_SCHEMA_FLOOR_FILE}")" && image="$(container_image "$1")" && [ -n "${image}" ] \
    && through="$(timeout -k 2 10 docker image inspect --format '{{index .Config.Labels "agency.sairo.runtime-schema-through"}}' "${image##* }" 2>/dev/null)" \
    && [[ "${floor}" =~ ^[1-9][0-9]{0,3}$ ]] && [[ "${through}" =~ ^[1-9][0-9]{0,3}$ ]] && [ "${through}" -ge "${floor}" ]
}

recorded_slot() {
  local wanted="$1" path="$2" port service container image
  shift 2
  [ -n "${wanted}" ] || return 1
  while [ "$#" -gt 0 ]; do
    port="$1" service="$2"
    shift 2
    container="$(slot_container "${service}")" || return 2
    [ -n "${container}" ] || continue
    image="$(container_image "${container}")" || return 2
    if { [ "${container}" = "${wanted}" ] || [ "${image}" = "${wanted}" ]; } && slot_answers "${port}" "${path}"; then
      echo "${port}"
      return 0
    fi
  done
  return 1
}

split_preflight() {
  local available needed member_port ops_port idle_member="" idle_ops="" idle_ops_port="" leftover good_member="" good_ops=""
  local answering=true member_container operator_container member_image operator_image
  local recorded="" recorded_pair="" earlier_member="" earlier_operator="" wanted status
  if [ "${SPLIT_FLOW}" != "split" ] || [ "${SPLIT_ACTIVE}" != "true" ]; then
    return 0
  fi
  if ! split_overlap_requested; then
    echo "[deploy] an in-place replacement interrupts the live runtimes and is not allowed" >&2
    return 1
  fi
  member_port="$(nginx_current_port || true)"
  ops_port="$(nginx_current_ops_port || true)"
  if [ "${member_port}" = "${SLOT_PRIMARY_PORT}" ] || [ "${member_port}" = "${SLOT_ALT_PORT}" ]; then
    idle_member="$(service_for_port "$(other_port "${member_port}")")"
  fi
  case "${ops_port}" in
    "${OPS_PORT}") idle_ops="${OPS_ALT_SERVICE}" idle_ops_port="${OPS_ALT_PORT}" ;;
    "${OPS_ALT_PORT}") idle_ops="${OPS_SERVICE}" idle_ops_port="${OPS_PORT}" ;;
  esac
  if [ -z "${idle_member}" ] || [ -z "${idle_ops}" ]; then
    echo "[deploy] the live member and operator ports could not be read from nginx" >&2
    return 1
  fi
  slot_serves "${member_port}" /api/me && slot_serves "${ops_port}" /api/ops/me || answering=false
  if ! member_container="$(slot_container "$(service_for_port "${member_port}")")" \
    || ! operator_container="$(slot_container "$(operator_for_port "${ops_port}")")" \
    || ! member_image="$(container_image "${member_container}")" \
    || ! operator_image="$(container_image "${operator_container}")"; then
    echo "[deploy] the images of the routed instances could not be read" >&2
    return 1
  fi
  if [ "${answering}" != "true" ] || [ "${member_image}" != "${operator_image}" ]; then
    leftover="$(compose_run ps --status running --status restarting --status paused -q "${idle_member}" "${idle_ops}")" \
      || return 1
    if [ -n "${leftover}" ]; then
      if [ -n "${ROLLBACK_TAG}" ]; then
        status=0
        recorded="$(timeout -k 2 10 docker image inspect --format '{{.Id}}' "${ECR_REPOSITORY_URI}:${ROLLBACK_TAG}" 2>/dev/null)" || status=$?
        if [ "${status}" -ne 0 ] && [ "${status}" -ne 124 ] && [ "${status}" -ne 137 ]; then
          recorded="$(timeout -k 2 10 docker image ls -q --no-trunc "${ECR_REPOSITORY_URI}:${ROLLBACK_TAG}" 2>/dev/null)" \
            && [ -z "${recorded}" ] && status=0
        elif ! [[ "${recorded}" =~ ^sha256:[0-9a-f]{64}$ ]]; then
          status=1
        fi
        if [ "${status}" -ne 0 ]; then
          echo "[deploy] the identity of ${ROLLBACK_TAG} could not be read, no waiting instance is stopped" >&2
          return 1
        fi
        recorded="${recorded:+${ECR_REPOSITORY_URI}:${ROLLBACK_TAG} ${recorded}}"
      fi
      if [ -f "${EARLIER_PAIR_FILE}" ]; then
        recorded_pair="$(cat "${EARLIER_PAIR_FILE}")" || recorded_pair=""
        if [[ "${recorded_pair}" =~ ^([A-Za-z0-9_-]+)\ ([A-Za-z0-9_-]+)$ ]]; then
          earlier_member="${BASH_REMATCH[1]}" earlier_operator="${BASH_REMATCH[2]}"
          if [ "${PREVIOUS_TAG}" != "${IMAGE_TAG}" ] \
            && ! { instance_meets_schema_floor "${earlier_member}" && instance_meets_schema_floor "${earlier_operator}"; }; then
            echo "[deploy] the pair in ${EARLIER_PAIR_FILE} is not confirmed to support the current database and is not used for ${IMAGE_TAG}" >&2
            earlier_member="" earlier_operator=""
          fi
        else
          echo "[deploy] ${EARLIER_PAIR_FILE} does not name one pair and is not used" >&2
        fi
      fi
      for wanted in "${recorded}|${recorded}" "${earlier_member}|${earlier_operator}"; do
        status=0
        { good_member="$(recorded_slot "${wanted%%|*}" /api/me "${member_port}" "$(service_for_port "${member_port}")" \
            "$(other_port "${member_port}")" "${idle_member}")" \
          && good_ops="$(recorded_slot "${wanted##*|}" /api/ops/me "${ops_port}" "$(operator_for_port "${ops_port}")" \
            "${idle_ops_port}" "${idle_ops}")" \
          && serving_pair "${good_member}" "${good_ops}" >/dev/null; } || status=$?
        if [ "${status}" -eq 0 ]; then
          break
        elif [ "${status}" -eq 2 ]; then
          echo "[deploy] the recorded instances could not be read, no waiting instance is stopped" >&2
          return 1
        fi
        good_member="" good_ops=""
      done
      if [ -n "${good_ops}" ]; then
        echo "[deploy] the routed pair is not complete, returning to the recorded pair on ports ${good_member} and ${good_ops}" >&2
        member_port="${good_member}"
        ops_port="${good_ops}"
        idle_member="$(service_for_port "$(other_port "${member_port}")")"
        idle_ops_port="$((OPS_PORT + OPS_ALT_PORT - ops_port))"
        idle_ops="$(operator_for_port "${idle_ops_port}")"
      elif only_this_release_waits "${leftover}"; then
        ROUTE_BROKEN=true
        echo "[deploy] no complete pair runs and only ${IMAGE_TAG} waits outside the route, it is stopped and both runtimes are started again together" >&2
      else
        echo "[deploy] a routed instance does not answer or the routed images differ while an idle instance runs, the live route is ambiguous" >&2
        return 1
      fi
    else
      ROUTE_BROKEN=true
    fi
  fi
  OPS_ROUTE_PORT="${ops_port}"
  if ! nginx_apply "${member_port}" "" "" split; then
    echo "[deploy] the live nginx route could not be confirmed" >&2
    return 1
  fi
  CONFIRMED_ROUTE="${member_port}:${ops_port}"
  status=0
  CONFIRMED_PAIR="$(serving_pair "${member_port}" "${ops_port}")" || status=$?
  if [ "${status}" -eq 2 ]; then
    echo "[deploy] the routed instances could not be read, no waiting instance is stopped" >&2
    return 1
  fi
  if [ "${status}" -ne 0 ]; then
    CONFIRMED_PAIR=""
  elif [ "${ROUTE_BROKEN}" = "true" ]; then
    ROUTE_BROKEN=false
    echo "[deploy] the routed pair is complete again, the runtimes are replaced one after the other"
  fi
  retire_service "$(other_port "${member_port}")" "${idle_member}" || return $?
  retire_service "${idle_ops_port}" "${idle_ops}" || return $?
  needed=$((OPS_OVERLAP_MIN_AVAILABLE_MB + SPLIT_OVERLAP_MIN_AVAILABLE_MB))
  available="$(available_memory_mb)"
  if [[ ! "${available}" =~ ^[0-9]+$ ]] || [ "${available}" -lt "${needed}" ]; then
    echo "[deploy] ${available:-unknown}MB available, ${needed}MB needed to replace both runtimes without interruption" >&2
    return 1
  fi
  wait_for_connections sairo_operator_runtime "${OPERATOR_START_CONNECTIONS}" \
    && wait_for_connections sairo_member_runtime "${MEMBER_START_CONNECTIONS}"
}

answers_within() {
  local attempts="$1" port="$2" path="$3"
  while ! slot_serves "${port}" "${path}"; do
    attempts=$((attempts - 1))
    [ "${attempts}" -gt 0 ] || return 1
    sleep 3
  done
}

OPERATOR_REVERTED=false
restore_operator_route() {
  [ "${OPS_SWITCHED}" = "true" ] || return 0
  OPS_SWITCHED=false
  WATCHED_PORTS=""
  if ! answers_within 5 "${OPS_ACTIVE_PORT}" /api/ops/me; then
    echo "[deploy] ACTION REQUIRED: ${OPS_ACTIVE_SERVICE} does not answer, the operator paths stay on ${OPS_TARGET_SERVICE}" >&2
    return 0
  fi
  for _ in 1 2 3; do
    if ! require_change_window $((NGINX_CHANGE_SECONDS + 30)) "operator route recovery" return; then
      echo "[deploy] ACTION REQUIRED: the operator paths stay on ${OPS_TARGET_SERVICE}, both operator instances are left running" >&2
      return 0
    fi
    OPS_ROUTE_PORT="${OPS_ACTIVE_PORT}"
    if nginx_apply "${ACTIVE_PORT}" "" "" split; then
      OPERATOR_REVERTED=true
      echo "[deploy] nginx routes the operator paths back to ${OPS_ACTIVE_SERVICE}" >&2
      return 0
    fi
    OPS_ROUTE_PORT="${OPS_TARGET_PORT}"
    sleep 2
  done
  echo "[deploy] ACTION REQUIRED: the operator paths stay on ${OPS_TARGET_SERVICE}, both operator instances are left running" >&2
}

retire_reverted_operator() {
  if [ "${OPERATOR_REVERTED}" = "true" ]; then
    OPERATOR_REVERTED=false
    retire_service "${OPS_TARGET_PORT}" "${OPS_TARGET_SERVICE}" recovery || true
  fi
}

confirm_live_pair() {
  local status
  for _ in 1 2 3; do
    status=0
    { route_serves_without "${ACTIVE_PORT}" 1 && route_serves_without "${OPS_ACTIVE_PORT}" 1; } || status=$?
    if [ "${status}" -eq 0 ] && check_slot_health "${TARGET_PORT}" /actuator/health/readiness \
      && check_slot_health "${OPS_TARGET_PORT}" /actuator/health/readiness; then
      return 0
    fi
    sleep 5
  done
  [ "${status}" -ne 2 ] || return 2
  return 1
}

RETURNED_INCOMPLETE=false
return_to_previous_pair() {
  if ! { answers_within 3 "${ACTIVE_PORT}" /api/me && answers_within 3 "${OPS_ACTIVE_PORT}" /api/ops/me; }; then
    echo "[deploy] ACTION REQUIRED: the new instances failed after the switch and the previous ones do not answer, all of them are left running" >&2
    return 1
  fi
  if ! require_change_window $((NGINX_CHANGE_SECONDS + 30)) "return to the previous pair" return; then
    echo "[deploy] ACTION REQUIRED: the new instances failed after the switch, the change window is over and all of them are left running" >&2
    return 1
  fi
  OPS_ROUTE_PORT="${OPS_ACTIVE_PORT}"
  if ! nginx_apply "${ACTIVE_PORT}" "" "" split; then
    OPS_ROUTE_PORT="${OPS_TARGET_PORT}"
    echo "[deploy] ACTION REQUIRED: the new instances failed after the switch and nginx did not return to the previous ones, all of them are left running" >&2
    return 1
  fi
  echo "[deploy] the new instances failed after the switch, nginx routes every path back to ${ACTIVE_SERVICE} and ${OPS_ACTIVE_SERVICE}" >&2
  local status=0
  serving_pair "${ACTIVE_PORT}" "${OPS_ACTIVE_PORT}" >/dev/null || status=$?
  if [ "${status}" -eq 2 ]; then
    PAIR_UNREAD=true
    echo "[deploy] ACTION REQUIRED: ${ACTIVE_SERVICE} and ${OPS_ACTIVE_SERVICE} serve again but could not be read, no instance is stopped" >&2
  elif [ "${status}" -ne 0 ]; then
    RETURNED_INCOMPLETE=true
    echo "[deploy] ACTION REQUIRED: ${ACTIVE_SERVICE} and ${OPS_ACTIVE_SERVICE} serve again but are not one healthy pair of the same image, repair them" >&2
  fi
}

previous_pair_supported() {
  local pair member operator image tag status=0
  if [ "${STOPPED_UNPROTECTED}" = "true" ]; then
    echo "[deploy] a previous instance was already asked to stop, the route is not returned to it" >&2
    return 1
  fi
  pair="$(serving_pair "${ACTIVE_PORT}" "${OPS_ACTIVE_PORT}")" || status=$?
  if [ "${status}" -ne 0 ]; then
    echo "[deploy] the previous instances are not one running and answering pair, the route is not returned to them" >&2
    return 1
  fi
  read -r member operator image _ <<<"${pair}"
  if ! instance_meets_schema_floor "${member}" || ! instance_meets_schema_floor "${operator}"; then
    echo "[deploy] the previous instances are not confirmed to support the current database, the route is not returned to them" >&2
    return 1
  fi
  tag="${image##*:}"
  if ! consent_rule_allows "${tag}" || ! launch_gate_allows "${tag}" || ! db_split_allows "${tag}"; then
    echo "[deploy] the previous instances may not serve requests again, the route is not returned to them" >&2
    return 1
  fi
}

keep_recorded_good() {
  RECORDED_VERIFIED="$(cat "${VERIFIED_GOOD_FILE}" 2>/dev/null || true)"
  RECORDED_LAST="$(cat "${LAST_GOOD_FILE}" 2>/dev/null || true)"
}

restore_recorded_good() {
  local target value temp
  for target in "${VERIFIED_GOOD_FILE}" "${LAST_GOOD_FILE}"; do
    value="${RECORDED_LAST}"
    [ "${target}" != "${VERIFIED_GOOD_FILE}" ] || value="${RECORDED_VERIFIED}"
    if [ -z "${value}" ]; then
      rm -f -- "${target}" || return 1
      continue
    fi
    temp="$(mktemp "${target}.XXXXXX")" || return 1
    printf '%s\n' "${value}" > "${temp}" && mv -f "${temp}" "${target}" || return 1
  done
}

return_after_live_failure() {
  local finished=true
  WATCHED_PORTS=""
  if ! previous_pair_supported; then
    echo "[deploy] ACTION REQUIRED: a new instance failed after the switch and the route stays on ${TARGET_SERVICE} and ${OPS_TARGET_SERVICE}, no further instance is stopped" >&2
    exit 3
  fi
  if ! return_to_previous_pair; then
    exit 3
  fi
  if ! restore_recorded_good; then
    finished=false
    echo "[deploy] ACTION REQUIRED: the previous instances serve again but ${IMAGE_TAG} is still recorded as last-good" >&2
  fi
  retire_service "${TARGET_PORT}" "${TARGET_SERVICE}" recovery || finished=false
  retire_service "${OPS_TARGET_PORT}" "${OPS_TARGET_SERVICE}" recovery || finished=false
  if [ "${finished}" != "true" ] || [ "${RETURNED_INCOMPLETE}" = "true" ] || [ "${PAIR_UNREAD}" = "true" ]; then
    exit 3
  fi
  exit 1
}

record_last_good() {
  local target temp
  for target in "${VERIFIED_GOOD_FILE}" "${LAST_GOOD_FILE}"; do
    temp="$(mktemp "${target}.XXXXXX")" || return 1
    printf '%s\n' "${IMAGE_TAG}" > "${temp}" && mv -f "${temp}" "${target}" || return 1
  done
}

restore_split_routing() {
  local exit_code=$?
  restore_operator_route
  retire_reverted_operator
  if [ "${exit_code}" -ne 0 ] && [ "${FIRST_SPLIT}" = "true" ] && [ "${FIRST_SPLIT_COMMITTED}" != "true" ]; then
    abandon_first_split
  fi
  leave_maintenance "${ACTIVE_PORT}"
  if [ "${exit_code}" -ne 0 ] && { [ "${STOPPED_UNPROTECTED}" = "true" ] || [ "${PAIR_UNREAD}" = "true" ]; }; then
    exit 3
  fi
}

abandon_first_split() {
  if [ "${FIRST_SPLIT}" = "true" ] && [ "${FIRST_SPLIT_ABANDONED}" != "true" ]; then
    FIRST_SPLIT_ABANDONED=true
    retire_service "${OPS_PORT}" "${OPS_SERVICE}" recovery || true
    if [ -f "${LEGACY_ENV_FILE}" ]; then
      cp -p "${LEGACY_ENV_FILE}" "${ENV_FILE}"
    fi
    echo "[deploy] the legacy database runtime keeps serving every route" >&2
  fi
}

split_rollback_allows() {
  local tag="$1"
  runtime_schema_allows "${tag}" || return 1
  consent_rule_allows "${tag}" || return 1
  launch_gate_allows "${tag}" || return 1
  if [ "${SPLIT_FLOW}" = "split" ] && [ "${FIRST_SPLIT}" != "true" ]; then
    db_split_allows "${tag}" || return 1
  fi
}

split_flow() {
  local routing="legacy" threshold="${OVERLAP_MIN_AVAILABLE_MB}" pair="" both=false status
  if [ "${SPLIT_FLOW}" = "split" ]; then
    routing="split"
    threshold="${SPLIT_OVERLAP_MIN_AVAILABLE_MB}"
  fi
  if ! nginx_bootstrap; then
    echo "[deploy] the ${routing} database runtime routing needs the managed nginx upstream, current containers untouched" >&2
    exit 1
  fi
  ACTIVE_PORT=$(nginx_current_port || true)
  if [ "${SPLIT_FLOW}" = "split" ] && [ "${SPLIT_ACTIVE}" = "true" ]; then
    OPS_ACTIVE_PORT="$(nginx_current_ops_port || true)"
    if [ -z "${CONFIRMED_ROUTE}" ] || [ "${ACTIVE_PORT}:${OPS_ACTIVE_PORT}" != "${CONFIRMED_ROUTE}" ]; then
      echo "[deploy] the live route no longer matches the confirmed one, current containers untouched" >&2
      exit 1
    fi
    if ! wait_for_billing_cycle; then
      echo "[deploy] the new operator instance was not started, current containers untouched" >&2
      exit 1
    fi
  elif [ "${ACTIVE_PORT}" != "${SLOT_PRIMARY_PORT}" ] && [ "${ACTIVE_PORT}" != "${SLOT_ALT_PORT}" ]; then
    echo "[deploy] the live member port could not be read from nginx, current containers untouched" >&2
    exit 1
  fi
  ACTIVE_SERVICE=$(service_for_port "${ACTIVE_PORT}")
  trap restore_split_routing EXIT

  if [ "${SPLIT_FLOW}" = "split" ]; then
    if ! { mv -f "${ENV_FILE}.next" "${ENV_FILE}" && mv -f "${OPS_ENV_FILE}.next" "${OPS_ENV_FILE}"; }; then
      echo "[deploy] could not install the runtime env files" >&2
      abandon_first_split
      exit 1
    fi
    if [ "${SPLIT_ACTIVE}" = "true" ]; then
      if [ "${OPS_ACTIVE_PORT}" = "${OPS_ALT_PORT}" ]; then
        OPS_ACTIVE_SERVICE="${OPS_ALT_SERVICE}"
      fi
      OPS_ROUTE_PORT="${OPS_ACTIVE_PORT}"
      OPS_TARGET_PORT="${OPS_ACTIVE_PORT}"
      OPS_TARGET_SERVICE="${OPS_ACTIVE_SERVICE}"
    fi
    if ! require_change_window $((2 * HEALTH_WAIT_SECONDS + 3500)) "operator start"; then
      exit 1
    fi
    if split_overlap_requested \
      && ! wait_for_connections sairo_operator_runtime "${OPERATOR_START_CONNECTIONS}"; then
      echo "[deploy] the new operator instance was not started, current containers untouched" >&2
      exit 1
    fi
    if split_overlap_requested; then
      if [ "${OPS_ACTIVE_PORT}" = "${OPS_PORT}" ]; then
        OPS_TARGET_PORT="${OPS_ALT_PORT}"
        OPS_TARGET_SERVICE="${OPS_ALT_SERVICE}"
      else
        OPS_TARGET_PORT="${OPS_PORT}"
        OPS_TARGET_SERVICE="${OPS_SERVICE}"
      fi
      if ! deploy_tag "${IMAGE_TAG}" "${OPS_TARGET_SERVICE}"; then
        echo "[deploy] ${OPS_TARGET_SERVICE} could not be started with ${IMAGE_TAG}, ${OPS_ACTIVE_SERVICE} and ${ACTIVE_SERVICE} keep serving" >&2
        retire_service "${OPS_TARGET_PORT}" "${OPS_TARGET_SERVICE}" recovery || true
        exit 1
      fi
      echo "[deploy] waiting up to ${HEALTH_WAIT_SECONDS}s for the ${OPS_TARGET_SERVICE} health check"
      if ! operator_slot_ready "${OPS_TARGET_PORT}"; then
        echo "[deploy] ${OPS_TARGET_SERVICE} never became ready for ${IMAGE_TAG}, ${OPS_ACTIVE_SERVICE} and ${ACTIVE_SERVICE} keep serving" >&2
        compose_run logs --tail 80 "${OPS_TARGET_SERVICE}" >&2 || true
        retire_service "${OPS_TARGET_PORT}" "${OPS_TARGET_SERVICE}" recovery || true
        exit 1
      fi
      status=0
      pair="$(serving_pair "${ACTIVE_PORT}" "${OPS_ACTIVE_PORT}")" || status=$?
      if [ "${status}" -eq 2 ]; then
        PAIR_UNREAD=true
        echo "[deploy] ACTION REQUIRED: ${ACTIVE_SERVICE} and ${OPS_ACTIVE_SERVICE} could not be read, the route is unchanged and ${OPS_TARGET_SERVICE} is left running without traffic" >&2
        exit 3
      fi
      ROUTE_BROKEN=false
      [ "${status}" -eq 0 ] || ROUTE_BROKEN=true
      if ! verify_split_slot "${OPS_TARGET_SERVICE}" operator-ready \
        || { [ "${ROUTE_BROKEN}" != "true" ] && ! record_earlier_pair "${pair}"; } \
        || ! require_change_window $((HEALTH_WAIT_SECONDS + 3200)) "operator switch" \
        || ! payment_switch_ready; then
        retire_service "${OPS_TARGET_PORT}" "${OPS_TARGET_SERVICE}" recovery || true
        exit 1
      fi
      both=true
      if [ "${ROUTE_BROKEN}" = "true" ]; then
        OPERATOR_REVERTED=true
        echo "[deploy] the serving pair is not complete, ${OPS_TARGET_SERVICE} waits for the new member instance and both are switched together"
      else
        OPS_ROUTE_PORT="${OPS_TARGET_PORT}"
        if ! nginx_apply "${ACTIVE_PORT}" "" "" split; then
          OPS_ROUTE_PORT="${OPS_ACTIVE_PORT}"
          echo "[deploy] nginx kept the operator paths on ${OPS_ACTIVE_SERVICE}, stopping ${OPS_TARGET_SERVICE}" >&2
          retire_service "${OPS_TARGET_PORT}" "${OPS_TARGET_SERVICE}" recovery || true
          exit 1
        fi
        OPS_SWITCHED=true
        WATCHED_PORTS="${OPS_TARGET_PORT}"
        echo "[deploy] ${OPS_TARGET_SERVICE} serves the operator paths, ${OPS_ACTIVE_SERVICE} stays until the member switch succeeds"
      fi
    else
      deploy_tag "${IMAGE_TAG}" "${OPS_TARGET_SERVICE}"
      echo "[deploy] waiting up to ${HEALTH_WAIT_SECONDS}s for the ${OPS_TARGET_SERVICE} health check"
      if ! operator_slot_ready "${OPS_TARGET_PORT}"; then
        echo "[deploy] ${OPS_TARGET_SERVICE} health check failed for ${IMAGE_TAG}" >&2
        compose_run logs --tail 80 "${OPS_TARGET_SERVICE}" >&2 || true
        abandon_first_split
        echo "[deploy] the member slot ${ACTIVE_SERVICE} was not touched" >&2
        exit 1
      fi
    fi
  fi

  TARGET_PORT="${ACTIVE_PORT}"
  USE_BLUE_GREEN=false
  if [ "${DEPLOY_MODE}" = "in-place" ] || [ -f "${ZERO_DOWNTIME_DISABLED_FILE}" ]; then
    echo "[deploy] deploy mode: in-place (requested)"
  else
    AVAILABLE_MB=$(available_memory_mb)
    if [[ ! "${AVAILABLE_MB}" =~ ^[0-9]+$ ]]; then
      echo "[deploy] available memory could not be read, ${ACTIVE_SERVICE} is not replaced in place" >&2
      exit 1
    elif [ "${AVAILABLE_MB}" -lt "${threshold}" ]; then
      echo "[deploy] deploy mode: in-place (${AVAILABLE_MB}MB available, ${threshold}MB needed to run two member instances)"
    else
      USE_BLUE_GREEN=true
      TARGET_PORT=$(other_port "${ACTIVE_PORT}")
      echo "[deploy] deploy mode: blue/green (${AVAILABLE_MB}MB available), ${ACTIVE_SERVICE} stays live until the new instance is ready"
    fi
  fi
  TARGET_SERVICE=$(service_for_port "${TARGET_PORT}")

  if [ "${USE_BLUE_GREEN}" != "true" ] && [ "${both}" = "true" ]; then
    echo "[deploy] the member runtime cannot be replaced without interruption, keeping ${ACTIVE_SERVICE} and ${OPS_ACTIVE_SERVICE}" >&2
    exit 1
  fi
  if ! require_change_window $((HEALTH_WAIT_SECONDS + 180)) "member start"; then
    abandon_first_split
    exit 1
  fi
  if [ "${both}" = "true" ] \
    && ! wait_for_connections sairo_member_runtime "${MEMBER_START_CONNECTIONS}"; then
    echo "[deploy] the new member instance was not started, ${ACTIVE_SERVICE} keeps serving" >&2
    exit 1
  fi
  if [ "${USE_BLUE_GREEN}" != "true" ]; then
    if [ -n "${PREVIOUS_TAG}" ] && ! launch_gate_allows "${PREVIOUS_TAG}"; then
      echo "[deploy] initial launch-gate rollout requires blue/green, current member container untouched" >&2
      abandon_first_split
      exit 1
    fi
    if ! enter_maintenance "${ACTIVE_PORT}"; then
      echo "[deploy] aborting before recreating the live member container" >&2
      abandon_first_split
      exit 1
    fi
    if ! retire_service "${ACTIVE_PORT}" "${ACTIVE_SERVICE}"; then
      echo "[deploy] aborting before recreating the live member container" >&2
      abandon_first_split
      exit 1
    fi
  fi

  if ! deploy_tag "${IMAGE_TAG}" "${TARGET_SERVICE}"; then
    echo "[deploy] ${TARGET_SERVICE} could not be started with ${IMAGE_TAG}" >&2
    if [ "${USE_BLUE_GREEN}" = "true" ]; then
      restore_operator_route
      retire_service "${TARGET_PORT}" "${TARGET_SERVICE}" recovery || true
    fi
    exit 1
  fi
  echo "[deploy] waiting up to ${HEALTH_WAIT_SECONDS}s for health check"
  if member_slot_ready "${TARGET_PORT}" && { [ "${both}" != "true" ] || verify_switch_pair; } && { [ "${USE_BLUE_GREEN}" != "true" ] || require_change_window 2600 "member switch"; } \
    && { [ "${both}" != "true" ] || joint_switch_ready; }; then
    echo "[deploy] ${TARGET_SERVICE} is ready, applying the ${routing} routing on port ${TARGET_PORT}"
    if [ "${both}" = "true" ]; then
      OPS_ROUTE_PORT="${OPS_TARGET_PORT}"
    fi
    if ! nginx_apply "${TARGET_PORT}" "" "" "${routing}"; then
      if [ "${ROUTE_BROKEN}" = "true" ]; then
        OPS_ROUTE_PORT="${OPS_ACTIVE_PORT}"
      fi
      if [ "${USE_BLUE_GREEN}" = "true" ]; then
        echo "[deploy] nginx switch failed, stopping ${TARGET_SERVICE}; ${ACTIVE_SERVICE} keeps serving the previous version" >&2
        restore_operator_route
        retire_service "${TARGET_PORT}" "${TARGET_SERVICE}" recovery || true
        abandon_first_split
      else
        echo "[deploy] ACTION REQUIRED: ${TARGET_SERVICE} runs ${IMAGE_TAG} but nginx kept the previous routing; deploy again" >&2
      fi
      exit 1
    fi
    WATCHED_PORTS=""
    FIRST_SPLIT_COMMITTED=true
    MAINTENANCE_ACTIVE=false
    local operator_replaced="${both}" unfinished=false
    OPS_SWITCHED=false
    OPERATOR_REVERTED=false
    ROUTE_BROKEN=false
    status=0
    [ "${operator_replaced}" != "true" ] || confirm_live_pair || status=$?
    if [ "${status}" -eq 2 ]; then
      echo "[deploy] ACTION REQUIRED: nginx was switched to ${TARGET_SERVICE} and ${OPS_TARGET_SERVICE} but the route could not be read afterwards, it is not changed again and all instances are left running" >&2
      exit 3
    elif [ "${status}" -ne 0 ]; then
      if ! return_to_previous_pair; then
        exit 3
      fi
      retire_service "${TARGET_PORT}" "${TARGET_SERVICE}" recovery || true
      retire_service "${OPS_TARGET_PORT}" "${OPS_TARGET_SERVICE}" recovery || true
      if [ "${RETURNED_INCOMPLETE}" = "true" ] || [ "${PAIR_UNREAD}" = "true" ]; then
        exit 3
      fi
      exit 1
    fi
    echo "[deploy] healthy, recording ${IMAGE_TAG} as last-good"
    keep_recorded_good
    if ! record_last_good; then
      echo "[deploy] ACTION REQUIRED: ${IMAGE_TAG} serves every route but could not be recorded, the previous instances are left running" >&2
      exit 3
    fi
    if image_has_consent_rule "${IMAGE_TAG}"; then
      touch "${CONSENT_RULE_MARKER}"
    fi
    if [ "${USE_BLUE_GREEN}" = "true" ]; then
      if [ "${operator_replaced}" = "true" ]; then
        WATCHED_PORTS="${TARGET_PORT} ${OPS_TARGET_PORT}"
      fi
      if retire_service "${ACTIVE_PORT}" "${ACTIVE_SERVICE}"; then
        [ "${operator_replaced}" != "true" ] || WATCHED_PORTS="${OPS_TARGET_PORT}"
      else
        unfinished=true
      fi
      if [ "${operator_replaced}" = "true" ] && [ "${LIVE_FAILED}" != "true" ]; then
        retire_service "${OPS_ACTIVE_PORT}" "${OPS_ACTIVE_SERVICE}" || unfinished=true
      fi
      if [ "${unfinished}" = "true" ] && live_instance_failed; then
        return_after_live_failure
      fi
      WATCHED_PORTS=""
    fi
    if [ "${SPLIT_FLOW}" = "unsplit" ]; then
      echo "[deploy] every route is served by the legacy database runtime"
      retire_service "${OPS_PORT}" "${OPS_SERVICE}" || unfinished=true
      retire_service "${OPS_ALT_PORT}" "${OPS_ALT_SERVICE}" || unfinished=true
      rm -f "${OPS_ENV_FILE}" "${LEGACY_ENV_FILE}"
    fi
    if [ "${operator_replaced}" = "true" ]; then
      verify_split_slot "${TARGET_SERVICE}" member-final || unfinished=true
      verify_split_slot "${OPS_TARGET_SERVICE}" operator-final || unfinished=true
      check_slot_health "${TARGET_PORT}" /actuator/health/readiness || unfinished=true
      check_slot_health "${OPS_TARGET_PORT}" /actuator/health/readiness || unfinished=true
      if [ "${unfinished}" = "true" ]; then
        echo "[deploy] ACTION REQUIRED: retirement or runtime verification incomplete, this deployment is not finished" >&2
        exit 3
      fi
    else
      report_runtime "${TARGET_SERVICE}"
      if [ "${SPLIT_FLOW}" = "split" ]; then
        report_runtime "${OPS_TARGET_SERVICE}"
      fi
    fi
    if require_change_window 60 "removing old images"; then
      prune_old_images "${IMAGE_TAG}" "${PREVIOUS_TAG}" "${ROLLBACK_TAG}"
    fi
    restore_split_routing
    if [ "${unfinished}" = "true" ]; then
      echo "[deploy] ACTION REQUIRED: ${IMAGE_TAG} serves every route but a previous instance still runs and may run scheduled jobs; this deployment is not finished" >&2
      exit 3
    fi
    if [ "${operator_replaced}" = "true" ]; then
      echo "[deploy] split complete ${IMAGE_TAG} ${SPLIT_RELEASE_DIGEST}"
    fi
    exit 0
  fi

  if [ "${PAIR_UNREAD}" = "true" ]; then
    exit 3
  fi
  echo "[deploy] health check failed for ${IMAGE_TAG}"
  if [ "${USE_BLUE_GREEN}" = "true" ]; then
    echo "[deploy] ${IMAGE_TAG} never became ready, ${ACTIVE_SERVICE} keeps serving the previous version" >&2
    if [ -n "${PREVIOUS_TAG}" ] && ! consent_rule_allows "${PREVIOUS_TAG}"; then
      echo "[deploy] ACTION REQUIRED: ${ACTIVE_SERVICE} serves ${PREVIOUS_TAG} without the purchase consent rule after migrations; redeploy a labelled image before the next renewal" >&2
    fi
    restore_operator_route
    compose_run logs --tail 80 "${TARGET_SERVICE}" >&2 || true
    retire_service "${TARGET_PORT}" "${TARGET_SERVICE}" recovery || true
    if [ "${FIRST_SPLIT}" = "true" ]; then
      abandon_first_split
    fi
    exit 1
  fi
  if [ "${FIRST_SPLIT}" = "true" ] && [ -f "${LEGACY_ENV_FILE}" ]; then
    cp -p "${LEGACY_ENV_FILE}" "${ENV_FILE}"
  fi
  if [ -n "${ROLLBACK_TAG}" ] && [ "${ROLLBACK_TAG}" != "${IMAGE_TAG}" ] \
    && ! split_rollback_allows "${ROLLBACK_TAG}"; then
    echo "[deploy] automatic rollback to ${ROLLBACK_TAG} refused, ${IMAGE_TAG} is left running for inspection" >&2
    compose_run ps "${TARGET_SERVICE}" >&2 || true
    compose_run logs --tail 80 "${TARGET_SERVICE}" >&2 || true
  elif [ -n "${ROLLBACK_TAG}" ] && [ "${ROLLBACK_TAG}" != "${IMAGE_TAG}" ]; then
    echo "[deploy] rolling back to ${ROLLBACK_TAG}"
    deploy_tag "${ROLLBACK_TAG}" "${TARGET_SERVICE}"
    echo "[deploy] waiting for health check after rollback"
    if wait_for_healthy "${TARGET_PORT}"; then
      echo "[deploy] rollback to ${ROLLBACK_TAG} is healthy"
    else
      echo "[deploy] rollback failed health check" >&2
    fi
  else
    echo "[deploy] no verified rollback target, ${IMAGE_TAG} is left running for inspection" >&2
    compose_run ps "${TARGET_SERVICE}" >&2 || true
    compose_run logs --tail 80 "${TARGET_SERVICE}" >&2 || true
  fi
  abandon_first_split
  exit 1
}

if ! pull_migrate_image "${IMAGE_TAG}"; then
  echo "[deploy] could not pull ${IMAGE_TAG}, leaving current api container untouched" >&2
  exit 1
fi
if ! consent_rule_allows "${IMAGE_TAG}"; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current api container untouched" >&2
  exit 1
fi
if ! launch_gate_allows "${IMAGE_TAG}"; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current api container untouched" >&2
  exit 1
fi
if ! contract_switches_allow "${IMAGE_TAG}"; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current api container untouched" >&2
  exit 1
fi
if ! TARGET_SCHEMA="$(runtime_schema_through "${IMAGE_TAG}")"; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current api container untouched" >&2
  exit 1
fi
RESUME_V115_GRANTS=false
if [ "${SPLIT_FLOW}" = "split" ]; then
  if ! db_split_allows "${IMAGE_TAG}"; then
    echo "[deploy] refusing ${IMAGE_TAG} before migration, current api container untouched" >&2
    exit 1
  fi
  if ! db_split_preflight; then
    echo "[deploy] database prerequisites of the separated runtimes failed before migration, current api container untouched" >&2
    exit 1
  fi
  if ! db_split_coverage quiet; then
    if db_split_can_resume_v115; then
      RESUME_V115_GRANTS=true
    else
      echo "[deploy] runtime grants check failed before migration and no resumable V115 transition was found" >&2
      exit 1
    fi
  fi
fi

# Five runtime identity checks (6 docker calls, each 15s + 5s), plus
# two fresh readiness/role probes. Reserve the split handoff budget before DB changes.
SPLIT_WINDOW_SECONDS=5400
route_budget=$((3 * HEALTH_WAIT_SECONDS + MIGRATION_LIMIT_SECONDS + 1800))
if split_overlap_requested; then
  route_budget="${SPLIT_WINDOW_SECONDS}"
  if [ "${HEALTH_WAIT_SECONDS}" -gt 180 ]; then
    route_budget=$((route_budget + 3 * (HEALTH_WAIT_SECONDS - 180)))
  fi
fi
if ! require_change_window "${route_budget}" "live route check"; then
  exit 1
fi
if ! refuse_disabled_api_with_live_slots; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current api containers untouched" >&2
  exit 1
fi
if ! runtime_schema_allows "${IMAGE_TAG}"; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current api containers untouched" >&2
  exit 1
fi
if [ "${SPLIT_FLOW}" = "split" ] && [ "${TARGET_SCHEMA}" -ge 150 ] && ! run_reviewed_split plan "${TARGET_SCHEMA}"; then
  echo "[deploy] the grant scripts in ${IMAGE_TAG} do not cover its migrations, current database unchanged" >&2
  exit 1
fi
preflight=0
split_preflight || preflight=$?
if [ "${preflight}" -ne 0 ]; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current database unchanged" >&2
  if [ "${preflight}" -eq 3 ]; then
    exit 3
  fi
  exit 1
fi
if split_overlap_requested && ! payment_switch_ready; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current database unchanged" >&2
  exit 1
fi
if ! require_change_window "${route_budget}" "migration"; then
  exit 1
fi

if ! prepare_runtime_schema_transition; then
  echo "[deploy] refusing ${IMAGE_TAG} before migration, current database unchanged" >&2
  exit 1
fi

if [ "${RESUME_V115_GRANTS}" = "true" ]; then
  echo "[deploy] resuming the reviewed V115 data and grants before starting API slots"
fi

if ! run_migration "${IMAGE_TAG}"; then
  echo "[deploy] migration failed for ${IMAGE_TAG}, leaving current api container untouched" >&2
  exit 1
fi
if [ "${SPLIT_FLOW}" = "split" ]; then
  if ! { db_split_coverage quiet && run_reviewed_split verify; } && ! { sleep 5; db_split_coverage quiet && run_reviewed_split verify; }; then
    if [ "${TARGET_SCHEMA}" -ge 115 ] && [ "${RESUME_V115_GRANTS}" != "true" ] && [ "${SCHEMA_RISES}" != "true" ]; then
      echo "[deploy] no migration was pending, the grants are not applied again and the current containers are untouched" >&2
      exit 1
    fi
    if ! require_change_window $((3 * HEALTH_WAIT_SECONDS + 900)) "runtime grants"; then
      exit 1
    fi
    if ! run_reviewed_split apply || ! db_split_coverage; then
      echo "[deploy] migration applied, split-apply.sh apply did not establish coverage; current containers are untouched" >&2
      exit 1
    fi
  fi
  rm -f -- "${PENDING_SPLIT_SCHEMA_FILE}" || exit 1
  unset DB_MEMBER_PASSWORD DB_OPERATOR_PASSWORD
fi

if [ -f "${API_DISABLED_FILE}" ]; then
  echo "[deploy] migration applied, api deployment is disabled by ${API_DISABLED_FILE}"
  if ! require_change_window 300 "stopping every api instance"; then
    exit 1
  fi
  stop_service "${SLOT_PRIMARY_SERVICE}" "${SLOT_ALT_SERVICE}"
  if [ "${SPLIT_FLOW}" != "none" ]; then
    stop_service "${OPS_SERVICE}" "${OPS_ALT_SERVICE}"
  fi
  echo "[deploy] api stopped, remove ${API_DISABLED_FILE} and redeploy to resume api deployment"
  exit 0
fi

if [ "${SPLIT_FLOW}" != "none" ]; then
  split_flow
fi

# Decide where the new version runs. nginx's upstream is the source of truth
# for which slot is live; without managed nginx the primary slot is used.
NGINX_MANAGED=false
if nginx_bootstrap; then
  NGINX_MANAGED=true
fi
ACTIVE_PORT="${SLOT_PRIMARY_PORT}"
if [ "${NGINX_MANAGED}" = "true" ]; then
  ACTIVE_PORT=$(nginx_current_port || true)
  if [ "${ACTIVE_PORT}" != "${SLOT_PRIMARY_PORT}" ] && [ "${ACTIVE_PORT}" != "${SLOT_ALT_PORT}" ]; then
    echo "[deploy] the live api port could not be read from nginx, current containers untouched" >&2
    exit 1
  fi
fi
ACTIVE_SERVICE=$(service_for_port "${ACTIVE_PORT}")

TARGET_PORT="${ACTIVE_PORT}"
USE_BLUE_GREEN=false
if [ "${NGINX_MANAGED}" != "true" ]; then
  echo "[deploy] deploy mode: in-place (nginx upstream is not managed)"
elif [ "${DEPLOY_MODE}" = "in-place" ] || [ -f "${ZERO_DOWNTIME_DISABLED_FILE}" ]; then
  echo "[deploy] deploy mode: in-place (requested)"
else
  AVAILABLE_MB=$(available_memory_mb)
  if [[ ! "${AVAILABLE_MB}" =~ ^[0-9]+$ ]] && [ -e "${MEMINFO_FILE}" ]; then
    echo "[deploy] available memory could not be read, ${ACTIVE_SERVICE} is not replaced in place" >&2
    exit 1
  elif [[ ! "${AVAILABLE_MB}" =~ ^[0-9]+$ ]]; then
    echo "[deploy] deploy mode: in-place (available memory could not be read)"
  elif [ "${AVAILABLE_MB}" -lt "${OVERLAP_MIN_AVAILABLE_MB}" ]; then
    echo "[deploy] deploy mode: in-place (${AVAILABLE_MB}MB available, ${OVERLAP_MIN_AVAILABLE_MB}MB needed to run two api instances)"
  else
    USE_BLUE_GREEN=true
    TARGET_PORT=$(other_port "${ACTIVE_PORT}")
    echo "[deploy] deploy mode: blue/green (${AVAILABLE_MB}MB available), ${ACTIVE_SERVICE} stays live until the new instance is ready"
  fi
fi
TARGET_SERVICE=$(service_for_port "${TARGET_PORT}")

if [ "${USE_BLUE_GREEN}" != "true" ] && [ -n "${PREVIOUS_TAG}" ] \
  && ! launch_gate_allows "${PREVIOUS_TAG}"; then
  echo "[deploy] initial launch-gate rollout requires blue/green, current api container untouched" >&2
  exit 1
fi

# Whatever way the script ends after this point, nginx must not be left in the
# maintenance state.
trap 'leave_maintenance "${ACTIVE_PORT}"' EXIT
if ! require_change_window $((HEALTH_WAIT_SECONDS + 180)) "member start"; then
  exit 1
fi
if [ "${NGINX_MANAGED}" = "true" ] && [ "${USE_BLUE_GREEN}" != "true" ]; then
  if ! enter_maintenance "${ACTIVE_PORT}"; then
    echo "[deploy] aborting before recreating the live api container" >&2
    exit 1
  fi
fi

deploy_tag "${IMAGE_TAG}" "${TARGET_SERVICE}"

echo "[deploy] waiting up to ${HEALTH_WAIT_SECONDS}s for health check"
if wait_for_healthy "${TARGET_PORT}"; then
  if [ "${USE_BLUE_GREEN}" = "true" ]; then
    echo "[deploy] ${TARGET_SERVICE} is ready, switching nginx to port ${TARGET_PORT}"
    if ! nginx_switch_port "${TARGET_PORT}"; then
      echo "[deploy] nginx switch failed, stopping ${TARGET_SERVICE}; ${ACTIVE_SERVICE} keeps serving the previous version" >&2
      stop_service "${TARGET_SERVICE}" || true
      exit 1
    fi
    sleep "${DRAIN_SECONDS}"
    echo "[deploy] stopping previous instance ${ACTIVE_SERVICE}"
    stop_service "${ACTIVE_SERVICE}" || echo "[deploy] could not stop ${ACTIVE_SERVICE}, continuing" >&2
  else
    leave_maintenance "${ACTIVE_PORT}"
  fi
  echo "[deploy] healthy, recording ${IMAGE_TAG} as last-good"
  echo "${IMAGE_TAG}" > "${LAST_GOOD_FILE}"
  echo "${IMAGE_TAG}" > "${VERIFIED_GOOD_FILE}"
  if image_has_consent_rule "${IMAGE_TAG}"; then
    touch "${CONSENT_RULE_MARKER}"
  fi
  report_runtime "${TARGET_SERVICE}"
  prune_old_images "${IMAGE_TAG}" "${PREVIOUS_TAG}" "${ROLLBACK_TAG}"
  exit 0
fi

echo "[deploy] health check failed for ${IMAGE_TAG}"
if [ "${USE_BLUE_GREEN}" = "true" ]; then
  # Nothing was switched, so the previous version never stopped serving and
  # there is nothing to roll back.
  echo "[deploy] ${IMAGE_TAG} never became ready, ${ACTIVE_SERVICE} keeps serving the previous version" >&2
  # Migrations already ran. Stopping the previous version would take the API
  # down, so it keeps serving, but an image without the consent rule now treats
  # existing purchase consents as invalid. Say so loudly, before the container
  # logs so a truncated SSM output still shows it, so a labelled image is
  # redeployed before the next renewal.
  if [ -n "${PREVIOUS_TAG}" ] && ! consent_rule_allows "${PREVIOUS_TAG}"; then
    echo "[deploy] ACTION REQUIRED: ${ACTIVE_SERVICE} serves ${PREVIOUS_TAG} without the purchase consent rule after migrations; redeploy a labelled image before the next renewal" >&2
  fi
  if [ -n "${PREVIOUS_TAG}" ] && ! launch_gate_allows "${PREVIOUS_TAG}"; then
    echo "[deploy] ACTION REQUIRED: ${PREVIOUS_TAG} never enabled the launch gates; keep external onboarding on hold" >&2
  fi
  compose_run logs --tail 80 "${TARGET_SERVICE}" >&2 || true
  stop_service "${TARGET_SERVICE}" || true
  exit 1
fi
if [ -n "${ROLLBACK_TAG}" ] && [ "${ROLLBACK_TAG}" != "${IMAGE_TAG}" ] \
  && { ! runtime_schema_allows "${ROLLBACK_TAG}" || ! consent_rule_allows "${ROLLBACK_TAG}" \
    || ! launch_gate_allows "${ROLLBACK_TAG}"; }; then
  echo "[deploy] automatic rollback to ${ROLLBACK_TAG} refused, ${IMAGE_TAG} is left running for inspection" >&2
  compose_run ps "${TARGET_SERVICE}" >&2 || true
  compose_run logs --tail 80 "${TARGET_SERVICE}" >&2 || true
elif [ -n "${ROLLBACK_TAG}" ] && [ "${ROLLBACK_TAG}" != "${IMAGE_TAG}" ]; then
  echo "[deploy] rolling back to ${ROLLBACK_TAG}"
  deploy_tag "${ROLLBACK_TAG}" "${TARGET_SERVICE}"

  echo "[deploy] waiting for health check after rollback"
  if wait_for_healthy "${TARGET_PORT}"; then
    echo "[deploy] rollback to ${ROLLBACK_TAG} is healthy"
  else
    echo "[deploy] rollback failed health check" >&2
  fi
else
  echo "[deploy] no verified rollback target, ${IMAGE_TAG} is left running for inspection" >&2
  echo "[deploy] the previous image was never confirmed healthy against the current schema, so no automatic rollback was attempted" >&2
  compose_run ps "${TARGET_SERVICE}" >&2 || true
  compose_run logs --tail 80 "${TARGET_SERVICE}" >&2 || true
fi
exit 1
