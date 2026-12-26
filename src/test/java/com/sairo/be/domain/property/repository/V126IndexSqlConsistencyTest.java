package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class V126IndexSqlConsistencyTest {

  private static final Path RUNTIME = Path.of("deploy/db-runtime");
  private static final Path MIGRATION =
      Path.of("src/main/resources/db/migration/V126__index_property_address_detail_search.sql");

  private static String read(Path path) throws IOException {
    return Files.readString(path).replace("\r\n", "\n");
  }

  private static final String LOCK_KEY =
      "hashtextextended('sairo.property_address_detail_search.v126', 0)";

  private static String searchExpression() {
    String sql =
        PropertyReadRepository.propertyFieldKeywordMatches(
            "lower(p.name)", "lower(coalesce(p.address, ''))", true);
    int start = sql.indexOf("lower(regexp_replace(coalesce(p.address_detail");
    int end = sql.indexOf(" LIKE :unitKeyword");
    assertThat(start).isGreaterThanOrEqualTo(0).isLessThan(end);
    return sql.substring(start, end).replace("p.address_detail", "address_detail");
  }

  private static String deparsed(String replacement) {
    return "lower(regexp_replace((COALESCE(address_detail, ''::character varying))::text,"
        + " '\\s+'::text, '"
        + replacement
        + "'::text, 'g'::text))";
  }

  private static String withoutCasts(String text) {
    return text.replaceAll("::(character varying|text)", "")
        .replace("(COALESCE(address_detail, ''))", "COALESCE(address_detail, '')");
  }

  private static List<String> candidates() throws IOException {
    Matcher matcher =
        Pattern.compile("\\$e[12]\\$(.*?)\\$e[12]\\$", Pattern.DOTALL)
            .matcher(read(RUNTIME.resolve("verify-v126-index.sql")));
    List<String> found = new ArrayList<>();
    while (matcher.find()) {
      found.add(matcher.group(1));
    }
    return found;
  }

  @Test
  void 색인_식은_검색_코드의_식과_모든_SQL_파일에서_글자까지_같다() throws IOException {
    String expression = searchExpression();
    assertThat(read(MIGRATION)).contains(expression);
    assertThat(read(RUNTIME.resolve("build-v126.sql"))).contains(expression);
    String upper = expression.replace("coalesce(", "COALESCE(");
    for (String candidate : candidates()) {
      assertThat(withoutCasts(candidate)).isEqualTo(upper);
    }
  }

  @Test
  void 검증은_리터럴_안의_공백을_보존해_치환값이_공백인_색인을_통과시키지_않는다() throws IOException {
    List<String> accepted = candidates();
    assertThat(accepted).hasSize(2);
    assertThat(accepted).contains(deparsed(""));
    assertThat(accepted).doesNotContain(deparsed(" "), deparsed("x"), deparsed("::text"));
    assertThat(read(RUNTIME.resolve("verify-v126-index.sql")))
        .contains("AND pg_get_expr(i.indexprs, i.indrelid, false) IN (")
        .doesNotContain("regexp_replace(pg_get_expr")
        .doesNotContain("::(character varying|text)");
    assertThat(read(RUNTIME.resolve("verify-v126-index.sql"))).doesNotContain("'[()\\s]'");
    assertThat(read(RUNTIME.resolve("verify-v126.sql"))).doesNotContain("'[()\\s]'");
  }

  @Test
  void 마이그레이션은_이미_있는_유효한_색인은_잠금_없이_건너뛰고_무효_색인은_실패한다() throws IOException {
    String sql = read(MIGRATION);
    assertThat(sql)
        .doesNotContain("IF NOT EXISTS ix_")
        .contains("to_regclass('public.ix_property_address_detail_key_trgm') IS NOT NULL")
        .contains("indrelid = 'public.property'::regclass")
        .contains("AND indisvalid")
        .contains("RAISE EXCEPTION");
    assertThat(sql.indexOf("RAISE EXCEPTION")).isLessThan(sql.indexOf("CREATE INDEX"));
    assertThat(sql).doesNotContain("CONCURRENTLY");
  }

  @Test
  void 사전_빌드_롤백_표지_쓰기는_같은_어드바이저리_락_키를_잡는다() throws IOException {
    String build = read(RUNTIME.resolve("build-v126.sql"));
    assertThat(build).contains("pg_advisory_lock(" + LOCK_KEY + ")");
    String rollback = read(RUNTIME.resolve("rollback-v126.sql"));
    assertThat(rollback).contains("pg_advisory_xact_lock(" + LOCK_KEY + ")");
    assertThat(rollback.indexOf("BEGIN;")).isLessThan(rollback.indexOf("pg_advisory_xact_lock"));
    assertThat(rollback.indexOf("pg_advisory_xact_lock"))
        .isLessThan(rollback.indexOf("DROP INDEX"));
    assertThat(rollback.indexOf("pg_advisory_xact_lock"))
        .isLessThan(rollback.indexOf("max(version::int)"));
    assertThat(rollback)
        .contains("AND indrelid = 'public.property'::regclass")
        .contains("is not an index on public.property");
    assertThat(rollback.indexOf("is not an index on public.property"))
        .isLessThan(rollback.indexOf("DROP INDEX"));
    String mark = read(RUNTIME.resolve("mark-split.sql"));
    assertThat(mark)
        .startsWith("SET lock_timeout = '10s';\nSELECT pg_advisory_lock(" + LOCK_KEY + ");");
    assertThat(mark.indexOf("pg_advisory_lock")).isLessThan(mark.indexOf("max(version::int)"));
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
        .contains("$e1$")
        .contains("$e2$")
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
