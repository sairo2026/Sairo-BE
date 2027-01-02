package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.TableReads;
import jakarta.servlet.http.Cookie;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class PropertyKeywordPageEquivalenceIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private JdbcClient jdbcClient;
  @Autowired private PlatformTransactionManager transactions;

  private void verifyBoundedReads(PropertyReadRepository repository, long office) {
    var direct =
        new PropertyReadRepository.ListFilter(
            "합성매물", null, null, null, null, null, null, null, null, null, false, null, null);
    var absent =
        new PropertyReadRepository.ListFilter(
            "없는매물", null, null, null, null, null, null, null, null, null, false, null, null);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              repository.useCustomPlans();
              var broad =
                  TableReads.of(
                      jdbcTemplate,
                      () ->
                          assertThat(repository.countListBounded(office, direct, 10_000))
                              .isEqualTo(10_001));
              assertThat(broad.rows().get("property_exact_search_row")).isBetween(1L, 10_001L);
              assertThat(broad.rows()).containsEntry("property", 0L);

              var sparse =
                  TableReads.of(
                      jdbcTemplate,
                      () ->
                          assertThat(repository.countListBounded(office, absent, 10_000)).isZero());
              assertThat(sparse.rows().get("property_exact_search_row")).isOne();
            });
  }

  @Test
  void 이름과_주소_투영이_모자라면_건물명까지_확인해_상한을_판단한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long category = categoryIdOf("APARTMENT");
    createProperty(cookie, "합성매물 첫째", category);
    long address = createProperty(cookie, "주소 일치", category);
    long building = createProperty(cookie, "건물명 일치", category);
    jdbcTemplate.update("UPDATE property SET address = '합성매물로' WHERE id = ?", address);
    jdbcTemplate.update("UPDATE property SET building_name = '합성매물동' WHERE id = ?", building);
    var filter =
        new PropertyReadRepository.ListFilter(
            "합성매물", null, null, null, null, null, null, null, null, null, false, null, null);
    var repository = new PropertyReadRepository(jdbcClient);
    assertThat(repository.countListBounded(office, filter, 2)).isEqualTo(3);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              // 투영 일부가 빠져도 카운터만 믿고 상한 초과나 정확한 수를 단정하지 않는다.
              jdbcTemplate.update("DELETE FROM property_exact_search_row WHERE id = ?", building);
              jdbcTemplate.update(
                  "UPDATE property_active_count SET active_count = 4 WHERE office_id = ?", office);
              assertThat(repository.countListBounded(office, filter, 2)).isEqualTo(3);
              assertThat(repository.countListBounded(office, filter, 3)).isEqualTo(3);
            });
  }

  @Test
  void 일치가_많은_매물_정확_건수는_연락_관계와_원본_변경을_반영한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long category = categoryIdOf("APARTMENT");
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage)
        SELECT ?, ?, '대상 매물 합성매물 ' || n, '서울시', 'VACANT', ?, 'ACTIVE'
        FROM generate_series(1, 10004) n
        """,
        office,
        category,
        owner.membership().getId());
    var repository = new PropertyReadRepository(jdbcClient, 0);
    var active =
        new PropertyReadRepository.ListFilter(
            "대상", null, null, null, null, null, null, null, null, null, false, null, null);
    verifyBoundedReads(repository, office);
    assertThat(repository.countList(office, active)).isEqualTo(10004);
    for (long offset : List.of(253L, 254L)) {
      assertThat(repository.findKeywordSlice(office, active, 3, offset))
          .isEqualTo(repository.findKeywordPage(office, active, 3, offset).rows())
          .hasSize(3);
    }

    long linked = createProperty(cookie, "관계로 일치", category);
    long customer = insertCustomer(office, owner.membership().getId(), "대상 연락처");
    linkOwnerOccupant(office, linked, customer, "OWNER", "2024-01-01");
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", customer);
    jdbcTemplate.update(
        "UPDATE property_owner_occupant SET end_date = DATE '2024-01-02' WHERE property_id = ?",
        linked);
    createProperty(cookieOf(other), "대상 다른 사무소 매물", category);

    var archived =
        new PropertyReadRepository.ListFilter(
            "대상", null, null, null, null, null, null, null, null, null, true, null, null);
    var allActive =
        new PropertyReadRepository.ListFilter(
            null, null, null, null, null, null, null, null, null, null, false, null, null);
    assertThat(repository.countList(office, active)).isEqualTo(10005);
    assertThat(repository.countList(office, allActive)).isEqualTo(10005);
    assertThat(repository.countList(other.office().getId(), allActive)).isEqualTo(1);
    assertThat(repository.countList(office, active))
        .isEqualTo(repository.findKeywordPage(office, active, 1, 0).total());

    long otherContact = insertCustomer(office, owner.membership().getId(), "대상 연락처 두 번째");
    linkOwnerOccupant(office, linked, otherContact, "OCCUPANT", "2024-01-01");
    assertThat(repository.countList(office, active)).isEqualTo(10005);

    List<Long> changed =
        jdbcTemplate.queryForList(
            "SELECT id FROM property WHERE office_id = ? AND id <> ? ORDER BY id LIMIT 4",
            Long.class,
            office,
            linked);
    jdbcTemplate.update("UPDATE property SET name = '이름 변경' WHERE id = ?", changed.get(0));
    archive(changed.get(1));
    jdbcTemplate.update("DELETE FROM property WHERE id = ?", changed.get(2));
    jdbcTemplate.update(
        "UPDATE property SET address = '대상로', name = '주소로 일치' WHERE id = ?", changed.get(3));

    assertThat(repository.countList(office, active)).isEqualTo(10002);
    assertThat(repository.countList(office, allActive)).isEqualTo(10003);
    assertThat(repository.countList(office, active))
        .isEqualTo(repository.findKeywordPage(office, active, 1, 0).total());
    assertThat(repository.countList(office, archived)).isEqualTo(1);
    var noMatch =
        new PropertyReadRepository.ListFilter(
            "없", null, null, null, null, null, null, null, null, null, false, null, null);
    var linkedOnly =
        new PropertyReadRepository.ListFilter(
            "연락처", null, null, null, null, null, null, null, null, null, false, null, null);
    assertThat(repository.countList(office, noMatch)).isZero();
    assertThat(repository.countList(office, linkedOnly)).isEqualTo(1);
    jdbcTemplate.update("UPDATE property SET name = '대상 연락처와 이름 모두 일치' WHERE id = ?", linked);
    assertThat(repository.countList(office, linkedOnly)).isEqualTo(1);
    assertThat(repository.countList(office, active)).isEqualTo(10002);
    var byAddress =
        new PropertyReadRepository.ListFilter(
            "대상로", null, null, null, null, null, null, null, null, null, false, null, null);
    assertThat(repository.countList(office, byAddress)).isEqualTo(1);
    for (var filter : List.of(noMatch, linkedOnly, byAddress)) {
      assertThat(repository.findKeywordSlice(office, filter, 26, 0))
          .isEqualTo(repository.findKeywordPage(office, filter, 26, 0).rows());
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property_exact_search_row WHERE id IN (?, ?)",
                Long.class,
                changed.get(1),
                changed.get(2)))
        .isZero();
    jdbcTemplate.update("UPDATE property SET deleted_at = NULL WHERE id = ?", changed.get(1));
    assertThat(repository.countList(office, active)).isEqualTo(10003);
    assertThat(repository.countList(office, archived)).isZero();
    assertThat(repository.countList(office, allActive)).isEqualTo(10004);
    jdbcTemplate.update(
        "UPDATE property SET office_id = ?, managing_membership_id = ? WHERE id = ?",
        other.office().getId(),
        other.membership().getId(),
        changed.get(3));
    assertThat(repository.countList(office, allActive)).isEqualTo(10003);
    assertThat(repository.countList(other.office().getId(), allActive)).isEqualTo(2);
  }

  @Test
  void 모아서_정렬하는_쪽과_색인을_따라_읽는_쪽은_같은_행_순서_총건수를_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long category = categoryIdOf("APARTMENT");
    for (int i = 0; i < 7; i++) {
      createProperty(cookie, "대상 매물" + i, category);
    }
    long byAddress = createProperty(cookie, "주소 일치", category);
    jdbcTemplate.update("UPDATE property SET address = '서울 대상로 1' WHERE id = ?", byAddress);
    long byCustomer = createProperty(cookie, "고객 연결", category);
    long byMerged = createProperty(cookie, "병합 연결", category);
    long hit = insertCustomer(office, member, "대상 고객");
    long primary = insertCustomer(office, member, "남는 고객");
    long merged = insertCustomer(office, member, "대상 병합 원본");
    linkOwnerOccupant(office, byCustomer, hit, "OWNER", "2024-01-01");
    linkOwnerOccupant(office, byMerged, primary, "OCCUPANT", "2024-01-01");
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id) VALUES (?, ?, ?)",
        primary,
        merged,
        member);
    long archived = createProperty(cookie, "대상 보관", category);
    archive(archived);
    createProperty(cookieOf(other), "대상 타사무소", category);

    var sparse = new PropertyReadRepository(jdbcClient, 1_000_000);
    var dense = new PropertyReadRepository(jdbcClient, 0);
    List<ListSort> sorts =
        Arrays.asList(null, new ListSort("p.name", true), new ListSort("p.created_at", false));
    int nonEmpty = 0;
    for (String keyword : List.of("대상", "병합", "고객", "일치", "없는검색어")) {
      for (boolean archivedOnly : List.of(false, true)) {
        for (ListSort sort : sorts) {
          var filter =
              new PropertyReadRepository.ListFilter(
                  keyword,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  archivedOnly,
                  sort,
                  null);
          for (long offset : List.of(0L, 3L, 100L)) {
            var expected = sparse.findKeywordPage(office, filter, 3, offset);
            var actual = dense.findKeywordPage(office, filter, 3, offset);
            String label = keyword + "/" + archivedOnly + "/" + sort + "/" + offset;
            assertThat(actual.total()).as(label).isEqualTo(expected.total());
            assertThat(actual.rows()).as(label).isEqualTo(expected.rows());
            assertThat(sparse.findKeywordSlice(office, filter, 3, offset))
                .as(label + "/모아서 정렬한 쪽 조각")
                .isEqualTo(expected.rows());
            assertThat(dense.findKeywordSlice(office, filter, 3, offset))
                .as(label + "/색인 쪽 조각")
                .isEqualTo(expected.rows());
            nonEmpty += expected.rows().isEmpty() ? 0 : 1;
            for (long edge :
                List.of(expected.total() - 1, expected.total(), expected.total() + 1)) {
              if (edge < 0) {
                continue;
              }
              var bounded =
                  new PropertyReadRepository(jdbcClient, edge)
                      .findKeywordPage(office, filter, 3, offset);
              assertThat(bounded.total()).as(label + "/상한 " + edge).isEqualTo(expected.total());
              assertThat(bounded.rows()).as(label + "/상한 " + edge).isEqualTo(expected.rows());
              assertThat(
                      new PropertyReadRepository(jdbcClient, edge)
                          .findKeywordSlice(office, filter, 3, offset))
                  .as(label + "/조각 상한 " + edge)
                  .isEqualTo(expected.rows());
            }
          }
        }
      }
    }
    assertThat(nonEmpty).isGreaterThan(10);
    var all =
        new PropertyReadRepository.ListFilter(
            "대상", null, null, null, null, null, null, null, null, null, false, null, null);
    assertThat(sparse.findKeywordPage(office, all, 25, 0).total()).isEqualTo(10);
    assertThat(sparse.countListBounded(office, all, 9)).isEqualTo(10);
    assertThat(sparse.countListBounded(office, all, 10)).isEqualTo(10);

    linkOwnerOccupant(office, byCustomer, merged, "OCCUPANT", "2024-02-01");
    jdbcTemplate.update("UPDATE property SET updated_at = now() WHERE office_id = ?", office);
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage, updated_at)
        SELECT ?, ?, '빈 검색 구간 ' || n, '서울시', 'VACANT', ?, 'ACTIVE', now()
        FROM generate_series(1, 260) n
        """,
        office,
        category,
        member);
    for (long offset : List.of(0L, 3L, 9L, 10L)) {
      assertThat(sparse.findKeywordSlice(office, all, 3, offset))
          .isEqualTo(sparse.findKeywordPage(office, all, 3, offset).rows());
    }
  }
}
