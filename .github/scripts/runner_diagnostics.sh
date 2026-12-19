#!/usr/bin/env bash
set -euo pipefail

if [[ "${GITHUB_ACTIONS:-}" != true || "${RUNNER_OS:-}" != Linux ]]; then
  echo '러너 진단은 GitHub Actions Linux 러너에서만 실행합니다.' >&2
  exit 1
fi

phase="${1:?usage: runner_diagnostics.sh pre|post}"
out="${B5_DIR:-b5-diagnostics}"
mkdir -p "$out"

psql_pg() {
  docker exec pgcontainer psql -U postgres -XAtq -v ON_ERROR_STOP=1 "$@"
}

case "$phase" in
  pre)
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
    root_fs="$(findmnt -n -o FSTYPE -T "$(docker info --format '{{.DockerRootDir}}')")"
    pg_mounts="$(docker inspect pgcontainer --format '{{len .Mounts}}')"
    pg_tmpfs="$(docker inspect pgcontainer --format '{{len .HostConfig.Tmpfs}}')"
    if [[ "$root_fs" == tmpfs || "$pg_tmpfs" != 0 ]]; then
      echo "PG_ON_TMPFS=true root_fs=${root_fs} tmpfs_mounts=${pg_tmpfs}" >>"$out/runner-info.txt"
    else
      echo "PG_ON_TMPFS=false root_fs=${root_fs} volume_mounts=${pg_mounts}" >>"$out/runner-info.txt"
    fi

    {
      echo '## PostgreSQL 로케일과 한글 트라이그램'
      psql_pg -d postgres -c "SHOW lc_ctype" -c "SHOW lc_collate" -c "SELECT version()"
      psql_pg -d postgres -c "SELECT datname, datcollate, datctype, encoding FROM pg_database WHERE datname = 'sairo'"
      psql_pg -d postgres -c "DROP DATABASE IF EXISTS b5diag" -c "CREATE DATABASE b5diag"
      psql_pg -d b5diag -c "CREATE EXTENSION IF NOT EXISTS pg_trgm" -c "SELECT show_trgm('없는고객')" -c "SELECT cardinality(show_trgm('없는고객'))"
      psql_pg -d postgres -c "DROP DATABASE IF EXISTS b5diag"
    } >"$out/runner-db-locale.txt" 2>&1
    count="$(psql_pg -d postgres -c "CREATE DATABASE b5diag" >/dev/null 2>&1; psql_pg -d b5diag -c "CREATE EXTENSION IF NOT EXISTS pg_trgm" -c "SELECT cardinality(show_trgm('없는고객'))" | tail -1; psql_pg -d postgres -c "DROP DATABASE IF EXISTS b5diag" >/dev/null 2>&1)"
    echo "korean_trigram_count=${count}" >>"$out/runner-db-locale.txt"
    if ! [[ "$count" =~ ^[1-9][0-9]*$ ]]; then
      echo "B5_DIAGNOSTIC_FAILED: 한글 트라이그램이 생성되지 않는 로케일입니다." >>"$out/runner-db-locale.txt"
    fi

    psql_pg -d postgres -c "ALTER SYSTEM SET track_io_timing = on" -c "SELECT pg_reload_conf()" >"$out/track-io-timing.txt"
    psql_pg -d postgres -c "SHOW track_io_timing" >>"$out/track-io-timing.txt"
    psql_pg -d postgres -c "SELECT backend_type, object, context, reads, read_time FROM pg_stat_io WHERE reads > 0 ORDER BY backend_type, object, context" >"$out/pg-stat-io-before.txt"

    sudo apt-get install -y -qq fio sysstat jq >/dev/null
    docker_root="$(docker info --format '{{.DockerRootDir}}')"
    fio_dir="$docker_root/b5fio"
    sudo mkdir -p "$fio_dir"
    sudo chmod 777 "$fio_dir"
    : >"$out/runner-fio.csv"
    echo 'job,rw,bs,iodepth,iops,bw_kib_s,clat_p50_us,clat_p95_us,clat_p99_us' >"$out/runner-fio.csv"
    run_fio() {
      local name="$1" rw="$2" bs="$3" depth="$4"
      sudo sh -c 'printf "%s\n" 3 > /proc/sys/vm/drop_caches'
      fio --name="$name" --directory="$fio_dir" --size=1g --rw="$rw" --bs="$bs" --iodepth="$depth" \
        --ioengine=libaio --direct=1 --runtime=30 --time_based --randrepeat=0 --group_reporting \
        --output-format=json >"$out/fio-$name.json"
      jq -r --arg n "$name" --arg rw "$rw" --arg bs "$bs" --arg d "$depth" \
        '.jobs[0].read | [$n,$rw,$bs,$d,(.iops|floor),(.bw|floor),
          ((.clat_ns.percentile["50.000000"]//0)/1000|floor),
          ((.clat_ns.percentile["95.000000"]//0)/1000|floor),
          ((.clat_ns.percentile["99.000000"]//0)/1000|floor)] | @csv' "$out/fio-$name.json" >>"$out/runner-fio.csv"
    }
    run_fio rand4k-qd1 randread 4k 1
    run_fio rand8k-qd1 randread 8k 1
    run_fio rand8k-qd8 randread 8k 8
    run_fio seq1m-qd8 read 1m 8
    sudo rm -rf "$fio_dir"

    setsid nohup iostat -x -d -t 1 >"$out/iostat.txt" 2>&1 &
    echo $! >"$out/iostat.pid"
    date -u +%s.%N >"$out/diagnostics-start.epoch"
    ;;
  post)
    if [[ -f "$out/iostat.pid" ]]; then
      kill "$(cat "$out/iostat.pid")" 2>/dev/null || true
    fi
    psql_pg -d postgres -c "SELECT backend_type, object, context, reads, read_time FROM pg_stat_io WHERE reads > 0 ORDER BY backend_type, object, context" >"$out/pg-stat-io-after.txt" || true
    cat /sys/fs/cgroup/sairoperf.slice/cpu.stat >"$out/cgroup-cpu-stat-after.txt" 2>/dev/null || true
    ;;
  *)
    echo 'phase는 pre 또는 post여야 합니다.' >&2
    exit 2
    ;;
esac
