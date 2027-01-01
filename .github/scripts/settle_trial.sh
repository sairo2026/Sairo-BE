release_control() {
  local variant="$1" enforce="$2" base_tree="$3" head_tree="$4"
  [[ "$variant" == s && "$enforce" == true && -n "$base_tree" && -n "$head_tree" && "$base_tree" != "$head_tree" ]]
}

settle_trial() {
  local name="$1" sha="$2" control="$3" complete="$4" failed="$5" verdict=통과 role=후보
  if [[ "$control" == true ]]; then
    role='비교 대상'
  fi
  if [[ "$complete" != true ]]; then
    verdict=미완결
  elif [[ "$failed" != 0 ]]; then
    verdict=미달
  fi
  printf '%s\n' "$verdict" > "$PUBLISH/$name/verdict.txt" || return 1
  printf -- '- %s %s %s: %s\n' "$name" "$role" "$sha" "$verdict" >> "$PUBLISH/verdicts.txt" || return 1
  if [[ "$verdict" == 통과 ]]; then
    return 0
  fi
  if [[ "$control" == true && "$verdict" == 미달 ]]; then
    echo "::warning title=비교 대상 미달::$name ${sha:0:8} 기준 미달. 후보 판정과 따로 적는다."
    return 0
  fi
  return 1
}
