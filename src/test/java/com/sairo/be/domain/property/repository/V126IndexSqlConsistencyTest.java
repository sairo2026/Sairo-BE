package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class V126IndexSqlConsistencyTest {

  private static final Path RUNTIME = Path.of("deploy/db-runtime");
  private static final Path MIGRATION =
      Path.of("src/main/resources/db/migration/V126__index_property_address_detail_search.sql");

  private static String read(Path path) throws IOException {
    return Files.readString(path).replace("\r\n", "\n");
  }

  private static String squeezed(String text) {
    return text.replaceAll("\\s+", "");
  }

  private static String searchExpression() {
    String sql =
        PropertyReadRepository.propertyFieldKeywordMatches(
            "lower(p.name)", "lower(coalesce(p.address, ''))", true);
    int start = sql.indexOf("lower(regexp_replace(coalesce(p.address_detail");
    int end = sql.indexOf(" LIKE :unitKeyword");
    assertThat(start).isGreaterThanOrEqualTo(0).isLessThan(end);
    return squeezed(sql.substring(start, end).replace("p.address_detail", "address_detail"));
  }

  @Test
  void 색인_식은_검색_코드의_식과_모든_SQL_파일에서_같다() throws IOException {
    String expression = searchExpression();
    assertThat(squeezed(read(MIGRATION))).contains(expression);
    assertThat(squeezed(read(RUNTIME.resolve("build-v126.sql")))).contains(expression);
    assertThat(squeezed(read(RUNTIME.resolve("verify-v126-index.sql")))).contains(expression);
    assertThat(squeezed(read(RUNTIME.resolve("verify-v126.sql")))).contains(expression);
  }

  @Test
  void 마이그레이션은_이미_있는_유효한_색인은_건너뛰고_무효_색인은_실패한다() throws IOException {
    String sql = read(MIGRATION);
    assertThat(sql)
        .contains("CREATE INDEX IF NOT EXISTS ix_property_address_detail_key_trgm")
        .contains("NOT indisvalid")
        .contains("RAISE EXCEPTION");
    assertThat(sql.indexOf("RAISE EXCEPTION")).isLessThan(sql.indexOf("CREATE INDEX"));
  }

  @Test
  void 사전_빌드와_롤백은_첫_줄에서_오류_중단을_켜고_잠금_뒤에만_색인을_만든다() throws IOException {
    String build = read(RUNTIME.resolve("build-v126.sql"));
    assertThat(build).startsWith("\\set ON_ERROR_STOP on\n").contains("-v ON_ERROR_STOP=1");
    assertThat(build.indexOf("SET lock_timeout")).isLessThan(build.indexOf("pg_advisory_lock"));
    assertThat(build.indexOf("pg_advisory_lock"))
        .isLessThan(build.indexOf("CREATE INDEX CONCURRENTLY IF NOT EXISTS"));
    assertThat(build.indexOf("DROP INDEX CONCURRENTLY"))
        .isLessThan(build.indexOf("CREATE INDEX CONCURRENTLY IF NOT EXISTS"));
    assertThat(build).contains("NOT i.indisvalid").contains("verify-v126-index.sql");

    String rollback = read(RUNTIME.resolve("rollback-v126.sql"));
    assertThat(rollback).startsWith("\\set ON_ERROR_STOP on\n").contains("-v ON_ERROR_STOP=1");
  }

  @Test
  void 사전_점검은_이력과_무관하고_배포_뒤_검증은_이력까지_보며_색인_조건은_같다() throws IOException {
    String index = read(RUNTIME.resolve("verify-v126-index.sql"));
    String full = read(RUNTIME.resolve("verify-v126.sql"));
    assertThat(index).doesNotContain("flyway_schema_history");
    assertThat(full).contains("flyway_schema_history").contains("version = '126'");
    String condition = index.substring(index.indexOf("    SELECT\n    FROM pg_catalog.pg_index"));
    assertThat(full).contains(condition);
    assertThat(condition)
        .contains("i.indisvalid AND i.indisready")
        .contains("am.amname = 'gin'")
        .contains("'public.gin_trgm_ops'")
        .contains("$expr$")
        .doesNotContain("position(");
  }

  @Test
  void 분리_적용_스크립트는_psql_오류를_종료_코드로_전파한다() throws IOException {
    String script = read(RUNTIME.resolve("split-apply.sh"));
    assertThat(script).contains("set -euo pipefail").contains("psql -X -qAt -v ON_ERROR_STOP=1");
    assertThat(script)
        .contains("migrator < \"${workdir}/build-v126.sql\"")
        .contains("verify-v126.sql");
  }
}
