#!/usr/bin/env bash
set -euo pipefail

log_file=$(mktemp)
trap 'rm -f -- "${log_file}"' EXIT

log_status=0
run_gradle() {
  local -a result
  if ./gradlew --console=plain "$@" 2>&1 | tee "${log_file}"; then
    return 0
  else
    result=("${PIPESTATUS[@]}")
  fi
  log_status="${result[1]}"
  if [ "${log_status}" -ne 0 ]; then
    return "${log_status}"
  fi
  return "${result[0]}"
}

if run_gradle "$@"; then
  exit 0
else
  status=$?
fi

if [ "${log_status}" -ne 0 ] ||
   ! grep -Eq "Could not (GET|HEAD) 'https://repo\\.maven\\.apache\\.org/maven2/[^']+'\\. Received status code 429 " "${log_file}"; then
  exit "${status}"
fi

formatter_limited=false
spring_boot_limited=false
plugin_classpath_limited=false
if grep -Eq "Could not (GET|HEAD) 'https://repo\\.maven\\.apache\\.org/maven2/com/google/googlejavaformat/google-java-format/[^']+'\\. Received status code 429 " "${log_file}"; then
  formatter_limited=true
fi
if grep -Eq "Could not (GET|HEAD) 'https://repo\\.maven\\.apache\\.org/maven2/org/springframework/boot/[^']+'\\. Received status code 429 " "${log_file}"; then
  spring_boot_limited=true
fi
if grep -Eq "Could not resolve all (files|artifacts) for configuration 'classpath'" "${log_file}"; then
  plugin_classpath_limited=true
fi

printf '%s\n' 'Maven Central returned HTTP 429. Checking the existing Gradle dependency cache with the same tasks.'
if run_gradle "$@" --offline; then
  exit 0
else
  status=$?
fi

if [ "${log_status}" -ne 0 ] ||
   ! grep -Eq 'No cached (version|resource)( of)? .+ available for offline mode' "${log_file}"; then
  exit "${status}"
fi

printf '%s\n' 'The Gradle cache lacks a required dependency. Retrying the same online tasks once after 30 seconds.'
sleep 30
if [ "${formatter_limited}" = true ] &&
   grep -Eq 'No cached version of com\.google\.googlejavaformat:google-java-format:[^ ]+ available for offline mode' "${log_file}"; then
  printf '%s\n' 'Resolving the pinned formatter through the other official Maven Central HTTPS endpoint.'
  export SAIRO_GRADLE_FORMATTER_CENTRAL_ALTERNATE=true
fi
if [ "${spring_boot_limited}" = true ] &&
   grep -Eq 'No cached version of org\.springframework\.boot:[^ ]+ available for offline mode' "${log_file}"; then
  printf '%s\n' 'Resolving Spring Boot dependencies through the other official Maven Central HTTPS endpoint.'
  export SAIRO_GRADLE_BOOT_CENTRAL_ALTERNATE=true
fi
if [ "${plugin_classpath_limited}" = true ]; then
  printf '%s\n' 'Resolving affected plugin classpath dependencies through official Maven Central HTTPS.'
  export SAIRO_GRADLE_PLUGIN_CENTRAL_ALTERNATE=true
fi
./gradlew --console=plain "$@"
