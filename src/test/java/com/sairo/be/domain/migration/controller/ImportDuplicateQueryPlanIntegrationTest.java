package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.sairo.be.domain.customer.repository.CustomerImportRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class ImportDuplicateQueryPlanIntegrationTest extends ImportIntegrationTestBase {

  @Autowired private CustomerImportRepository customerImportRepository;

  @Test
  void 기존_고객_조회는_이름_키_인덱스를_쓰고_500개_키를_한_번에_조회한다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
            + " data_purpose, retention_until, phone) SELECT ?, '고객' || g, ?, '직접 입력', '상담',"
            + " now() + interval '1 year', '010-0000-' || lpad((g % 10000)::text, 4, '0')"
            + " FROM generate_series(1, 30000) g",
        officeId, owner.membership().getId());
    jdbcTemplate.execute("ANALYZE customer");
    List<String> names = new ArrayList<>();
    for (int i = 1; i <= 500; i++) {
      names.add("고객" + (i * 37));
    }

    List<CustomerImportRepository.ContactKey> keys = new ArrayList<>();
    for (int i = 1; i <= 500; i++) {
      keys.add(
          new CustomerImportRepository.ContactKey(
              "고객" + (i * 37), "0100000" + String.format("%04d", (i * 37) % 10000)));
    }

    List<CustomerImportRepository.ExistingMatchRow> rows =
        customerImportRepository.findExistingMatches(officeId, names, keys);

    assertThat(rows).hasSize(500);
    assertThat(customerImportRepository.isSmallPreviewOffice(officeId)).isFalse();
    List<String> plan =
        jdbcTemplate.queryForList(
            "EXPLAIN SELECT c.id FROM customer c WHERE c.office_id = ? AND"
                + " lower(regexp_replace(c.name, '\\s+', '', 'g')) IN ('고객37', '고객74', '고객111')",
            String.class,
            officeId);
    assertThat(String.join("\n", plan))
        .containsAnyOf(
            "ix_customer_office_name_key",
            "ix_customer_office_name_contact_key",
            "ix_customer_office_name_secondary_contact_key")
        .contains("Index Cond:");
  }

  @Test
  void 이름_후보_조회는_같은_이름이_많아도_번호_순서로_사무소를_훑지_않고_이름_키_인덱스를_쓴다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
            + " data_purpose, retention_until) SELECT ?, '고객' || (g % 20), ?, '직접 입력', '상담',"
            + " now() + interval '1 year' FROM generate_series(1, 30000) g",
        officeId, owner.membership().getId());
    jdbcTemplate.execute("ANALYZE customer");

    List<String> plan =
        jdbcTemplate.queryForList(
            "EXPLAIN SELECT matched.id FROM (SELECT DISTINCT unnest(CAST(? AS text[])) AS name_key)"
                + " wanted CROSS JOIN LATERAL (SELECT c.id FROM customer c WHERE c.office_id = ?"
                + " AND c.deleted_at IS NULL AND lower(regexp_replace(c.name, '\\s+', '', 'g'))"
                + " = wanted.name_key AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE"
                + " l.merged_customer_id = c.id) ORDER BY c.id LIMIT 4) matched ORDER BY"
                + " matched.id",
            String.class,
            "{고객1,고객2,고객3}",
            officeId);

    assertThat(String.join("\n", plan))
        .contains("ix_customer_office_active_name_id")
        .contains("Index Cond:")
        .doesNotContain("ix_customer_office_visible_cover");
    assertThat(customerImportRepository.findMatchCandidates(officeId, List.of("고객1"), 4))
        .hasSize(4)
        .extracting(CustomerImportRepository.MatchRow::customerId)
        .isSorted();
  }

  @Test
  void 기존_고객_조회는_이름과_전화번호가_모두_맞는_고객만_돌려준다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long manager = owner.membership().getId();
    insertCustomer(officeId, manager, "김 철수", "010-1111-2222", null);
    insertCustomer(officeId, manager, "김철수", "010-3333-4444", null);
    insertCustomer(officeId, manager, "김철수", "010-5555-6666", "010-7777-8888");
    insertCustomer(officeId, manager, "이영희", "010-1111-2222", null);

    List<CustomerImportRepository.ExistingMatchRow> rows =
        customerImportRepository.findExistingMatches(
            officeId,
            List.of("김철수", "이영희"),
            List.of(
                new CustomerImportRepository.ContactKey("김철수", "01011112222"),
                new CustomerImportRepository.ContactKey("김철수", "01055556666"),
                new CustomerImportRepository.ContactKey("김철수", "01077778888"),
                new CustomerImportRepository.ContactKey("이영희", "01099990000")));

    assertThat(rows)
        .extracting(CustomerImportRepository.ExistingMatchRow::phoneDigits)
        .containsExactly("01011112222", "01055556666");
    assertThat(
            customerImportRepository.findExistingMatches(
                officeId,
                List.of("김철수"),
                List.of(new CustomerImportRepository.ContactKey("김철수", "01000000000"))))
        .isEmpty();
  }

  @Test
  void 이름_후보_조회는_이름마다_번호가_빠른_고객부터_상한만큼만_돌려준다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long manager = owner.membership().getId();
    for (int i = 0; i < 6; i++) {
      insertCustomer(officeId, manager, "박 민수", "010-0000-000" + i, null);
    }
    insertCustomer(officeId, manager, "최지우", "010-9999-0000", null);

    List<CustomerImportRepository.MatchRow> rows =
        customerImportRepository.findMatchCandidates(officeId, List.of("박민수", "최지우"), 4);

    assertThat(rows).filteredOn(row -> row.normalizedName().equals("박민수")).hasSize(4);
    assertThat(rows).filteredOn(row -> row.normalizedName().equals("최지우")).hasSize(1);
    assertThat(rows).extracting(CustomerImportRepository.MatchRow::customerId).isSorted();
    assertThat(
            customerImportRepository.findMatchCandidates(officeId, List.of("박민수", "최지우", "박민수"), 4))
        .containsExactlyElementsOf(rows);
    assertThat(customerImportRepository.findMatchCandidates(officeId, List.of(), 4)).isEmpty();
    assertThat(
            rows.stream()
                .filter(row -> row.normalizedName().equals("박민수"))
                .map(CustomerImportRepository.MatchRow::phoneDigits)
                .toList())
        .containsExactly("01000000000", "01000000001", "01000000002", "01000000003");
  }

  @Test
  void 관계_후보의_전화번호는_중복_판정과_같은_값이다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long manager = owner.membership().getId();
    for (String phone : List.of("010-1234-5678６", "+82 10.1234", "٠١٠-12", "①②3", "내선 7")) {
      insertCustomer(officeId, manager, "번호확인", phone, null);
    }
    List<CustomerImportRepository.ContactKey> keys =
        jdbcTemplate.query(
            "SELECT DISTINCT regexp_replace(phone, '\\D', '', 'g') FROM customer"
                + " WHERE office_id = ? AND name = '번호확인'",
            (rs, index) -> new CustomerImportRepository.ContactKey("번호확인", rs.getString(1)),
            officeId);

    for (boolean scanOffice : new boolean[] {false, true}) {
      assertThat(
              customerImportRepository.findMatchCandidates(
                  officeId, List.of("번호확인"), 10, scanOffice))
          .extracting(
              CustomerImportRepository.MatchRow::customerId,
              CustomerImportRepository.MatchRow::phoneDigits)
          .hasSize(5)
          .containsExactlyInAnyOrderElementsOf(
              customerImportRepository
                  .findExistingMatches(officeId, List.of("번호확인"), keys, scanOffice)
                  .stream()
                  .map(row -> tuple(row.customerId(), row.phoneDigits()))
                  .toList());
    }
  }

  @Test
  void 이름_후보_조회는_이름별_정렬_방식으로_바꿔도_전체_정렬_방식과_같은_고객을_돌려준다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long manager = owner.membership().getId();
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
            + " data_purpose, retention_until, phone, secondary_phone) SELECT ?, CASE g % 4"
            + " WHEN 0 THEN '고객 ' || (g % 37) WHEN 1 THEN '고객' || (g % 37) WHEN 2 THEN"
            + " 'Kim  Lee' || (g % 5) ELSE 'KIM LEE' || (g % 5) END, ?, '직접 입력', '상담',"
            + " now() + interval '1 year', CASE WHEN g % 7 = 0 THEN NULL ELSE '010-' ||"
            + " lpad((g % 9999)::text, 4, '0') || '-0000' END, CASE WHEN g % 3 = 0 THEN '02-'"
            + " || g ELSE NULL END FROM generate_series(1, 600) g",
        officeId, manager);
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
            + " data_purpose, retention_until) SELECT ?, '고객' || (g % 37), ?, '직접 입력', '상담',"
            + " now() + interval '1 year' FROM generate_series(1, 50) g",
        other.office().getId(), other.membership().getId());
    List<String> similarNames =
        List.of("가나", "가-나", "가.나", "(가)나", "ㄱㅏ나", "Éa", "éa", "ea", "ａ나", "a나", "①나", "1나");
    for (int round = 0; round < 6; round++) {
      for (String name : similarNames) {
        insertCustomer(officeId, manager, name, "010-7000-000" + round, null);
      }
    }
    List<Long> ids =
        jdbcTemplate.queryForList(
            "SELECT id FROM customer WHERE office_id = ? ORDER BY id", Long.class, officeId);
    for (int i = 0; i < ids.size(); i += 11) {
      jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", ids.get(i));
    }
    for (int i = 5; i + 1 < ids.size(); i += 13) {
      jdbcTemplate.update(
          "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
              + " executed_by_membership_id) VALUES (?, ?, ?)",
          ids.get(i + 1),
          ids.get(i),
          manager);
    }
    List<String> names = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      names.add("고객" + i);
    }
    for (int i = 0; i < 6; i++) {
      names.add("kimlee" + i);
    }
    names.add("없는이름");
    names.addAll(similarNames);

    for (int limit : new int[] {1, 2, 4, 50}) {
      List<CustomerImportRepository.MatchRow> expected =
          jdbcTemplate.query(
              "SELECT ranked.id, ranked.name_key, ranked.phone_digits, ranked.secondary_digits"
                  + " FROM (SELECT c.id, lower(regexp_replace(c.name, '\\s+', '', 'g')) AS"
                  + " name_key, regexp_replace(coalesce(c.phone, ''), '\\D', '', 'g') AS"
                  + " phone_digits, regexp_replace(coalesce(c.secondary_phone, ''), '\\D', '',"
                  + " 'g') AS secondary_digits, row_number() OVER (PARTITION BY"
                  + " lower(regexp_replace(c.name, '\\s+', '', 'g')) ORDER BY c.id) AS name_rank"
                  + " FROM customer c WHERE c.office_id = ? AND c.deleted_at IS NULL AND NOT"
                  + " EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id ="
                  + " c.id) AND lower(regexp_replace(c.name, '\\s+', '', 'g')) = ANY (?)) ranked"
                  + " WHERE ranked.name_rank <= ? ORDER BY ranked.id",
              (rs, rowNum) ->
                  new CustomerImportRepository.MatchRow(
                      rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)),
              officeId,
              names.toArray(String[]::new),
              limit);

      List<CustomerImportRepository.MatchRow> actual =
          customerImportRepository.findMatchCandidates(officeId, names, limit);

      assertThat(expected).isNotEmpty();
      assertThat(actual).containsExactlyElementsOf(expected);
      assertThat(customerImportRepository.findMatchCandidates(officeId, names, limit, true))
          .containsExactlyElementsOf(expected);
    }

    assertThat(customerImportRepository.isSmallPreviewOffice(officeId)).isTrue();
    List<CustomerImportRepository.ContactKey> keys =
        jdbcTemplate.query(
            """
            SELECT lower(regexp_replace(c.name, '\\s+', '', 'g')), p.digits
            FROM customer c CROSS JOIN LATERAL (
              VALUES (regexp_replace(coalesce(c.phone, ''), '\\D', '', 'g')),
                     (regexp_replace(coalesce(c.secondary_phone, ''), '\\D', '', 'g'))
            ) p(digits)
            WHERE c.office_id = ? AND p.digits <> ''
            """,
            (rs, index) ->
                new CustomerImportRepository.ContactKey(rs.getString(1), rs.getString(2)),
            officeId);
    List<CustomerImportRepository.ExistingMatchRow> indexed =
        customerImportRepository.findExistingMatches(officeId, names, keys);
    assertThat(indexed).anyMatch(CustomerImportRepository.ExistingMatchRow::archived);
    assertThat(customerImportRepository.findExistingMatches(officeId, names, keys, true))
        .containsExactlyElementsOf(indexed);
  }

  private void insertCustomer(
      long officeId, long managerId, String name, String phone, String secondaryPhone) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
            + " data_purpose, retention_until, phone, secondary_phone) VALUES (?, ?, ?, '직접 입력',"
            + " '상담', now() + interval '1 year', ?, ?)",
        officeId,
        name,
        managerId,
        phone,
        secondaryPhone);
  }
}
