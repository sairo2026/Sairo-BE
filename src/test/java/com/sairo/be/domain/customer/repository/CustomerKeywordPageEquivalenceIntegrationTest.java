package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.KeywordPageProbe;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.Arrays;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class CustomerKeywordPageEquivalenceIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private JdbcClient jdbcClient;
  @Autowired private DataSource dataSource;

  @Test
  void 키워드_확인_조회의_순차_읽기_설정은_같은_연결의_다음_트랜잭션에_남지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    long office = owner.office().getId();
    for (int i = 0; i < 3; i++) {
      createCustomer(cookie, "설정 고객" + i, "010-9100-000" + i, member);
    }
    var filter = new CustomerReadRepository.ListFilter("설정 고객", null, false, null);
    try (var raw = dataSource.getConnection()) {
      var single = new SingleConnectionDataSource(raw, true);
      var client = JdbcClient.create(single);
      var transaction = new TransactionTemplate(new DataSourceTransactionManager(single));
      var repository = new CustomerReadRepository(client, 1_000_000);
      assertThat(seqScan(client)).isEqualTo("on");
      transaction.executeWithoutResult(
          status -> {
            assertThat(repository.findKeywordSlice(office, filter, 5, 0)).hasSize(3);
            assertThat(seqScan(client)).isEqualTo("on");
            assertThat(repository.countListBounded(office, filter, 10)).isEqualTo(3);
            assertThat(seqScan(client)).isEqualTo("on");
            client.sql("SELECT set_config('enable_seqscan', 'off', true)").query().singleValue();
            assertThat(repository.findKeywordSlice(office, filter, 5, 0)).hasSize(3);
            assertThat(seqScan(client)).isEqualTo("off");
          });
      assertThat(seqScan(client)).isEqualTo("on");
      assertThatThrownBy(
              () ->
                  transaction.executeWithoutResult(
                      status ->
                          KeywordPageProbe.withoutSeqScan(
                              client,
                              () -> {
                                assertThat(seqScan(client)).isEqualTo("off");
                                throw new IllegalStateException("확인 조회 실패");
                              })))
          .isInstanceOf(IllegalStateException.class);
      assertThat(seqScan(client)).isEqualTo("on");
      transaction.executeWithoutResult(
          status -> {
            assertThatThrownBy(
                    () ->
                        KeywordPageProbe.withoutSeqScan(
                            client,
                            () -> {
                              throw new IllegalStateException("변환 실패");
                            }))
                .isInstanceOf(IllegalStateException.class);
            assertThat(seqScan(client)).isEqualTo("on");
            assertThat(repository.findKeywordSlice(office, filter, 5, 0)).hasSize(3);
          });
      assertThat(seqScan(client)).isEqualTo("on");
      assertThatThrownBy(
              () ->
                  transaction.executeWithoutResult(
                      status ->
                          KeywordPageProbe.withoutSeqScan(
                              client,
                              () -> client.sql("SELECT 1 / 0").query(Integer.class).single())))
          .isInstanceOf(DataAccessException.class)
          .satisfies(failure -> assertThat(failure.getSuppressed()).hasSize(1));
      assertThat(seqScan(client)).isEqualTo("on");
      transaction.executeWithoutResult(
          status -> assertThat(repository.countListBounded(office, filter, 1)).isEqualTo(2));
      assertThat(seqScan(client)).isEqualTo("on");
    }
  }

  @Test
  void 붙은_두_숫자_키워드의_OTHER_건수는_역할이_있는_고객과_역할이_있는_병합_묶음을_뺀다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    long office = owner.office().getId();
    createCustomer(cookie, "열두 12 하나", "010-0000-0001", member);
    createCustomer(cookie, "전화 일치", "010-1200-0002", member);
    long related = createCustomer(cookie, "열두 12 수요", "010-0000-0003", member);
    long primary = createCustomer(cookie, "열두 12 대표", "010-0000-0004", member);
    long mergedDemand = createCustomer(cookie, "병합 수요", "010-0000-0005", member);
    long plainPrimary = createCustomer(cookie, "열두 12 단순 대표", "010-0000-0006", member);
    long mergedPlain = createCustomer(cookie, "병합 단순", "010-0000-0007", member);
    createCustomer(cookie, "무관 고객", "010-0000-0008", member);
    mergeRow(primary, mergedDemand, member);
    mergeRow(plainPrimary, mergedPlain, member);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        related);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        mergedDemand);
    var filter = new CustomerReadRepository.ListFilter("열두 12", "OTHER", false, null);
    var repository = new CustomerReadRepository(jdbcClient, 1_000_000);
    assertThat(repository.countList(office, filter)).isEqualTo(3);
    assertThat(repository.countListBounded(office, filter, 100)).isEqualTo(3);
    assertThat(repository.countListBounded(office, filter, 2)).isEqualTo(3);
    var wide = new CustomerReadRepository.ListFilter("전화 12", "OTHER", false, null);
    assertThat(repository.countListBounded(office, wide, 100))
        .isEqualTo(repository.countList(office, wide));
  }

  private static String seqScan(JdbcClient client) {
    return client.sql("SELECT current_setting('enable_seqscan')").query(String.class).single();
  }

  @Test
  void 모아서_정렬하는_쪽과_색인을_따라_읽는_쪽은_같은_행_순서_총건수를_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    long office = owner.office().getId();
    for (int i = 0; i < 7; i++) {
      createCustomer(cookie, "대상 고객" + i, "010-1000-000" + i, member);
    }
    long primary = createCustomer(cookie, "남는 대표", "010-2000-0000", member);
    long mergedHit = createCustomer(cookie, "대상 병합 원본", "010-2000-0001", member);
    long mergedDemand = createCustomer(cookie, "대상 병합 수요", "010-2000-0002", member);
    mergeRow(primary, mergedHit, member);
    mergeRow(primary, mergedDemand, member);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        mergedDemand);
    long demand = createCustomer(cookie, "대상 수요", "010-3000-0000", member);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
        demand);
    long propertyId = createProperty(cookie, "연결 매물", categoryIdOf("APARTMENT"));
    long landlord = createCustomer(cookie, "대상 집주인", "010-4000-0000", member);
    linkOwnerOccupant(office, propertyId, landlord, "OWNER", "2024-01-01");
    long tenant = createCustomer(cookie, "대상 세입자", "010-5000-0000", member);
    linkOwnerOccupant(office, propertyId, tenant, "OCCUPANT", "2024-01-01");
    long ownerPrimary = createCustomer(cookie, "남는 소유 대표", "010-7000-0000", member);
    long mergedOwner = createCustomer(cookie, "대상 병합 소유", "010-7000-0001", member);
    linkOwnerOccupant(office, propertyId, mergedOwner, "OWNER", "2024-01-01");
    mergeRow(ownerPrimary, mergedOwner, member);
    long matchedPrimary = createCustomer(cookie, "대상 병합 대표", "010-8000-0000", member);
    long hiddenOccupant = createCustomer(cookie, "숨은 점유", "010-8000-0001", member);
    linkOwnerOccupant(office, propertyId, hiddenOccupant, "OCCUPANT", "2024-01-01");
    mergeRow(matchedPrimary, hiddenOccupant, member);
    long archived = createCustomer(cookie, "대상 보관", "010-6000-0000", member);
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);
    createCustomer(cookieOf(other), "대상 타사무소", "010-1000-0000", other.membership().getId());

    var sparse = new CustomerReadRepository(jdbcClient, 1_000_000);
    var dense = new CustomerReadRepository(jdbcClient, 0);
    var wideOther = new CustomerReadRepository(jdbcClient, 1_000_000, -1);
    var allOffices = new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, -1);
    var allOfficesDense = new CustomerReadRepository(jdbcClient, 0, 20_000, -1);
    List<ListSort> sorts =
        Arrays.asList(null, new ListSort("c.name", true), new ListSort("c.created_at", false));
    int nonEmpty = 0;
    for (String keyword : List.of("대상", "병합", "0001", "10", "x10", "010", "없는검색어")) {
      for (String role : Arrays.asList(null, "DEMAND", "OWNER", "OCCUPANT", "OTHER")) {
        for (boolean archivedOnly : List.of(false, true)) {
          for (ListSort sort : sorts) {
            var filter = new CustomerReadRepository.ListFilter(keyword, role, archivedOnly, sort);
            for (long offset : List.of(0L, 3L, 100L)) {
              var expected = sparse.findKeywordPage(office, filter, 3, offset);
              var actual = dense.findKeywordPage(office, filter, 3, offset);
              String label = keyword + "/" + role + "/" + archivedOnly + "/" + sort + "/" + offset;
              assertThat(actual.total()).as(label).isEqualTo(expected.total());
              assertThat(actual.rows()).as(label).isEqualTo(expected.rows());
              assertThat(sparse.findKeywordSlice(office, filter, 3, offset))
                  .as(label + "/모아서 정렬한 쪽 조각")
                  .isEqualTo(expected.rows());
              assertThat(dense.findKeywordSlice(office, filter, 3, offset))
                  .as(label + "/색인 쪽 조각")
                  .isEqualTo(expected.rows());
              assertThat(allOffices.findKeywordPage(office, filter, 3, offset))
                  .as(label + "/모든 사무소 색인 쪽")
                  .isEqualTo(expected);
              assertThat(allOfficesDense.findKeywordPage(office, filter, 3, offset))
                  .as(label + "/모든 사무소 색인 정렬 쪽")
                  .isEqualTo(expected);
              assertThat(allOffices.findKeywordSlice(office, filter, 3, offset))
                  .as(label + "/모든 사무소 색인 조각")
                  .isEqualTo(expected.rows());
              assertThat(allOffices.countList(office, filter))
                  .as(label + "/모든 사무소 색인 정확 건수")
                  .isEqualTo(expected.total());
              assertThat(allOffices.countListBounded(office, filter, 1))
                  .as(label + "/모든 사무소 색인 상한 건수")
                  .isEqualTo(Math.min(expected.total(), 2));
              if ("OTHER".equals(role)) {
                assertThat(sparse.findOtherRoleKeywordSlice(office, filter, 3, offset))
                    .as(label + "/기타 역할 조각")
                    .isEqualTo(expected.rows());
                assertThat(dense.findOtherRoleKeywordSlice(office, filter, 3, offset))
                    .as(label + "/기타 역할 조각 전체 대조")
                    .isEqualTo(expected.rows());
                assertThat(wideOther.findOtherRoleKeywordSlice(office, filter, 3, offset))
                    .as(label + "/관계 없는 고객으로 좁히지 않은 기타 역할 조각")
                    .isEqualTo(expected.rows());
                assertThat(
                        new CustomerReadRepository(jdbcClient, 1_000_000, -1, -1)
                            .findOtherRoleKeywordSlice(office, filter, 3, offset))
                    .as(label + "/모든 사무소 색인 기타 역할 조각")
                    .isEqualTo(expected.rows());
                var wide = wideOther.findKeywordPage(office, filter, 3, offset);
                assertThat(wide.total()).as(label + "/좁히지 않은 기타 역할 건수").isEqualTo(expected.total());
                assertThat(wide.rows()).as(label + "/좁히지 않은 기타 역할 쪽").isEqualTo(expected.rows());
                assertThat(wideOther.countList(office, filter))
                    .as(label + "/좁히지 않은 기타 역할 정확 건수")
                    .isEqualTo(expected.total());
                assertThat(wideOther.countListBounded(office, filter, 1))
                    .as(label + "/좁히지 않은 기타 역할 상한 건수")
                    .isEqualTo(Math.min(expected.total(), 2));
              }
              assertThat(sparse.countList(office, filter)).as(label).isEqualTo(expected.total());
              for (long cap : List.of(0L, 1L, expected.total() - 1, expected.total(), 10_000L)) {
                if (cap < 0) {
                  continue;
                }
                assertThat(sparse.countListBounded(office, filter, cap))
                    .as(label + "/상한 건수 " + cap)
                    .isEqualTo(Math.min(expected.total(), cap + 1));
              }
              nonEmpty += expected.rows().isEmpty() ? 0 : 1;
              for (long edge :
                  List.of(expected.total() - 1, expected.total(), expected.total() + 1)) {
                if (edge < 0) {
                  continue;
                }
                var bounded =
                    new CustomerReadRepository(jdbcClient, edge)
                        .findKeywordPage(office, filter, 3, offset);
                assertThat(bounded.total()).as(label + "/상한 " + edge).isEqualTo(expected.total());
                assertThat(bounded.rows()).as(label + "/상한 " + edge).isEqualTo(expected.rows());
                assertThat(
                        new CustomerReadRepository(jdbcClient, edge)
                            .findKeywordSlice(office, filter, 3, offset))
                    .as(label + "/조각 상한 " + edge)
                    .isEqualTo(expected.rows());
                if ("OTHER".equals(role)) {
                  assertThat(
                          new CustomerReadRepository(jdbcClient, edge)
                              .findOtherRoleKeywordSlice(office, filter, 3, offset))
                      .as(label + "/기타 역할 조각 상한 " + edge)
                      .isEqualTo(expected.rows());
                }
              }
            }
          }
        }
      }
    }
    assertThat(nonEmpty).isGreaterThan(20);
    Long withoutRelation =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM customer WHERE office_id = ? AND NOT has_role_relation AND"
                + " deleted_at IS NULL",
            Long.class,
            office);
    assertThat(withoutRelation).isPositive();
    var atLimit = new CustomerReadRepository(jdbcClient, 1_000_000, withoutRelation);
    var overLimit = new CustomerReadRepository(jdbcClient, 1_000_000, withoutRelation - 1);
    for (String keyword : List.of("대상", "병합", "x10", "10", "0001", "010")) {
      var filter = new CustomerReadRepository.ListFilter(keyword, "OTHER", false, null);
      var expected = wideOther.findKeywordPage(office, filter, 25, 0);
      for (var repository : List.of(atLimit, overLimit)) {
        assertThat(repository.findKeywordPage(office, filter, 25, 0))
            .as(keyword + "/한도 경계 쪽")
            .isEqualTo(expected);
        assertThat(repository.findOtherRoleKeywordSlice(office, filter, 25, 0))
            .as(keyword + "/한도 경계 조각")
            .isEqualTo(expected.rows());
        assertThat(repository.countList(office, filter))
            .as(keyword + "/한도 경계 정확 건수")
            .isEqualTo(expected.total());
        assertThat(repository.countListBounded(office, filter, 1))
            .as(keyword + "/한도 경계 상한 건수")
            .isEqualTo(Math.min(expected.total(), 2));
      }
    }
    Long visible =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM customer WHERE office_id = ? AND deleted_at IS NULL",
            Long.class,
            office);
    var smallAtLimit = new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, visible);
    var smallOverLimit = new CustomerReadRepository(jdbcClient, 1_000_000, 20_000, visible - 1);
    for (String keyword : List.of("대상", "병합", "x10", "10", "0001", "010", "없는검색어")) {
      for (boolean archivedOnly : List.of(false, true)) {
        var filter = new CustomerReadRepository.ListFilter(keyword, null, archivedOnly, null);
        var expected = allOffices.findKeywordPage(office, filter, 25, 0);
        for (var repository : List.of(smallAtLimit, smallOverLimit)) {
          String label = keyword + "/" + archivedOnly + "/사무소 크기 경계";
          assertThat(repository.findKeywordPage(office, filter, 25, 0))
              .as(label + " 쪽")
              .isEqualTo(expected);
          assertThat(repository.findKeywordSlice(office, filter, 25, 0))
              .as(label + " 조각")
              .isEqualTo(expected.rows());
          assertThat(repository.countListBounded(office, filter, 1))
              .as(label + " 상한 건수")
              .isEqualTo(Math.min(expected.total(), 2));
        }
      }
    }
    var all = new CustomerReadRepository.ListFilter("대상", null, false, null);
    assertThat(sparse.findKeywordPage(office, all, 25, 0).total()).isEqualTo(13);
    var pair = new CustomerReadRepository.ListFilter("x10", null, false, null);
    var pairPage = sparse.findKeywordPage(office, pair, 25, 0);
    assertThat(pairPage.rows())
        .extracting(CustomerReadRepository.ListRow::customerId)
        .contains(primary);
    var otherRole = new CustomerReadRepository.ListFilter("대상", "OTHER", false, null);
    assertThat(sparse.findKeywordPage(office, otherRole, 25, 0).total()).isEqualTo(7);
  }

  @Test
  void 두_자리_연락처_조각_색인식과_숫자_부분_문자열_식은_모든_조각에서_같은_결과를_낸다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    List<String> phones =
        Arrays.asList(
            "010-0012-3405",
            "02-05-00",
            "+82 10 9900 0011",
            "0100000000",
            "010-1111-1111",
            "(031) 123-4567",
            "9",
            "",
            null);
    for (int i = 0; i < phones.size(); i++) {
      long id = insertCustomer(office, member, "조각 시험" + i);
      jdbcTemplate.update(
          "UPDATE customer SET phone = ?, secondary_phone = ? WHERE id = ?",
          phones.get(i),
          phones.get((i + 3) % phones.size()),
          id);
    }
    for (int pair = 0; pair < 100; pair++) {
      Long mismatches =
          jdbcTemplate.queryForObject(
              "SELECT count(*) FROM customer WHERE (customer_phone_digit_pairs(phone) @>"
                  + " ARRAY[CAST(? AS smallint)] OR customer_phone_digit_pairs(secondary_phone) @>"
                  + " ARRAY[CAST(? AS smallint)]) IS DISTINCT FROM"
                  + " (regexp_replace(coalesce(phone, ''), '\\D', '', 'g') LIKE ?"
                  + " OR regexp_replace(coalesce(secondary_phone, ''), '\\D', '', 'g') LIKE ?)",
              Long.class,
              pair,
              pair,
              "%" + String.format("%02d", pair) + "%",
              "%" + String.format("%02d", pair) + "%");
      assertThat(mismatches).as("조각 " + pair).isZero();
    }
  }
}
