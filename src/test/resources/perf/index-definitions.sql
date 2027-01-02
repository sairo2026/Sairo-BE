SELECT c.relname || '|' || i.indisvalid || '|' || i.indisready || '|'
    || pg_get_indexdef(i.indexrelid) AS definition
FROM pg_index i
JOIN pg_class c ON c.oid = i.indexrelid
JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = 'public'
ORDER BY c.relname COLLATE "C"
;
