SELECT concat_ws('|', 'at', (extract(epoch FROM clock_timestamp()) * 1000)::bigint) AS line
UNION ALL
SELECT concat_ws('|', 'relation', c.relkind, coalesce(p.relname, c.relname), c.relname,
    pg_stat_get_blocks_fetched(c.oid) - pg_stat_get_blocks_hit(c.oid),
    pg_stat_get_blocks_hit(c.oid))
FROM pg_class c
LEFT JOIN pg_index i ON i.indexrelid = c.oid
LEFT JOIN pg_class p ON p.oid = i.indrelid
WHERE c.relkind IN ('r', 'i', 't') AND pg_stat_get_blocks_fetched(c.oid) > 0
UNION ALL
SELECT concat_ws('|', 'buffer', coalesce(p.relname, c.relname), c.relname, count(*))
FROM pg_buffercache b
JOIN pg_class c ON b.relfilenode = pg_relation_filenode(c.oid)
LEFT JOIN pg_index i ON i.indexrelid = c.oid
LEFT JOIN pg_class p ON p.oid = i.indrelid
WHERE b.reldatabase = (SELECT oid FROM pg_database WHERE datname = current_database())
GROUP BY p.relname, c.relname
UNION ALL
SELECT concat_ws('|', 'io', backend_type, object, context, coalesce(reads, 0),
    round(coalesce(read_time, 0)::numeric, 3), coalesce(writes, 0),
    round(coalesce(write_time, 0)::numeric, 3), coalesce(evictions, 0))
FROM pg_stat_io WHERE coalesce(reads, 0) + coalesce(writes, 0) > 0
UNION ALL
SELECT concat_ws('|', 'statement', userid, queryid, toplevel, calls,
    round(total_exec_time::numeric, 3), shared_blks_hit, shared_blks_read,
    round(shared_blk_read_time::numeric, 3),
    replace(regexp_replace(left(query, 500), '\s+', ' ', 'g'), '|', '/'))
FROM pg_stat_statements
WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())
;
