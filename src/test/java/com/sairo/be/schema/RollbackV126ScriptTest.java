package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class RollbackV126ScriptTest {

  @Test
  void 롤백은_색인_이력_권한_표지를_한_트랜잭션에서_함께_되돌린다() throws IOException {
    String sql = Files.readString(Path.of("deploy/db-runtime/rollback-v126.sql"));
    int begin = sql.indexOf("BEGIN;");
    int commit = sql.indexOf("COMMIT;");
    assertThat(begin).isGreaterThanOrEqualTo(0).isLessThan(commit);
    String body = sql.substring(begin, commit);
    assertThat(body)
        .contains("DROP INDEX IF EXISTS public.ix_property_address_detail_key_trgm")
        .contains("DELETE FROM public.flyway_schema_history WHERE success AND version = '126'")
        .contains("'sairo-split-grants-through=126'")
        .contains("'sairo-split-grants-through=125'")
        .contains("IS DISTINCT FROM 126");
    assertThat(body.indexOf("DELETE FROM public.flyway_schema_history"))
        .isLessThan(
            body.indexOf(
                "COMMENT ON TABLE public.flyway_schema_history IS 'sairo-split-grants-through=125'"));
  }

  @Test
  void 롤백은_권한_표지가_125나_126이_아니면_아무것도_바꾸기_전에_멈춘다() throws IOException {
    String sql = Files.readString(Path.of("deploy/db-runtime/rollback-v126.sql"));
    int guard = sql.indexOf("'sairo-split-grants-through=126', 'sairo-split-grants-through=125'");
    assertThat(guard).isGreaterThanOrEqualTo(0);
    assertThat(guard).isLessThan(sql.indexOf("DROP INDEX"));
    assertThat(sql)
        .contains("NOT IN (")
        .contains("pending-split-schema")
        .contains("minimum-runtime-schema")
        .contains("split-apply.sh apply");
  }
}
