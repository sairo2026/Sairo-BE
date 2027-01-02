import json
import signal
import sys
import time

import psycopg

running = True


def stop(*_):
    global running
    running = False


signal.signal(signal.SIGTERM, stop)
held, waits = {}, {}
polls, widest, previous = 0, 0.0, None
with psycopg.connect(host="127.0.0.1", dbname=sys.argv[1], user="boundary_admin", password="isolated-admin",
                     autocommit=True) as connection:
    while running:
        now = time.time()
        if previous:
            widest = max(widest, now - previous)
        previous = now
        polls += 1
        for pid, user, transaction, relation, mode, granted, blockers in connection.execute("""
                SELECT l.pid, a.usename, l.virtualtransaction, coalesce(c.relname, l.locktype), l.mode, l.granted,
                       CASE WHEN NOT l.granted THEN pg_blocking_pids(l.pid)::text END
                FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid AND a.datname = current_database()
                LEFT JOIN pg_class c ON c.oid = l.relation
                WHERE (NOT l.granted) OR (a.usename = 'boundary_migrator' AND l.locktype = 'relation'
                    AND c.relkind IN ('r', 'p') AND c.relnamespace = 'public'::regnamespace
                    AND l.mode IN ('ShareLock', 'ShareRowExclusiveLock', 'ExclusiveLock', 'AccessExclusiveLock',
                                   'ShareUpdateExclusiveLock'))"""):
            target = held if granted else waits
            entry = target.setdefault((pid, user, transaction, relation, mode), [now, now, blockers])
            entry[1] = time.time()
        time.sleep(0.02)
json.dump({"polls": polls, "widest_gap": widest,
           "held": [[*key, *value] for key, value in held.items()],
           "waits": [[*key, *value] for key, value in waits.items()]}, open(sys.argv[2], "w"))
