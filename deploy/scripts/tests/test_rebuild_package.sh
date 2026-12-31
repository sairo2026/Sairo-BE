#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
temp="$(mktemp -d)"
trap 'rm -rf -- "$temp"' EXIT
export GITHUB_OUTPUT="$temp/out"
script="$root/deploy/scripts/package-digest.sh"
rebuild="$root/deploy/scripts/rebuild-package.sh"
expect_denied() {
  if "$@" > /dev/null 2>&1; then
    echo "Unexpected acceptance" >&2
    exit 1
  fi
}
(
  cd "$temp"
  mkdir -p build/libs
  expect_denied bash "$script" candidate
  touch build/libs/first.jar
  expect_denied bash "$script" candidate
  printf '%s' demo > build/libs/first.jar
  expect_denied bash "$script" other
  bash "$script" candidate
  bash "$script" fallback
  cp build/libs/{first,second}.jar
  expect_denied bash "$script" candidate
)
cd "$root"
digest="$(printf demo | sha256sum | cut -d ' ' -f1)"
printf 'candidate=%s\nfallback=%s\n' "$digest" "$digest" | cmp - "$GITHUB_OUTPUT"
sha="$(git rev-parse HEAD)"
export TRACE="$temp/trace"
mkdir "$temp/bin"
cat > "$temp/bin/docker" <<'MOCK'
#!/usr/bin/env bash
set -euo pipefail
echo "$1" >> "$TRACE"
case "$1" in
  run)
    tar tf - > /dev/null
    [[ "$*" != *GITHUB_TOKEN* && "$*" != *AWS_* && "$*" != *--mount* ]]
    printf '%s' demo
    ;;
  build) ;;
  image) printf demo | sha256sum | cut -d ' ' -f1 ;;
  *) exit 2 ;;
esac
MOCK
chmod +x "$temp/bin/docker"
export PATH="$temp/bin:$PATH"
[[ "$(command -v docker)" == "$temp/bin/docker" ]]
expect_denied bash "$rebuild" "$sha" missing
expect_denied bash "$rebuild" 0000000000000000000000000000000000000000 "$digest"
[[ ! -e "$TRACE" ]]
expect_denied bash "$rebuild" "$sha" "$(printf '%064d' 0)"
printf 'run\n' | cmp - "$TRACE"
bash "$rebuild" "$sha" "$digest"
printf 'run\nrun\nbuild\nimage\n' | cmp - "$TRACE"
echo 'Package and source checks passed'
