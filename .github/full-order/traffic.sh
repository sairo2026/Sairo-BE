#!/usr/bin/env bash
while :; do
  for path in /api/me /api/ops/me; do
    echo "$(/usr/bin/date +%s.%N) $path $(/usr/bin/curl -s -o /dev/null -w '%{http_code}' -m 15 "http://127.0.0.1:8088$path")"
  done
  sleep 0.2
done
