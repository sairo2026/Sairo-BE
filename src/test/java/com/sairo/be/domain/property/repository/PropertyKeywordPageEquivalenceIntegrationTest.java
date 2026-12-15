package com.sairo.be.domain.property.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class PropertyKeywordPageEquivalenceIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private JdbcClient jdbcClient;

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
  }
}
