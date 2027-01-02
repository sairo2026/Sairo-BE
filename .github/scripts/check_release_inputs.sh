#!/usr/bin/env bash
set -euo pipefail

[[ "${ENFORCE_OVERLAP_SLO:-false}" == true ]] || exit 0
if [[ "${MODE:-}" != distinct-same-read-26 ]]; then
  echo "정식 판정은 distinct-same-read-26만 받는다: ${MODE:-없음}" >&2
  exit 1
fi
if [[ ! "${BASE_SHA:-}" =~ ^[0-9a-f]{40}$ ]]; then
  echo '정식 판정은 비교 대상의 전체 SHA를 직접 적어야 한다.' >&2
  exit 1
fi
