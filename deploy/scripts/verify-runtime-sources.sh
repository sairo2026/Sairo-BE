#!/usr/bin/env bash
set -euo pipefail
deployed_sha=cbdd0097a399d8fe2ec36217a56aca17311d6646
git -C runtime-app fetch --no-tags --depth=1 origin "$deployed_sha"
purger=src/main/java/com/sairo/be/domain/legal/service/OfficeDataPurger.java
git -C runtime-app diff --exit-code "$deployed_sha" HEAD -- . \
  ':(exclude)Dockerfile' ':(exclude).dockerignore' ':(exclude)deploy/**' \
  ':(exclude)src/main/resources/db/migration/**' ":(exclude)$purger"
# V127 adds sharing data. The rollback runtime must purge it too.
git -C runtime-app show "${deployed_sha}:$purger" | awk '
  { print }
  /new Step\("task", "office_id = :o", null\),/ {
    print "          new Step(\"work_assignment_event\", \"office_id = :o\", null),"
    print "          new Step(\"work_share\", \"office_id = :o\", null),"
  }
' | cmp - "runtime-app/$purger"
diff -qr src/main/resources/db/migration runtime-app/src/main/resources/db/migration
diff -qr --exclude=compat-runtime-sha --exclude=connection-limits.sql --exclude=create-runtime-roles.sql \
  deploy/db-runtime runtime-app/deploy/db-runtime
without_limits='s/CONNECTION LIMIT [0-9]+/CONNECTION LIMIT/'
cmp <(sed -E "$without_limits" deploy/db-runtime/create-runtime-roles.sql) \
  <(sed -E "$without_limits" runtime-app/deploy/db-runtime/create-runtime-roles.sql)
cmp Dockerfile runtime-app/Dockerfile
cmp .dockerignore runtime-app/.dockerignore
cmp deploy/scripts/run-ci-gradle.sh runtime-app/deploy/scripts/run-ci-gradle.sh
