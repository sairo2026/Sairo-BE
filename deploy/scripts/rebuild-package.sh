#!/usr/bin/env bash
# Pass only a digest between runners. Never publish a boot jar or a Docker archive.
set -euo pipefail
revision="${1:?revision required}"
expected="${2:?package digest required}"
[[ "$revision" =~ ^[0-9a-f]{40}$ && "$expected" =~ ^[0-9a-f]{64}$ ]]
[[ "$(git rev-parse HEAD)" == "$revision" ]]
recipe="$(git show HEAD:Dockerfile | sed -E 's/^(LABEL agency\.sairo\.runtime-schema-through=)"[1-9][0-9]{2}"$/\1"N"/' | sha256sum)"
[[ "${recipe%% *}" == 03970b71cd433ef08fd859439491f7a10cddc4f476386473b8c4c93ebabaf385 ]]
schema="$(git show HEAD:Dockerfile | sed -nE 's/^LABEL agency\.sairo\.runtime-schema-through="([1-9][0-9]{2})"$/\1/p')"
latest="$(git ls-tree --name-only HEAD src/main/resources/db/migration/ | sed -nE 's#^.*/V([0-9]+)__.*\.sql$#\1#p' | sort -n | tail -n 1)"
[[ -n "$schema" && "$schema" == "$latest" ]]
python3 -B "$(dirname "$0")/check_grant_bundle.py" >&2
[[ "$(git rev-parse HEAD:.dockerignore)" == 5bf54725aa50f6f78f92ecf32e287c635403c184 ]]
jdk=eclipse-temurin:21.0.13.1_2-jdk@sha256:cc9c4fb30bc63de16c227ac3c69f237a10537449ed7ab29fae21c6441470f69c
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
# The builder receives a source archive on stdin. No host volumes, Docker
# socket, runner environment, workspace credentials or Actions command files.
if ! git archive "$revision" gradle gradlew build.gradle settings.gradle src deploy/scripts/run-ci-gradle.sh |
  docker run --rm -i --cap-drop=ALL --security-opt=no-new-privileges \
    --user 10001:10001 -e HOME=/tmp -e GRADLE_USER_HOME=/tmp/.gradle \
    --workdir /tmp "$jdk" bash -euo pipefail -c '
      mkdir project
      cd project
      tar -xf -
      bash deploy/scripts/run-ci-gradle.sh bootJar --no-daemon >&2
      jars=(build/libs/*.jar)
      [[ "${#jars[@]}" == 1 && -s "${jars[0]}" ]]
      cat "${jars[0]}"
    ' > "$work/candidate.jar" 2> "$work/build.log"; then
  echo "Isolated package rebuild failed" >&2
  exit 1
fi
[[ -s "$work/candidate.jar" ]]
printf '%s  %s\n' "$expected" "$work/candidate.jar" | sha256sum -c --status - || {
  echo "Package differs from the unprivileged build" >&2
  exit 1
}
mkdir -p "$work/context/app/build/libs"
mv -- "$work/candidate.jar" "$work/context/app/build/libs/application.jar"
docker build --pull --build-context "build=$work/context" \
  --label "org.opencontainers.image.revision=$revision" \
  --label "agency.sairo.package-sha256=$expected" \
  -t "sairo-be:$revision" .
[[ "$(docker image inspect -f '{{index .Config.Labels "agency.sairo.package-sha256"}}' "sairo-be:$revision")" == "$expected" ]]
