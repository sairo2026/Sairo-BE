package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;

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
    List<String> plan =
        jdbcTemplate.queryForList(
            "EXPLAIN SELECT c.id FROM customer c WHERE c.office_id = ? AND"
                + " lower(regexp_replace(c.name, '\\s+', '', 'g')) IN ('고객37', '고객74', '고객111')",
            String.class,
            officeId);
    assertThat(String.join("\n", plan)).contains("ix_customer_office_name_key");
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
            rows.stream()
                .filter(row -> row.normalizedName().equals("박민수"))
                .map(CustomerImportRepository.MatchRow::phoneDigits)
                .toList())
        .containsExactly("01000000000", "01000000001", "01000000002", "01000000003");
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
