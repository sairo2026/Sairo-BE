package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

@IntegrationTest
class PropertyDraftReferenceIntegrationTest {

  @Autowired private JdbcTemplate jdbcTemplate;

  @Test
  void 매물을_가리키는_모든_표는_삭제_전_참조_검사나_함께_지우는_목록에_있다() {
    Set<String> handled = new HashSet<>(PropertyArchiveRepository.REFERENCE_TABLES);
    handled.addAll(PropertyArchiveRepository.DRAFT_ROW_TABLES);
    handled.addAll(List.of("task", "visit_contact_record"));

    List<String> referencing =
        jdbcTemplate.queryForList(
            "SELECT DISTINCT conrelid::regclass::text FROM pg_constraint WHERE contype = 'f' AND"
                + " confrelid = 'public.property'::regclass AND confdeltype <> 'c'",
            String.class);

    assertThat(referencing).isNotEmpty();
    assertThat(handled).containsAll(referencing);
  }
}
