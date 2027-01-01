#!/usr/bin/env bash
set -euo pipefail

workdir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
COVERED_THROUGH=149
DB_CHECK_IMAGE="postgres:17.10-alpine@sha256:742f40ea20b9ff2ff31db5458d127452988a2164df9e17441e191f3b72252193"

usage() {
  echo "usage: $0 check|plan|revoke-public|create-roles|apply|verify|rollback|disable-roles" >&2
  exit 2
}

step="${1:-}"
[ -n "${step}" ] || usage

declare -a ADDED_VERSIONS=()
declare -A ADDED_MIGRATION=() ADDED_STEPS=()

reject_bundle() {
  echo "[split] reviewed grant scripts are incomplete: $1" >&2
  return 1
}

load_added_versions() {
  local file name kind number rest line steps rollback word listed
  local -a header=() numbers=()
  for file in "${workdir}"/*-v*.sql; do
    name="${file##*/}"
    [[ "${name}" =~ ^([a-z]+)-v([0-9]+)(.*)\.sql$ ]] || continue
    kind="${BASH_REMATCH[1]}" number="${BASH_REMATCH[2]}" rest="${BASH_REMATCH[3]}"
    (( 10#${number} > COVERED_THROUGH )) || continue
    [[ "${number}" =~ ^[1-9][0-9]{2,3}$ && -z "${rest}" ]] || { reject_bundle "${name} has an unsupported name"; return 1; }
    case "${number}" in 155 | 164) reject_bundle "V${number} is not used"; return 1 ;; esac
    case "${kind}" in
      verify) numbers+=("${number}") ;;
      apply | backfill | build | reconcile | rollback)
        [ -f "${workdir}/verify-v${number}.sql" ] || { reject_bundle "${name} has no verify-v${number}.sql"; return 1; }
        ;;
      *) reject_bundle "${name} has an unsupported name"; return 1 ;;
    esac
  done
  [ "${#numbers[@]}" -gt 0 ] || return 0
  while IFS= read -r number; do
    file="${workdir}/verify-v${number}.sql"
    mapfile -t -n 3 header < "${file}"
    line="${header[0]:-}"
    [[ "${line}" =~ ^--\ split-migration:\ (V${number}__[A-Za-z0-9_]+\.sql)$ ]] \
      || { reject_bundle "verify-v${number}.sql does not name its migration"; return 1; }
    ADDED_MIGRATION[${number}]="${BASH_REMATCH[1]}"
    line="${header[1]:-}"
    [[ "${line}" =~ ^--\ split-steps:\ ([a-z]+(\ [a-z]+)*)$ ]] \
      || { reject_bundle "verify-v${number}.sql does not list its steps"; return 1; }
    steps="${BASH_REMATCH[1]}"
    line="${header[2]:-}"
    [[ "${line}" =~ ^--\ split-rollback:\ (yes|none)$ ]] \
      || { reject_bundle "verify-v${number}.sql does not state its rollback"; return 1; }
    rollback="${BASH_REMATCH[1]}"
    [ "${steps}" != none ] || steps=""
    listed=" "
    for word in ${steps}; do
      case "${word}" in
        apply | backfill | build | reconcile) ;;
        *) reject_bundle "V${number} lists the unknown step ${word}"; return 1 ;;
      esac
      [[ "${listed}" != *" ${word} "* ]] || { reject_bundle "V${number} lists ${word} twice"; return 1; }
      [ -s "${workdir}/${word}-v${number}.sql" ] || { reject_bundle "${word}-v${number}.sql is missing"; return 1; }
      listed+="${word} "
    done
    for word in apply backfill build reconcile; do
      if [ -e "${workdir}/${word}-v${number}.sql" ] && [[ "${listed}" != *" ${word} "* ]]; then
        reject_bundle "${word}-v${number}.sql is not listed in verify-v${number}.sql"
        return 1
      fi
    done
    if [ "${rollback}" = none ] && [ -e "${workdir}/rollback-v${number}.sql" ]; then
      reject_bundle "rollback-v${number}.sql is not stated in verify-v${number}.sql"
      return 1
    fi
    ADDED_STEPS[${number}]="${steps}"
    ADDED_VERSIONS+=("${number}")
  done < <(printf '%s\n' "${numbers[@]}" | sort -n)
}

load_added_versions || exit 1
REVIEWED_THROUGH="${COVERED_THROUGH}"
if [ "${#ADDED_VERSIONS[@]}" -gt 0 ]; then
  REVIEWED_THROUGH="${ADDED_VERSIONS[${#ADDED_VERSIONS[@]}-1]}"
fi

if [ "${step}" = plan ]; then
  if [ "${2:-}" != "${REVIEWED_THROUGH}" ]; then
    echo "[split] the reviewed grant scripts end at V${REVIEWED_THROUGH}, the image expects V${2:-}" >&2
    exit 1
  fi
  for number in ${ADDED_VERSIONS[@]+"${ADDED_VERSIONS[@]}"}; do
    echo "[split] plan ${number} ${ADDED_MIGRATION[${number}]} ${ADDED_STEPS[${number}]:-none}"
  done
  echo "[split] reviewed through V${REVIEWED_THROUGH}"
  exit 0
fi

: "${PGHOST:?PGHOST is required}"
: "${PGDATABASE:?PGDATABASE is required}"
export PGHOST PGDATABASE
export PGPORT="${PGPORT:-5432}"
export PGSSLMODE="${PGSSLMODE:-require}"
export PGCONNECT_TIMEOUT="${PGCONNECT_TIMEOUT:-10}"

psql_as() {
  local user="$1" password="$2"
  shift 2
  if [ "${SAIRO_PSQL:-docker}" = "local" ]; then
    PGUSER="${user}" PGPASSWORD="${password}" psql -X -qAt -v ON_ERROR_STOP=1 -c "SET lock_timeout = '3s'" "$@" -f -
  else
    PGUSER="${user}" PGPASSWORD="${password}" docker run --rm -i \
      -e PGHOST -e PGPORT -e PGDATABASE -e PGUSER -e PGPASSWORD -e PGSSLMODE -e PGCONNECT_TIMEOUT \
      -e SAIRO_MEMBER_VERIFIER -e SAIRO_OPERATOR_VERIFIER \
      "${DB_CHECK_IMAGE}" psql -X -qAt -v ON_ERROR_STOP=1 -c "SET lock_timeout = '3s'" "$@" -f -
  fi
}

admin() {
  psql_as "${SAIRO_DB_ADMIN_USER:?SAIRO_DB_ADMIN_USER is required}" \
    "${SAIRO_DB_ADMIN_PASSWORD:?SAIRO_DB_ADMIN_PASSWORD is required}"
}

migrator() {
  psql_as "${SAIRO_DB_MIGRATOR_USER:?SAIRO_DB_MIGRATOR_USER is required}" \
    "${SAIRO_DB_MIGRATOR_PASSWORD:?SAIRO_DB_MIGRATOR_PASSWORD is required}" "$@"
}

# One snapshot. V129 has no authorization. A gap, duplicate, failed migration,
# unknown version or partial stdout from a failed client must stop the transition.
reviewed_schema() {
  local counts version added expected="" number
  counts=$(migrator <<'SQL'
SELECT count(*) FILTER (WHERE version = '129'),
       count(*) FILTER (WHERE version = '130'),
       count(*) FILTER (WHERE version = '131'),
       count(*) FILTER (WHERE version = '132'),
       count(*) FILTER (WHERE version = '133'),
       count(*) FILTER (WHERE version = '134'),
       count(*) FILTER (WHERE version = '135'),
       count(*) FILTER (WHERE version = '136'),
       count(*) FILTER (WHERE version = '137'),
       count(*) FILTER (WHERE version = '138'),
       count(*) FILTER (WHERE version = '139'),
       count(*) FILTER (WHERE version = '140'),
       count(*) FILTER (WHERE version = '141'),
       count(*) FILTER (WHERE version = '142'),
       count(*) FILTER (WHERE version = '143'),
       count(*) FILTER (WHERE version = '144'),
       count(*) FILTER (WHERE version = '145'),
       count(*) FILTER (WHERE version = '146'),
       count(*) FILTER (WHERE version = '147'),
       count(*) FILTER (WHERE version = '148'),
       count(*) FILTER (WHERE version = '149'),
       count(*) FILTER (WHERE success IS NOT TRUE OR
           (version = '149' AND (
               script IS DISTINCT FROM 'V149__record_first_paid_service_period.sql'
               OR checksum IS NULL
               OR installed_rank <= (SELECT max(installed_rank) FROM public.flyway_schema_history
                                      WHERE version = '148')))),
       coalesce(max(version::integer) FILTER (WHERE version ~ '^[0-9]+$' AND version::integer < 150), 0),
       coalesce(string_agg(version || ':' || script, ',' ORDER BY installed_rank)
                  FILTER (WHERE version ~ '^[0-9]+$' AND version::integer >= 150), '')
FROM public.flyway_schema_history;
SQL
  ) || return 1
  added="${counts##*|}"
  counts="${counts%|*}"
  case "$counts" in
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|149'|\
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|148'|\
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|147'|\
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|146'|\
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|145'|\
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|144'|\
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|143'|\
    '0|1|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|142'|\
    '0|1|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|141'|\
    '0|1|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|140'|\
    '0|1|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|139'|\
    '0|1|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|138'|\
    '0|1|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|137'|\
    '0|1|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|136'|\
    '0|1|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|135'|\
    '0|1|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|134'|\
    '0|1|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|133'|\
    '0|1|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|132'|\
    '0|1|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|131'|\
    '0|1|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|130') ;;
    '0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|'*)
      version=${counts##*|}
      if [[ "$counts" != "0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|0|$version" || ! "$version" =~ ^([5-9][0-9]|1[0-2][0-9])$ ]] ||
         (( version < 52 || version > 128 )); then
        echo "[split] invalid or unsupported Flyway history" >&2
        return 1
      fi
      ;;
    *) echo "[split] invalid Flyway result or unreviewed V129 migration" >&2; return 1 ;;
  esac
  version="${counts##*|}"
  if [[ -n "$added" ]]; then
    if [[ "$version" != "$COVERED_THROUGH" ]]; then
      echo "[split] migrations after V$COVERED_THROUGH were applied before it" >&2
      return 1
    fi
    for number in ${ADDED_VERSIONS[@]+"${ADDED_VERSIONS[@]}"}; do
      expected+="${expected:+,}$number:${ADDED_MIGRATION[$number]}"
      if [[ "$added" == "$expected" ]]; then
        echo "$number"
        return 0
      fi
    done
    echo "[split] applied migrations after V$COVERED_THROUGH differ from the reviewed grant scripts" >&2
    return 1
  fi
  echo "$version"
}

require_verified() {
  local check=$1 result
  result=$(migrator < "$workdir/verify-$check.sql") || return 1
  if [[ "$result" != t ]]; then
    echo "[split] runtime roles, objects or grants for $check differ" >&2
    return 1
  fi
}

verify() {
  local reviewed version
  reviewed=$(reviewed_schema) || return 1
  if [[ -n "${1:-}" && "$reviewed" != "${1:-}" ]]; then
    echo "[split] Flyway changed while applying the grants" >&2
    return 1
  fi
  require_verified split || return 1
  for version in 130 131 132 133 134 135 136 137 138 139 140 141 142 143 144 145 146 147 148 149; do
    if (( reviewed >= version )); then
      require_verified "v$version" || return 1
    fi
  done
  for version in ${ADDED_VERSIONS[@]+"${ADDED_VERSIONS[@]}"}; do
    if (( reviewed >= version )); then
      require_verified "v$version" || return 1
    fi
  done
  echo "[split] runtime roles and grants verified"
}

case "${step}" in
  check)
    migrator < "${workdir}/report-split.sql"
    ;;
  revoke-public)
    admin < "${workdir}/revoke-public.sql"
    echo "[split] PUBLIC database CREATE/TEMP and schema public CREATE revoked"
    ;;
  create-roles)
    for name in SAIRO_MEMBER_RUNTIME_PASSWORD SAIRO_OPERATOR_RUNTIME_PASSWORD; do
      if [[ ! "${!name:-}" =~ ^[A-Za-z0-9_-]{32,}$ ]]; then
        echo "[split] ${name} must be at least 32 characters of letters, digits, underscore or hyphen" >&2
        exit 1
      fi
    done
    SAIRO_MEMBER_VERIFIER=$(SAIRO_SCRAM_PASSWORD="${SAIRO_MEMBER_RUNTIME_PASSWORD}" python3 "${workdir}/scram_verifier.py")
    SAIRO_OPERATOR_VERIFIER=$(SAIRO_SCRAM_PASSWORD="${SAIRO_OPERATOR_RUNTIME_PASSWORD}" python3 "${workdir}/scram_verifier.py")
    export SAIRO_MEMBER_VERIFIER SAIRO_OPERATOR_VERIFIER
    admin < "${workdir}/create-runtime-roles.sql"
    unset SAIRO_MEMBER_VERIFIER SAIRO_OPERATOR_VERIFIER
    echo "[split] runtime roles created or updated with client-side SCRAM verifiers"
    ;;
  apply)
    info=$(migrator <<'SQL'
SELECT COALESCE(max(version::int), 0),
       count(*) FILTER (WHERE version IN ('54', '55', '56')),
       count(*) FILTER (WHERE version = '57'),
       count(*) FILTER (WHERE script = 'V' || version || '__operator_trusted_devices.sql'),
       count(*) FILTER (WHERE version = '61'),
       count(*) FILTER (WHERE version = '62'),
       count(*) FILTER (WHERE version = '64'),
       count(*) FILTER (WHERE version = '65'),
       count(*) FILTER (WHERE version = '70'),
       count(*) FILTER (WHERE version = '76'),
       count(*) FILTER (WHERE version = '77')
FROM public.flyway_schema_history WHERE success AND version ~ '^[0-9]+$';
SQL
)
    IFS='|' read -r max_version commerce paid trusted promotion representative contact_record lead_notification refund_closure consent_event guest_consent_event <<<"${info}"
    reviewed=$(reviewed_schema)
    if [[ ! "$info" =~ ^[0-9]+(\|[0-9]+){10}$ || "$max_version" != "$reviewed" ]]; then
      echo "[split] inconsistent Flyway version, verify the migration history" >&2
      exit 1
    fi
    if (( max_version > REVIEWED_THROUGH )); then
      echo "[split] target exceeds the reviewed grant scripts" >&2
      exit 1
    fi
    if { [ "${max_version}" -ge 53 ] && [ "${trusted}" != 1 ]; }       || { [ "${max_version}" -ge 54 ] && [ "${commerce}" != 3 ]; }       || { [ "${max_version}" -ge 57 ] && [ "${paid}" != 1 ]; }       || { [ "${max_version}" -ge 61 ] && [ "${promotion}" != 1 ]; }       || { [ "${max_version}" -ge 62 ] && [ "${representative}" != 1 ]; } || { [ "${max_version}" -ge 64 ] && [ "${contact_record}" != 1 ]; } \
       || { [ "${max_version}" -ge 65 ] && [ "${lead_notification}" != 1 ]; } \
       || { [ "${max_version}" -ge 70 ] && [ "${refund_closure}" != 1 ]; } \
       || { [ "${max_version}" -ge 76 ] && [ "${consent_event}" != 1 ]; } \
       || { [ "${max_version}" -ge 77 ] && [ "${guest_consent_event}" != 1 ]; }; then
      echo "[split] the Flyway history is missing a version the grant scripts depend on" >&2
      exit 1
    fi
    migrator < "${workdir}/apply-v52.sql"
    if [ "${trusted}" = 1 ]; then
      migrator < "${workdir}/apply-trusted-devices.sql"
    fi
    if [ "${commerce}" = 3 ]; then
      migrator < "${workdir}/apply-v54-v56.sql"
    fi
    if [ "${paid}" = 1 ]; then
      migrator < "${workdir}/apply-v57.sql"
    fi
    if [ "${promotion}" = 1 ]; then
      migrator < "${workdir}/apply-v61.sql"
    fi
    if [ "${representative}" = 1 ]; then
      migrator < "${workdir}/apply-v62.sql"
    fi
    if [ "${contact_record}" = 1 ]; then
      migrator < "${workdir}/apply-v64.sql"
    fi
    if [ "${lead_notification}" = 1 ]; then
      migrator < "${workdir}/apply-v65.sql"
    fi
    if [ "${refund_closure}" = 1 ]; then
      migrator < "${workdir}/apply-v70.sql"
    fi
    if [ "${consent_event}" = 1 ]; then
      migrator < "${workdir}/apply-v76.sql"
    fi
    if [ "${guest_consent_event}" = 1 ]; then
      migrator < "${workdir}/apply-v77.sql"
    fi
    if [ "${max_version}" -ge 66 ]; then
      migrator < "${workdir}/verify-v66-v67.sql"
    fi
    if [ "${max_version}" -ge 68 ]; then
      migrator < "${workdir}/verify-v68.sql"
    fi
    if [ "${max_version}" -ge 69 ]; then
      migrator < "${workdir}/verify-v69.sql"
    fi
    if [ "${max_version}" -ge 73 ]; then
      migrator < "${workdir}/verify-v73.sql"
    fi
    if [ "${max_version}" -ge 74 ]; then
      migrator < "${workdir}/verify-v74.sql"
    fi
    if [ "${max_version}" -ge 79 ]; then
      migrator < "${workdir}/verify-v79.sql"
    fi
    if [ "${max_version}" -ge 80 ]; then
      migrator < "${workdir}/verify-v80.sql"
    fi
    if [ "${max_version}" -ge 85 ]; then
      migrator < "${workdir}/verify-v85.sql"
    fi
    if [ "${max_version}" -ge 86 ]; then
      migrator < "${workdir}/apply-v86.sql"
    fi
    if [ "${max_version}" -ge 87 ]; then
      migrator < "${workdir}/apply-v87.sql"
    fi
    if [ "${max_version}" -ge 88 ]; then
      migrator < "${workdir}/apply-v88.sql"
    fi
    if [ "${max_version}" -ge 89 ]; then
      migrator < "${workdir}/apply-v89.sql"
    fi
    if [ "${max_version}" -ge 90 ]; then
      migrator < "${workdir}/apply-v90.sql"
    fi
    if [ "${max_version}" -ge 91 ] && [ "$(migrator < "${workdir}/verify-v91.sql")" != "t" ]; then
      echo "[split] V91 property area schema or runtime privileges differ" >&2
      exit 1
    fi
    if [ "${max_version}" -ge 92 ] && [ "$(migrator < "${workdir}/verify-v92.sql")" != "t" ]; then
      echo "[split] V92 refund policy catalog or runtime privileges differ" >&2
      exit 1
    fi
    if [ "${max_version}" -ge 93 ] && [ "$(migrator < "${workdir}/verify-v93.sql")" != "t" ]; then
      echo "[split] V93 privacy notice or runtime privileges differ" >&2
      exit 1
    fi
    if [ "${max_version}" -ge 95 ]; then
      migrator < "${workdir}/apply-v95.sql"
      if [ "$(migrator < "${workdir}/verify-v95.sql")" != "t" ]; then
        echo "[split] V95 enterprise response privileges differ" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 96 ]; then
      migrator < "${workdir}/apply-v96.sql"
      if [ "$(migrator < "${workdir}/verify-v96.sql")" != "t" ]; then
        echo "[split] V96 legal withdrawal evidence privileges differ" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 97 ]; then
      migrator < "${workdir}/apply-v97.sql"
      if [ "$(migrator < "${workdir}/verify-v97.sql")" != "t" ]; then
        echo "[split] V97 requester notice columns or runtime privileges differ" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 98 ]; then
      migrator < "${workdir}/apply-v98.sql"
      if [ "$(migrator < "${workdir}/verify-v98.sql")" != "t" ]; then
        echo "[split] V98 billing original privileges differ" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 99 ]; then
      migrator < "${workdir}/apply-v99.sql"
      if [ "$(migrator < "${workdir}/verify-v99.sql")" != "t" ]; then
        echo "[split] V99 application mail retention privileges differ" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 100 ] && [ "$(migrator < "${workdir}/verify-v100.sql")" != "t" ]; then
      echo "[split] V100 customer reference indexes are missing or invalid" >&2
      exit 1
    fi
    if [ "${max_version}" -ge 101 ] && [ "$(migrator < "${workdir}/verify-v101.sql")" != "t" ]; then
      migrator < "${workdir}/backfill-v101.sql"
      migrator < "${workdir}/build-v101.sql"
      if [ "$(migrator < "${workdir}/verify-v101.sql")" != "t" ]; then
        echo "[split] V101 customer role relation column, triggers or values differ" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 103 ] && [ "$(migrator < "${workdir}/verify-v103.sql")" != "t" ]; then
      migrator -v index_version=103 < "${workdir}/build-customer-search-indexes.sql"
      if [ "$(migrator < "${workdir}/verify-v103.sql")" != "t" ]; then
        echo "[split] V103 customer office keyword cover index is missing or invalid" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 104 ] && [ "$(migrator < "${workdir}/verify-v104.sql")" != "t" ]; then
      echo "[split] V104 home visit and lease indexes are missing or invalid" >&2
      exit 1
    fi
    if [ "${max_version}" -ge 105 ] && [ "$(migrator < "${workdir}/verify-v105.sql")" != "t" ]; then
      echo "[split] V105 merge log office scope or contract list index differs" >&2
      exit 1
    fi
    if [ "${max_version}" -ge 106 ] && [ "$(migrator < "${workdir}/verify-v106.sql")" != "t" ]; then
      echo "[split] V106 home visit count cover indexes are missing or invalid" >&2
      exit 1
    fi
    if [ "${max_version}" -ge 107 ]; then
      migrator < "${workdir}/apply-v107.sql"
      migrator -v index_version=107 < "${workdir}/build-customer-search-indexes.sql"
      if [ "$(migrator < "${workdir}/verify-v107.sql")" != "t" ]; then
        echo "[split] V107 derived counts, merge roles or grants differ" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 109 ]; then
      migrator < "${workdir}/apply-v109.sql"
      migrator -v index_version=109 < "${workdir}/build-customer-search-indexes.sql"
      if [ "$(migrator < "${workdir}/verify-v109.sql")" != "t" ]; then
        migrator < "${workdir}/backfill-v109.sql"
        if [ "$(migrator < "${workdir}/verify-v109.sql")" != "t" ]; then
          echo "[split] V109 property search rows, preview index or grants differ" >&2
          exit 1
        fi
      fi
    fi
    if [ "${max_version}" -ge 110 ]; then
      migrator < "${workdir}/apply-v110.sql"
      if [ "$(migrator < "${workdir}/verify-v110.sql")" != "t" ]; then
        migrator < "${workdir}/backfill-v110.sql"
        if [ "$(migrator < "${workdir}/verify-v110.sql")" != "t" ]; then
          echo "[split] V110 고객 검색 자료 또는 권한이 원본과 다릅니다" >&2
          exit 1
        fi
      fi
    fi
    if [ "${max_version}" -ge 111 ] && [ "$(migrator < "${workdir}/verify-v111.sql")" != "t" ]; then
      migrator -v index_version=111 < "${workdir}/build-customer-search-indexes.sql"
      if [ "$(migrator < "${workdir}/verify-v111.sql")" != "t" ]; then
        echo "[split] V111 고객 보조 연락처 일치 색인이 없거나 유효하지 않습니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 112 ] && [ "$(migrator < "${workdir}/verify-v112.sql")" != "t" ]; then
      migrator < "${workdir}/reconcile-v112.sql"
      if [ "$(migrator < "${workdir}/verify-v112.sql")" != "t" ]; then
        echo "[split] V112 고객 병합 검색 표식 또는 색인이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 113 ]; then
      migrator < "${workdir}/apply-v113.sql"
      if [ "$(migrator < "${workdir}/verify-v113.sql")" != "t" ]; then
        echo "[split] V113 활성 매물 건수 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 114 ] && [ "$(migrator < "${workdir}/verify-v114.sql")" != "t" ]; then
      migrator < "${workdir}/build-v114.sql"
      if [ "$(migrator < "${workdir}/verify-v114.sql")" != "t" ]; then
        echo "[split] V114 역할 없는 활성 고객 검색 색인이 없거나 유효하지 않습니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 115 ]; then
      migrator < "${workdir}/backfill-v115.sql"
      migrator < "${workdir}/apply-v115.sql"
      if [ "$(migrator < "${workdir}/verify-v115.sql")" != "t" ]; then
        echo "[split] V115 고객 연락처 검색 색인, 데이터 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 116 ]; then
      migrator < "${workdir}/build-v116.sql"
      if [ "$(migrator < "${workdir}/verify-v116.sql")" != "t" ]; then
        echo "[split] V116 고객 이름 검색 또는 미완료 업무 색인이 유효하지 않습니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 117 ]; then
      migrator < "${workdir}/build-v117.sql"
      if [ "$(migrator < "${workdir}/verify-v117.sql")" != "t" ]; then
        echo "[split] V117 관계 없는 활성 고객 건수 색인이 유효하지 않습니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 118 ]; then
      migrator < "${workdir}/apply-v118.sql"
      if [ "$(migrator < "${workdir}/verify-v118.sql")" != "t" ]; then
        echo "[split] V118 고객 요약 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 119 ]; then
      migrator < "${workdir}/build-v119.sql"
      if [ "$(migrator < "${workdir}/verify-v119.sql")" != "t" ]; then
        echo "[split] V119 등록일 정렬 색인이 유효하지 않습니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 120 ]; then
      migrator < "${workdir}/apply-v120.sql"
      if [ "$(migrator < "${workdir}/verify-v120.sql")" != "t" ]; then
        echo "[split] V120 파일 보관 표 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 121 ]; then
      migrator < "${workdir}/build-v121.sql"
      if [ "$(migrator < "${workdir}/verify-v121.sql")" != "t" ]; then
        echo "[split] V121 사무소 검색 색인이 유효하지 않습니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 122 ]; then
      migrator < "${workdir}/apply-v122.sql"
      if [ "$(migrator < "${workdir}/verify-v122.sql")" != "t" ]; then
        echo "[split] V122 법적 고지 확인 기록 표 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 123 ]; then
      migrator < "${workdir}/apply-v123.sql"
      if [ "$(migrator < "${workdir}/verify-v123.sql")" != "t" ]; then
        echo "[split] V123 구성원 법적 신분 열 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 124 ]; then
      migrator < "${workdir}/apply-v124.sql"
      if [ "$(migrator < "${workdir}/verify-v124.sql")" != "t" ]; then
        echo "[split] V124 비회원 링크 동의 문구 항목 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 125 ]; then
      migrator < "${workdir}/apply-v125.sql"
      if [ "$(migrator < "${workdir}/verify-v125.sql")" != "t" ]; then
        echo "[split] V125 사무소 실결제 개방 이력 표 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 126 ]; then
      migrator < "${workdir}/build-v126.sql"
      if [ "$(migrator < "${workdir}/verify-v126.sql")" != "t" ]; then
        echo "[split] V126 매물 상세 주소 검색 색인이 유효하지 않습니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 127 ]; then
      migrator < "${workdir}/apply-v127.sql"
      if [ "$(migrator < "${workdir}/verify-v127.sql")" != "t" ]; then
        echo "[split] V127 업무 배정 이력·공동 담당 표 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if [ "${max_version}" -ge 128 ]; then
      migrator < "${workdir}/apply-v128.sql"
      if [ "$(migrator < "${workdir}/verify-v128.sql")" != "t" ]; then
        echo "[split] V128 모바일 기기 표 또는 권한이 원본과 다릅니다" >&2
        exit 1
      fi
    fi
    if (( max_version >= 130 )); then
      migrator < "$workdir/apply-v130.sql"
    fi
    # V131 changes the constraints on existing APP tables. No new grant.
    if (( max_version >= 132 )); then
      migrator < "$workdir/apply-v132.sql"
    fi
    for version in 133 134 136 137 138; do
      if (( max_version >= version )); then
        migrator < "$workdir/build-v$version.sql"
      fi
    done
    # V140 adds nullable columns only. V143, V145 and V148 leave their indexes to the online builds.
    for script in apply-v139 apply-v141 apply-v142 build-v143 apply-v144 build-v145 apply-v146 build-v148; do
      if (( max_version >= ${script##*-v} )); then
        migrator < "$workdir/$script.sql"
      fi
    done
    # V149 uses the existing V52 billing_invoice table grants for both runtimes.
    for version in ${ADDED_VERSIONS[@]+"${ADDED_VERSIONS[@]}"}; do
      (( max_version >= version )) || break
      for script in ${ADDED_STEPS[$version]}; do
        migrator < "$workdir/$script-v$version.sql"
      done
    done
    verify "$max_version"
    migrator -v covered="$max_version" < "$workdir/mark-split.sql"
    marker=$(migrator -c "SELECT obj_description('public.flyway_schema_history'::regclass, 'pg_class')")
    if [[ "$marker" != "sairo-split-grants-through=$max_version" ]]; then
      echo "[split] Flyway advanced while applying the grants; reapply the reviewed grant scripts" >&2
      exit 1
    fi
    echo "[split] grants applied through V${max_version}"
    ;;
  verify)
    verify
    ;;
  rollback)
    reviewed=$(reviewed_schema)
    if (( reviewed >= 130 )); then
      echo "[split] legacy runtime downgrade is not reviewed for V130+; keep the split roles" >&2
      exit 1
    fi
    migrator < "${workdir}/rollback-v52.sql"
    migrator <<<"COMMENT ON TABLE public.flyway_schema_history IS NULL;"
    echo "[split] runtime grants revoked and the coverage marker cleared"
    ;;
  disable-roles)
    admin <<<"ALTER ROLE sairo_member_runtime NOLOGIN; ALTER ROLE sairo_operator_runtime NOLOGIN;"
    echo "[split] runtime roles can no longer log in"
    ;;
  *)
    usage
    ;;
esac
