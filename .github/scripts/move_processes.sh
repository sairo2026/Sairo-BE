move_processes() {
  local origin="$1" target="$2" label="$3" report="$4"
  local moved=0 ended=0 left=0 members member listing result=성공
  for _ in {1..20}; do
    if ! listing="$(sudo cat "$origin/cgroup.procs")"; then
      [[ ! -e "$origin" ]] || result="목록을 읽지 못함"
      break
    fi
    [[ -n "$listing" ]] || break
    readarray -t members <<< "$listing"
    for member in "${members[@]}"; do
      if echo "$member" | sudo tee "$target/cgroup.procs" > /dev/null; then
        moved=$((moved + 1))
      elif [[ ! -e "/proc/$member" ]]; then
        ended=$((ended + 1))
      fi
    done
    sleep 0.1
  done
  if [[ "$result" == 성공 && -e "$origin" ]]; then
    if listing="$(sudo cat "$origin/cgroup.procs")"; then
      left="$(grep -c . <<< "$listing")"
    elif [[ -e "$origin" ]]; then
      result="목록을 읽지 못함"
    fi
  fi
  if (( left > 0 )); then result="남은 프로세스 있음"; fi
  if (( moved == 0 )); then result="옮긴 프로세스 없음"; fi
  printf '%s 프로세스 이동 %s: 옮김 %s개, 그사이 끝남 %s개, 남음 %s개\n' \
    "$label" "$result" "$moved" "$ended" "$left" | tee -a "$report"
  [[ "$result" == 성공 ]]
}
