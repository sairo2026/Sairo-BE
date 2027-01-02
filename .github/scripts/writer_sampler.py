import subprocess
import sys
import time
from pathlib import Path

QUERIES = (
    "SELECT 'io', now.ms, backend_type, object, context, reads, writes, writebacks, extends, fsyncs,"
    " round(write_time::numeric, 1), round(fsync_time::numeric, 1)"
    " FROM pg_stat_io, now WHERE coalesce(writes, 0) + coalesce(extends, 0) + coalesce(fsyncs, 0) > 0",
    "SELECT 'bgwriter', now.ms, buffers_clean, maxwritten_clean, buffers_alloc FROM pg_stat_bgwriter, now",
    "SELECT 'checkpointer', now.ms, num_timed, num_requested, buffers_written,"
    " write_time, sync_time FROM pg_stat_checkpointer, now",
    "SELECT 'wal', now.ms, wal_records, wal_fpi, wal_bytes, wal_write, wal_sync FROM pg_stat_wal, now",
    "SELECT 'activity', now.ms, pid, backend_type, datname, state, wait_event_type, wait_event,"
    " round(extract(epoch FROM clock_timestamp() - query_start)::numeric * 1000),"
    " left(regexp_replace(query, '\\s+', ' ', 'g'), 200)"
    " FROM pg_stat_activity, now WHERE pid <> pg_backend_pid()"
    " AND (state IS DISTINCT FROM 'idle' OR backend_type = 'autovacuum worker')",
    "SELECT 'vacuum', now.ms, v.pid, v.relid, v.phase, v.heap_blks_total, v.heap_blks_scanned,"
    " v.heap_blks_vacuumed, v.index_vacuum_count"
    " FROM now, pg_stat_progress_vacuum v",
    "SELECT 'analyze', now.ms, a.pid, a.relid, a.phase, a.sample_blks_total, a.sample_blks_scanned"
    " FROM now, pg_stat_progress_analyze a",
)
STATEMENTS = (
    "SELECT 'statement', now.ms, calls, rows, shared_blks_dirtied, shared_blks_written, wal_bytes,"
    " round(total_exec_time::numeric, 1), left(regexp_replace(query, '\\s+', ' ', 'g'), 200)"
    " FROM now, pg_stat_statements WHERE dbid = (SELECT oid FROM pg_database"
    " WHERE datname = '{}') ORDER BY wal_bytes DESC LIMIT 40"
)
NOW = "WITH now AS (SELECT (extract(epoch FROM clock_timestamp()) * 1000)::bigint AS ms) "


def database(name, target, stop):
    with open(target, "w", encoding="utf-8") as out:
        psql = subprocess.Popen(
            ["psql", "-X", "-q", "-At", "-F", "|", "-d", "postgres"],
            stdin=subprocess.PIPE, stdout=out, stderr=subprocess.STDOUT, text=True)
        tick = 0
        while not stop.exists():
            queries = QUERIES + ((STATEMENTS.format(name),) if tick % 5 == 0 else ())
            psql.stdin.write("".join(NOW + query + ";\n" for query in queries))
            psql.stdin.flush()
            tick += 1
            time.sleep(1)
        psql.stdin.close()
        psql.wait(20)


def processes(group, target, stop):
    names = ("wchar", "syscw", "read_bytes", "write_bytes", "cancelled_write_bytes")
    with open(target, "w", encoding="utf-8", buffering=1) as out:
        out.write("epoch_ms|pid|title|" + "|".join(names) + "\n")
        last = {}
        while not stop.exists():
            ms = time.time_ns() // 1000000
            for pid in (Path(group) / "cgroup.procs").read_text().split():
                try:
                    title = Path("/proc", pid, "cmdline").read_bytes().replace(b"\0", b" ").decode(errors="replace")
                    found = dict(row.split(": ") for row in Path("/proc", pid, "io").read_text().splitlines())
                except (FileNotFoundError, ProcessLookupError):
                    continue
                values = [found[name] for name in names]
                if last.get(pid) != values:
                    last[pid] = values
                    out.write("|".join([str(ms), pid, " ".join(title.split())[:160].replace("|", "/"), *values]) + "\n")
            time.sleep(0.25)


if __name__ == "__main__":
    mode, source, target, stop = sys.argv[1], sys.argv[2], sys.argv[3], Path(sys.argv[4])
    {"db": database, "proc": processes}[mode](source, target, stop)
