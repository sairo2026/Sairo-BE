settle_trial() {
  local name="$1" sha="$2" failed="$3" verdict=통과
  if (( failed )); then
    verdict=미달
  fi
  printf '%s\n' "$verdict" > "$PUBLISH/$name/verdict.txt" || return 1
  if [[ "$name" == *-s && "$PERF_ENFORCE" == true && "$sha" != "$HEAD_SHA" ]]; then
    printf -- '- %s 비교 대상 %s: %s (후보 판정에 넣지 않음)\n' "$name" "$sha" "$verdict" >> "$PUBLISH/verdicts.txt" || return 1
    if (( failed )); then
      echo "::warning title=비교 대상 미달::$name ${sha:0:8} 기준 미달. 후보 판정과 따로 적는다."
    fi
    return 0
  fi
  printf -- '- %s 후보 %s: %s\n' "$name" "$sha" "$verdict" >> "$PUBLISH/verdicts.txt" || return 1
  return "$(( failed ? 1 : 0 ))"
}
