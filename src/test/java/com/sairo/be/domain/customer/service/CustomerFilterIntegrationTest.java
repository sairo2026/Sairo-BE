package com.sairo.be.domain.customer.service;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.dto.response.CustomerFilterResponse;
import com.sairo.be.domain.customer.repository.CustomerFilterRepository;
import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.scope.RecordScope;
import com.sairo.be.global.support.MemberDisplayNames;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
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
  @Autowired private RecordScope recordScope;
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
    assertThat(names("{\"region\":\"역삼\",\"budgetMin\":250}", cookie)).containsExactly("전세 고객");
    assertThat(names("{\"dealType\":\"SALE\",\"budgetMax\":999}", cookie)).isEmpty();
    assertThat(names("{\"dealType\":\"SALE\",\"budgetMax\":5000}", cookie))
        .containsExactly("매매 고객");
    assertThat(names("{\"role\":\"DEMAND\"}", cookie)).hasSize(3);
    assertThat(names("{\"managingMembershipId\":" + agentId + ",\"keyword\":\"조건\"}", cookie))
        .containsExactly("조건 없는 고객");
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
    var service =
        new CustomerFilterService(filterRepository, readRepository, displayNames, recordScope, 4);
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
              .execute(tx -> service.filter(principal, criteria, current, 25));
      page.items().forEach(item -> found.add(item.name()));
      assertThat(page.partial()).isEqualTo(page.hasNext());
      cursor = page.nextCursor();
      calls++;
    } while (page.hasNext());
    assertThat(found).containsExactly("고객 9", "고객 1", "고객 0");
    assertThat(calls).isEqualTo(3);
  }
}
