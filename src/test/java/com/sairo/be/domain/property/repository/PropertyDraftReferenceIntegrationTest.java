package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

@IntegrationTest
class PropertyDraftReferenceIntegrationTest {

  @Autowired private JdbcTemplate jdbcTemplate;

  @Test
  void 매물을_가리키는_모든_표는_삭제_전_참조_검사나_함께_지우는_목록에_있다() {
    Set<String> handled = new HashSet<>(PropertyArchiveRepository.REFERENCES.keySet());
    handled.addAll(PropertyArchiveRepository.DRAFT_ROW_TABLES);

    List<String> referencing =
        jdbcTemplate.queryForList(
            "SELECT DISTINCT conrelid::regclass::text FROM pg_constraint WHERE contype = 'f' AND"
                + " confrelid = 'public.property'::regclass AND confdeltype <> 'c'",
            String.class);

    assertThat(referencing).isNotEmpty();
    assertThat(handled).containsAll(referencing);
  }

  @Test
  void 매물로_찾는_참조_표는_모두_매물_번호가_앞서는_전체_색인을_가진다() {
    List<String> covered =
        jdbcTemplate.queryForList(
            "SELECT i.indrelid::regclass::text FROM pg_index i JOIN pg_attribute a ON a.attrelid ="
                + " i.indrelid AND a.attnum = i.indkey[0] WHERE a.attname = 'property_id' AND"
                + " i.indpred IS NULL AND i.indisvalid",
            String.class);
    List<String> byProperty =
        PropertyArchiveRepository.REFERENCES.entrySet().stream()
            .filter(reference -> reference.getValue().equals("property_id"))
            .map(Map.Entry::getKey)
            .toList();
    assertThat(byProperty).isNotEmpty();
    assertThat(covered).containsAll(byProperty);
  }

  @Test
  void 온라인_색인_작업은_마이그레이션과_같은_색인을_만든다() throws Exception {
    String build = Files.readString(Path.of("deploy/db-runtime/build-v161.sql"));
    List<Map<String, Object>> indexes =
        jdbcTemplate.queryForList(
            "SELECT c.relname AS name, pg_get_indexdef(i.indexrelid) AS definition,"
                + " obj_description(i.indexrelid, 'pg_class') AS note FROM pg_index i JOIN pg_class"
                + " c ON c.oid = i.indexrelid WHERE c.relname IN ('ix_task_related_property',"
                + " 'ix_visit_contact_record_office_property', 'ix_contract_property',"
                + " 'ix_customer_property_interest_property', 'ix_property_access_approval_property',"
                + " 'ix_visit_property_apply_grant_property')");
    assertThat(indexes).hasSize(6);
    for (Map<String, Object> index : indexes) {
      String definition = (String) index.get("definition");
      assertThat(build)
          .contains("'" + definition + "'")
          .contains(
              definition
                      .replace("CREATE INDEX ", "CREATE INDEX CONCURRENTLY IF NOT EXISTS ")
                      .replace("USING btree ", "")
                      .replaceFirst("WHERE \\((.*)\\)$", "WHERE $1")
                  + ";")
          .contains(
              "COMMENT ON INDEX public." + index.get("name") + " IS '" + index.get("note") + "';");
    }
  }
}
