#!/usr/bin/env bash
set -uo pipefail
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
cd "$1"
failed=0
for version in first next; do
  for file in prod/*.same prod/*.json; do
    name=$(basename "$file")
    if [ ! -f "$version/$name" ]; then echo "CHECK_FAIL $version has no $name"; failed=1; continue; fi
    if [[ "$name" == *.json ]]; then
      python3 "$here/offices.py" compare "$file" "$version/$name" "${name%.json} prod->$version" || failed=1
    elif diff "$file" "$version/$name"; then
      echo "CHECK_PASS ${name%.same} of $version equals the production source"
    else
      echo "CHECK_FAIL ${name%.same} of $version differs from the production source"
      failed=1
    fi
  done
done
exit "$failed"
