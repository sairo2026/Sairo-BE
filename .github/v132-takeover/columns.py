import json
import sys

import psycopg
from psycopg import sql


def connect(name):
    return psycopg.connect(
        host="127.0.0.1", dbname=name, user="boundary_admin", password="isolated-admin", autocommit=True)


def shape(connection):
    found = {}
    rows = connection.execute("""
        SELECT c.relname, a.attname, EXISTS (
            SELECT FROM pg_index i WHERE i.indrelid = c.oid AND i.indisprimary AND a.attnum = ANY (i.indkey))
        FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
        WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
          AND c.relname <> 'flyway_schema_history' ORDER BY 1, a.attnum""")
    for table, column, key in rows:
        found.setdefault(table, []).append([column, key])
    return found


def read(connection, tables):
    result = {}
    for table, columns in tables.items():
        keys = [sql.SQL("t.{}::text").format(sql.Identifier(name)) for name, key in columns if key]
        row_key = sql.SQL("concat_ws('|', {})").format(sql.SQL(", ").join(keys)) if keys else sql.SQL("''")
        sums = [sql.SQL("coalesce(sum(hashtextextended(coalesce(t.{}::text, E'\\x01') || '#' || {}, 0)::numeric), 0)::text")
                .format(sql.Identifier(name), row_key) for name, _ in columns]
        row = connection.execute(sql.SQL("SELECT count(*), {} FROM public.{} t").format(
            sql.SQL(", ").join(sums), sql.Identifier(table))).fetchone()
        result[table] = {"rows": row[0], "columns": dict(zip([name for name, _ in columns], row[1:]))}
    return result


def main():
    mode, database, path = sys.argv[1:4]
    with connect(database) as connection:
        if mode == "base":
            tables = shape(connection)
            json.dump({"shape": tables, "values": read(connection, tables)}, open(path, "w"))
            filled = [name for name in tables if connection.execute(
                sql.SQL("SELECT EXISTS (SELECT FROM public.{})").format(sql.Identifier(name))).fetchone()[0]]
            print(f"COLUMNS {database}: {len(tables)} tables, {len(filled)} with rows")
            return 0
        saved = json.load(open(path))
        if mode == "save":
            json.dump({"shape": saved["shape"], "values": read(connection, saved["shape"])}, open(sys.argv[4], "w"))
            return 0
        now = read(connection, saved["shape"])
    changed = 0
    limited = sys.argv[4:]
    columns = 0
    for table, before in saved["values"].items():
        if limited and not table.startswith(tuple(limited)):
            continue
        after = now[table]
        columns += len(before["columns"])
        names = [name for name in before["columns"] if before["columns"][name] != after["columns"][name]]
        if names or before["rows"] != after["rows"]:
            changed += 1
            print(f"CHANGED {database}.{table}: rows {before['rows']} -> {after['rows']}, columns {', '.join(names)}")
    print(f"COLUMNS_{'FAIL' if changed else 'PASS'} {database}: {columns} columns compared, {changed} tables changed")
    return 1 if changed else 0


sys.exit(main())
