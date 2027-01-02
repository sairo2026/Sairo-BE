package com.sairo.be.domain.customer.service;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.dto.response.CustomerFilterResponse;
import com.sairo.be.domain.customer.repository.CustomerFilterRepository;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.TableReads;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CustomerFilterIntegrationTest extends CustomerIntegrationTestBase {

  private static final String URL = "/api/customers/filter";

  @Autowired private CustomerFilterRepository filterRepository;
  @Autowired private CustomerReadRepository readRepository;
  @Autowired private MemberDisplayNames displayNames;
  @Autowired private PlatformTransactionManager transactionManager;

  private void demand(long customer, String dealType, Long min, Long max, String region) {
    boolean sale = "SALE".equals(dealType);
    Long condition =
        jdbcTemplate.queryForObject(
            "INSERT INTO customer_demand_condition (customer_id, deal_type, price_min, price_max,"
                + " deposit_min, deposit_max) VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
            Long.class,
            customer,
            dealType,
            sale ? min : null,
            sale ? max : null,
            sale ? null : min,
            sale ? null : max);
    jdbcTemplate.update(
        "INSERT INTO customer_demand_region (demand_condition_id, region_name) VALUES (?, ?)",
        condition,
        region);
  }

  private List<String> names(String criteria, Cookie cookie) throws Exception {
    JsonNode body =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(URL, "{\"criteria\":" + criteria + "}", cookie))
                .andExpect(status().isOk())
                .andReturn());
    List<String> names = new ArrayList<>();
    body.get("items").forEach(item -> names.add(item.get("name").asString()));
    return names;
  }

  @Test
  void 담당자와_희망_조건과_검색어로_거르고_병합된_고객의_조건도_본다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long ownerId = owner.membership().getId();
    long agentId = agent.membership().getId();
    long jeonse = insertCustomer(office, ownerId, "전세 고객");
    long sale = insertCustomer(office, agentId, "매매 고객");
    long primary = insertCustomer(office, agentId, "대표 고객");
    long merged = insertCustomer(office, agentId, "합친 고객");
    insertCustomer(office, agentId, "조건 없는 고객");
    demand(jeonse, "JEONSE", 100L, 300L, "강남구 역삼동");
    demand(sale, "SALE", 1000L, null, "송파구 잠실동");
    demand(merged, "JEONSE", null, 200L, "강남구 역삼동");
    mergeRow(primary, merged, ownerId);

    assertThat(names("{\"managingMembershipId\":" + ownerId + "}", cookie))
        .containsExactly("전세 고객");
    assertThat(names("{\"region\":\"역삼\"}", cookie)).containsExactlyInAnyOrder("전세 고객", "대표 고객");
    assertThat(names("{\"region\":\"역삼\",\"dealType\":\"JEONSE\",\"budgetMin\":250}", cookie))
        .containsExactly("전세 고객");
    assertThat(names("{\"dealType\":\"SALE\",\"budgetMax\":999}", cookie)).isEmpty();
    assertThat(names("{\"dealType\":\"SALE\",\"budgetMax\":5000}", cookie))
        .containsExactly("매매 고객");
    assertThat(names("{\"role\":\"DEMAND\"}", cookie)).hasSize(3);
    assertThat(names("{\"managingMembershipId\":" + agentId + ",\"keyword\":\"조건\"}", cookie))
        .containsExactly("조건 없는 고객");
  }

  @Test
  void 다른_사무소_고객이_섞인_병합_이력은_그_고객의_조건으로_찾지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long primary = insertCustomer(office, member, "대표 고객");
    long merged = insertCustomer(office, member, "합친 고객");
    long foreign = insertCustomer(other.office().getId(), other.membership().getId(), "다른 사무소 고객");
    long behind = insertCustomer(office, member, "다른 사무소 고객을 거친 고객");
    demand(merged, "SALE", 1L, 2L, "강남구 역삼동");
    demand(foreign, "JEONSE", 1L, 2L, "송파구 잠실동");
    demand(behind, "JEONSE", 1L, 2L, "마포구 합정동");
    mergeRow(primary, merged, member);
    mergeRow(merged, foreign, member);
    mergeRow(foreign, behind, member);

    assertThat(names("{\"region\":\"역삼\"}", cookieOf(owner))).containsExactly("대표 고객");
    assertThat(names("{\"region\":\"잠실\"}", cookieOf(owner))).isEmpty();
    assertThat(names("{\"region\":\"합정\"}", cookieOf(owner))).isEmpty();
    assertThat(names("{\"dealType\":\"JEONSE\"}", cookieOf(owner))).isEmpty();
  }

  @Test
  void 담당자별_등록일_정렬은_다른_담당자의_고객을_읽지_않고_훑는_수만큼만_읽는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    for (boolean archived : List.of(false, true)) {
      for (var staff : List.of(owner, agent)) {
        jdbcTemplate.update(
            "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
                + " data_purpose, retention_until, created_at, updated_at, deleted_at) SELECT ?,"
                + " '고객 ' || n, ?, '직접 입력', '상담', now() + interval '1 year', TIMESTAMPTZ"
                + " '2026-01-01Z' + n * interval '1 minute' + CAST(? AS interval), TIMESTAMPTZ"
                + " '2026-06-01Z' - n * interval '1 minute', CASE WHEN ? THEN now() END FROM"
                + " generate_series(1, 2000) n",
            office,
            staff.membership().getId(),
            staff == agent ? "30 days" : "0 days",
            archived);
      }
    }
    var service = new CustomerFilterService(filterRepository, readRepository, displayNames, 50);
    var principal =
        new StaffPrincipal(
            owner.user().getId(), owner.membership().getId(), office, "대표", StaffRole.OWNER);
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            tx -> {
              tx.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE customer");
              for (boolean archived : List.of(false, true)) {
                var criteria =
                    new CustomerFilterService.Criteria(
                        owner.membership().getId(),
                        null,
                        "SALE",
                        null,
                        null,
                        null,
                        null,
                        null,
                        archived);
                for (String sort : List.of("createdAt,desc", "createdAt,asc")) {
                  var reads =
                      TableReads.of(
                          jdbcTemplate,
                          () -> {
                            var page = service.filter(principal, criteria, sort, null, 25);
                            assertThat(page.partial()).isTrue();
                            service.filter(principal, criteria, sort, page.nextCursor(), 25);
                          });
                  assertThat(reads.scans().get("customer")).as("%s %s", sort, reads).isZero();
                  assertThat(reads.rows().get("customer"))
                      .as("%s %s", sort, reads)
                      .isLessThanOrEqualTo(250);
                }
              }
            });
  }

  @Test
  void 훑은_구간에서_한_쪽을_꼭_채웠으면_덜_찾았다고_하지_않는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    for (int i = 0; i < 6; i++) {
      long id = insertCustomer(office, member, "고객 " + i);
      if (i != 3) {
        demand(id, "SALE", 1L, 2L, "강남");
      }
      jdbcTemplate.update(
          "UPDATE customer SET updated_at = TIMESTAMPTZ '2026-12-01T00:00:00Z' - ? * interval"
              + " '1 day' WHERE id = ?",
          i,
          id);
    }
    var service = new CustomerFilterService(filterRepository, readRepository, displayNames, 4);
    var principal = new StaffPrincipal(owner.user().getId(), member, office, "대표", StaffRole.OWNER);
    var criteria =
        new CustomerFilterService.Criteria(null, null, "SALE", null, null, null, null, null, false);
    var transaction = new TransactionTemplate(transactionManager);

    var filled = transaction.execute(tx -> service.filter(principal, criteria, null, null, 3));
    assertThat(filled.items()).hasSize(3);
    assertThat(filled.hasNext()).isTrue();
    assertThat(filled.partial()).isFalse();
    var rest =
        transaction.execute(
            tx -> service.filter(principal, criteria, null, filled.nextCursor(), 3));
    assertThat(rest.items())
        .extracting(CustomerFilterResponse.Item::name)
        .containsExactly("고객 4", "고객 5");
    assertThat(rest.hasNext()).isFalse();
    var short4 = transaction.execute(tx -> service.filter(principal, criteria, null, null, 4));
    assertThat(short4.items()).hasSize(3);
    assertThat(short4.partial()).isTrue();
  }

  @Test
  void 지운_희망_조건은_찾지_않고_끝난_조건은_세부_조건으로_찾지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long deleted = insertCustomer(office, member, "지운 조건 고객");
    long ended = insertCustomer(office, member, "끝난 조건 고객");
    long current = insertCustomer(office, member, "지금 조건 고객");
    for (long customer : List.of(deleted, ended, current)) {
      demand(customer, "JEONSE", 100L, 300L, "강남구 역삼동");
    }
    jdbcTemplate.update(
        "UPDATE customer_demand_condition SET deleted_at = now() WHERE customer_id = ?", deleted);
    jdbcTemplate.update(
        "UPDATE customer_demand_condition SET ended_at = now(), end_reason = 'OTHER' WHERE"
            + " customer_id = ?",
        ended);

    assertThat(names("{\"role\":\"DEMAND\"}", cookie))
        .containsExactlyInAnyOrder("끝난 조건 고객", "지금 조건 고객");
    assertThat(names("{\"dealType\":\"JEONSE\"}", cookie)).containsExactly("지금 조건 고객");
    assertThat(names("{\"region\":\"역삼\"}", cookie)).containsExactly("지금 조건 고객");
  }

  @Test
  void 결과_없음을_구분하고_권한과_조건을_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var other = newStaff(OfficeMembershipRole.OWNER);
    insertCustomer(owner.office().getId(), owner.membership().getId(), "고객");
    String body = "{\"criteria\":{\"dealType\":\"SALE\"}}";
    mockMvc
        .perform(jsonPostAs(URL, body, cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.emptyReason").value("NO_MATCH"));
    mockMvc
        .perform(jsonPostAs(URL, body, cookieOf(other)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.emptyReason").value("NO_CUSTOMERS"));
    mockMvc.perform(jsonPostAs(URL, body, cookieOf(deputy))).andExpect(status().isForbidden());
    assertFieldError(
        mockMvc.perform(jsonPostAs(URL, "{\"criteria\":{\"role\":\"OTHER\"}}", cookieOf(owner))),
        "role",
        "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(URL, "{\"criteria\":{\"budgetMin\":5,\"budgetMax\":1}}", cookieOf(owner))),
        "budgetMax",
        "OUT_OF_RANGE");
    assertFieldError(
        mockMvc.perform(jsonPostAs(URL, "{\"criteria\":{\"budgetMin\":5}}", cookieOf(owner))),
        "dealType",
        "REQUIRED");
    assertFieldError(
        mockMvc.perform(jsonPostAs(URL, "{\"criteria\":{},\"sort\":\"name\"}", cookieOf(owner))),
        "sort",
        "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(jsonPostAs(URL, "{\"criteria\":{},\"cursor\":\"x\"}", cookieOf(owner))),
        "cursor",
        "INVALID_FORMAT");
  }

  @Test
  void 훑는_수를_넘으면_이어_찾고_빠지거나_겹치지_않는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    for (int i = 0; i < 10; i++) {
      long id = insertCustomer(office, member, "고객 " + i);
      if (i == 0 || i == 1 || i == 9) {
        demand(id, "SALE", 1L, 2L, "강남");
      }
    }
    jdbcTemplate.update("UPDATE customer SET updated_at = '2026-12-01T00:00:00Z'");
    var service = new CustomerFilterService(filterRepository, readRepository, displayNames, 4);
    var principal = new StaffPrincipal(owner.user().getId(), member, office, "대표", StaffRole.OWNER);
    var criteria =
        new CustomerFilterService.Criteria(null, null, "SALE", null, null, null, null, null, false);
    List<String> found = new ArrayList<>();
    String cursor = null;
    int calls = 0;
    CustomerFilterResponse page;
    do {
      String current = cursor;
      page =
          new TransactionTemplate(transactionManager)
              .execute(tx -> service.filter(principal, criteria, null, current, 25));
      page.items().forEach(item -> found.add(item.name()));
      assertThat(page.partial()).isEqualTo(page.hasNext());
      cursor = page.nextCursor();
      calls++;
    } while (page.hasNext());
    assertThat(found).containsExactly("고객 9", "고객 1", "고객 0");
    assertThat(calls).isEqualTo(3);
  }

  @Test
  void 후보가_훑는_수와_정확히_같으면_다음_쪽이_없다고_한다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    for (int i = 0; i < 4; i++) {
      long id = insertCustomer(office, member, "고객 " + i);
      if (i == 1) {
        demand(id, "SALE", 1L, 2L, "강남");
      }
    }
    var service = new CustomerFilterService(filterRepository, readRepository, displayNames, 4);
    var principal = new StaffPrincipal(owner.user().getId(), member, office, "대표", StaffRole.OWNER);
    var transaction = new TransactionTemplate(transactionManager);
    for (String dealType : List.of("SALE", "JEONSE")) {
      var criteria =
          new CustomerFilterService.Criteria(
              null, null, dealType, null, null, null, null, null, false);
      var page = transaction.execute(tx -> service.filter(principal, criteria, null, null, 25));
      assertThat(page.items()).hasSize("SALE".equals(dealType) ? 1 : 0);
      assertThat(page.hasNext()).as(dealType).isFalse();
      assertThat(page.partial()).as(dealType).isFalse();
      assertThat(page.nextCursor()).as(dealType).isNull();
      assertThat(page.emptyReason()).isEqualTo("SALE".equals(dealType) ? null : "NO_MATCH");
    }
  }

  @Test
  void 정렬마다_훑는_수를_넘어도_순서대로_이어지고_다른_정렬의_cursor는_거절한다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    for (int i = 0; i < 9; i++) {
      long id = insertCustomer(office, member, "고객 " + i);
      if (i % 2 == 0) {
        demand(id, "SALE", 1L, 2L, "강남");
      }
      jdbcTemplate.update(
          "UPDATE customer SET created_at = TIMESTAMPTZ '2026-11-01T00:00:00Z' + ? * interval '1"
              + " day', updated_at = TIMESTAMPTZ '2026-12-01T00:00:00Z' - ? * interval '1 day'"
              + " WHERE id = ?",
          i / 3,
          i,
          id);
    }
    var service = new CustomerFilterService(filterRepository, readRepository, displayNames, 4);
    var principal = new StaffPrincipal(owner.user().getId(), member, office, "대표", StaffRole.OWNER);
    var criteria =
        new CustomerFilterService.Criteria(null, null, "SALE", null, null, null, null, null, false);
    var transaction = new TransactionTemplate(transactionManager);
    var ascending = List.of("고객 0", "고객 2", "고객 4", "고객 6", "고객 8");
    var orders =
        Map.of(
            "createdAt,asc",
            ascending,
            "createdAt,desc",
            ascending.reversed(),
            "updatedAt,asc",
            ascending.reversed(),
            "updatedAt,desc",
            ascending);
    orders.forEach(
        (sort, expected) -> {
          List<String> found = new ArrayList<>();
          String cursor = null;
          CustomerFilterResponse page;
          do {
            String current = cursor;
            page = transaction.execute(tx -> service.filter(principal, criteria, sort, current, 2));
            page.items().forEach(item -> found.add(item.name()));
            cursor = page.nextCursor();
          } while (page.hasNext());
          assertThat(found).as(sort).containsExactlyElementsOf(expected);
        });
    String first =
        transaction
            .execute(tx -> service.filter(principal, criteria, "createdAt,asc", null, 2))
            .nextCursor();
    for (String sort : List.of("createdAt,desc", "updatedAt,asc", "updatedAt,desc")) {
      assertThatThrownBy(
              () -> transaction.execute(tx -> service.filter(principal, criteria, sort, first, 2)))
          .isInstanceOf(BusinessException.class);
    }
  }
}
