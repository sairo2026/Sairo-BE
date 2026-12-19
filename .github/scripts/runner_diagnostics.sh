#!/usr/bin/env bash
set -uo pipefail

phase="${1:-}"
out="${B5_DIR:-b5-diagnostics}"
mkdir -p "$out"
failures="$out/diagnostic-failures.txt"

mark_failed() {
  printf 'B5_DIAGNOSTIC_FAILED:%s\n' "$1" >>"$failures"
}

step() {
  local name="$1"
  shift
  if ! "$@"; then
    mark_failed "$name"
  fi
  return 0
}

psql_pg() {
  docker exec pgcontainer psql -U postgres -XAtq -v ON_ERROR_STOP=1 "$@"
}

collect_runner_info() {
  {
    echo '## 러너'
    lscpu | grep -E 'Model name|^CPU\(s\)|Thread|Socket|MHz|L3'
    echo '## 디스크'
    lsblk -d -o NAME,ROTA,MODEL,SIZE,TYPE
    docker_root="$(docker info --format '{{.DockerRootDir}}')"
    echo "DockerRootDir=${docker_root} Driver=$(docker info --format '{{.Driver}}')"
    df -T "$docker_root" /tmp /dev/shm
    findmnt -T "$docker_root" -o TARGET,SOURCE,FSTYPE,OPTIONS
    echo '## pgcontainer 마운트(비어 있으면 컨테이너 쓰기 계층 = DockerRootDir 볼륨)'
    docker inspect pgcontainer --format '{{json .Mounts}} Tmpfs={{json .HostConfig.Tmpfs}} ShmSize={{.HostConfig.ShmSize}}'
    echo '## cgroup CPU 스로틀'
    cat /sys/fs/cgroup/sairoperf.slice/cpu.stat 2>/dev/null || true
  } >"$out/runner-info.txt" 2>&1
}

mark_tmpfs() {
  local root_fs pg_mounts pg_tmpfs
  root_fs="$(findmnt -n -o FSTYPE -T "$(docker info --format '{{.DockerRootDir}}')")" || return 1
  pg_mounts="$(docker inspect pgcontainer --format '{{len .Mounts}}')" || return 1
  pg_tmpfs="$(docker inspect pgcontainer --format '{{len .HostConfig.Tmpfs}}')" || return 1
  if [[ "$root_fs" == tmpfs || "$pg_tmpfs" != 0 ]]; then
    echo "PG_ON_TMPFS=true root_fs=${root_fs} tmpfs_mounts=${pg_tmpfs}" >>"$out/runner-info.txt"
  else
    echo "PG_ON_TMPFS=false root_fs=${root_fs} volume_mounts=${pg_mounts}" >>"$out/runner-info.txt"
  fi
}

collect_locale() {
  local count
  {
    echo '## PostgreSQL 로케일과 한글 트라이그램'
    psql_pg -d postgres -c "SELECT version()"
    psql_pg -d postgres -c "SELECT datname, datcollate, datctype, pg_encoding_to_char(encoding), datlocprovider FROM pg_database ORDER BY datname"
    psql_pg -d postgres -c "DROP DATABASE IF EXISTS b5diag" -c "CREATE DATABASE b5diag"
    psql_pg -d b5diag -c "CREATE EXTENSION IF NOT EXISTS pg_trgm" -c "SELECT show_trgm('없는고객')"
  } >"$out/runner-db-locale.txt" 2>&1
  count="$(psql_pg -d b5diag -c "SELECT cardinality(show_trgm('없는고객'))" 2>/dev/null | tail -1)"
  psql_pg -d postgres -c "DROP DATABASE IF EXISTS b5diag" >/dev/null 2>&1
  echo "korean_trigram_count=${count}" >>"$out/runner-db-locale.txt"
  if ! [[ "$count" =~ ^[1-9][0-9]*$ ]]; then
    echo "B5_DIAGNOSTIC_FAILED:korean-trigram 한글 트라이그램이 생성되지 않았습니다." >>"$out/runner-db-locale.txt"
    return 1
  fi
}

enable_io_timing() {
  psql_pg -d postgres -c "ALTER SYSTEM SET track_io_timing = on" -c "SELECT pg_reload_conf()" >"$out/track-io-timing.txt" &&
    psql_pg -d postgres -c "SHOW track_io_timing" >>"$out/track-io-timing.txt"
}

snapshot_io() {
  psql_pg -d postgres -c "SELECT backend_type, object, context, reads, read_time FROM pg_stat_io WHERE reads > 0 ORDER BY backend_type, object, context" >"$out/$1"
}

install_tools() {
  local attempt
  for attempt in 1 2 3; do
    if sudo apt-get update -qq && sudo apt-get install -y -qq fio sysstat jq >"$out/apt-install.log" 2>&1; then
      return 0
    fi
    sleep 5
  done
  return 1
}

run_fio() {
  local dir="$1" label="$2" name="$3" rw="$4" bs="$5" depth="$6"
  sudo sh -c 'printf "%s\n" 3 > /proc/sys/vm/drop_caches'
  sudo fio --name="$name" --directory="$dir" --size=1g --rw="$rw" --bs="$bs" --iodepth="$depth" \
    --ioengine=libaio --direct=1 --runtime=30 --time_based --randrepeat=0 --group_reporting \
    --output-format=json >"$out/fio-${label}-${name}.json" || return 1
  jq -r --arg n "${label}:${name}" --arg rw "$rw" --arg bs "$bs" --arg d "$depth" \
    '.jobs[0].read | [$n,$rw,$bs,$d,(.iops|floor),(.bw|floor),
      ((.clat_ns.percentile["50.000000"]//0)/1000|floor),
      ((.clat_ns.percentile["95.000000"]//0)/1000|floor),
      ((.clat_ns.percentile["99.000000"]//0)/1000|floor)] | @csv' "$out/fio-${label}-${name}.json" >>"$out/runner-fio.csv"
}

fio_suite() {
  local dir="$1" label="$2" job
  sudo mkdir -p "$dir" && sudo chmod 777 "$dir" || return 1
  for job in "rand4k-qd1 randread 4k 1" "rand8k-qd1 randread 8k 1" "rand8k-qd8 randread 8k 8" "seq1m-qd8 read 1m 8"; do
    # shellcheck disable=SC2086
    step "fio-${label}-${job%% *}" run_fio "$dir" "$label" $job
  done
  sudo rm -rf "$dir"
}

fio_all() {
  local docker_root instance_mount
  echo 'job,rw,bs,iodepth,iops,bw_kib_s,clat_p50_us,clat_p95_us,clat_p99_us' >"$out/runner-fio.csv"
  docker_root="$(docker info --format '{{.DockerRootDir}}')" || return 1
  fio_suite "$docker_root/b5fio" docker-root
  instance_mount="$(lsblk -n -o MOUNTPOINT /dev/nvme1n1 2>/dev/null | grep -m1 '^/')"
  if [[ -n "$instance_mount" && "$instance_mount" != "$docker_root"* ]]; then
    fio_suite "$instance_mount/b5fio" instance-store
  else
    echo "instance-store: 마운트된 인스턴스 스토어가 없어 건너뜁니다(진단 선택 항목)" >"$out/runner-fio-note.txt"
  fi
}

start_iostat() {
  command -v iostat >/dev/null || return 1
  setsid nohup iostat -x -d -t 1 >"$out/iostat.txt" 2>&1 &
  echo $! >"$out/iostat.pid"
}

case "$phase" in
  pre)
    if [[ "${GITHUB_ACTIONS:-}" != true || "${RUNNER_OS:-}" != Linux ]]; then
      mark_failed non-linux-runner
      exit 0
    fi
    step runner-info collect_runner_info
    step tmpfs-mark mark_tmpfs
    step locale collect_locale
    step track-io-timing enable_io_timing
    step pg-stat-io-before snapshot_io pg-stat-io-before.txt
    if install_tools; then
      step fio fio_all
    else
      mark_failed fio-install
    fi
    step iostat start_iostat
    date -u +%s.%N >"$out/diagnostics-start.epoch"
    ;;
  post)
    if [[ -f "$out/iostat.pid" ]]; then
      kill "$(cat "$out/iostat.pid")" 2>/dev/null
    fi
    step pg-stat-io-after snapshot_io pg-stat-io-after.txt
    cat /sys/fs/cgroup/sairoperf.slice/cpu.stat >"$out/cgroup-cpu-stat-after.txt" 2>/dev/null
    ;;
  *)
    mark_failed bad-phase
    ;;
esac
exit 0
