package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@IntegrationTest
class WorkHandoffDisabledIntegrationTest extends CustomerIntegrationTestBase {

  private TestData.Staff owner;
  private TestData.Staff from;
  private TestData.Staff to;
  private Cookie cookie;
  private long office;

  @BeforeEach
  void members() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    to = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    cookie = cookieOf(owner);
    office = owner.office().getId();
  }

  private long number(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  @Test
  void 끄면_새_기능은_모두_닫혀_있다() throws Exception {
    long member = from.membership().getId();
    for (String url :
        List.of(
            "/api/work/handover/preview?fromMembershipId=" + member,
            "/api/work/handover/items?targetType=TASK&fromMembershipId=" + member,
            "/api/work/handover/delegations",
            "/api/work/history?targetType=CUSTOMER&targetId=1",
            "/api/tasks/open")) {
      assertError(mockMvc.perform(authedGet(url, cookie)), ErrorCode.FEATURE_NOT_OPEN);
    }
    String transfer =
        "{\"fromMembershipId\":"
            + member
            + ",\"toMembershipId\":"
            + to.membership().getId()
            + ",\"mode\":\"TRANSFER\",\"items\":[{\"targetType\":\"CUSTOMER\",\"targetId\":1,"
            + "\"version\":1}]}";
    assertError(
        mockMvc.perform(jsonPostAs("/api/work/handover/transfer", transfer, cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    for (String action : List.of("return", "cancel")) {
      assertError(
          mockMvc.perform(jsonPostAs("/api/work/handover/delegations/1/" + action, "{}", cookie)),
          ErrorCode.FEATURE_NOT_OPEN);
    }
    assertError(
        mockMvc.perform(
            jsonPatchAs(
                "/api/work/handover/delegations/1", "{\"returnOn\":\"2027-01-09\"}", cookie, null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(
            jsonPostAs("/api/tasks/open", "{\"title\":\"a\",\"dueDate\":\"2027-01-09\"}", cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    for (String action : List.of("open", "take", "put-back")) {
      assertError(
          mockMvc.perform(jsonPostAs("/api/tasks/1/" + action, "", cookie).header("If-Match", "1")),
          ErrorCode.FEATURE_NOT_OPEN);
    }
    assertError(
        mockMvc.perform(deleteAs("/api/tasks/1/open", cookie).header("If-Match", "1")),
        ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(authedGet("/api/work/features", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.handoverPreview").value(false))
        .andExpect(jsonPath("$.openTasks").value(false))
        .andExpect(jsonPath("$.workDelegation").value(false))
        .andExpect(jsonPath("$.taskCreateRetry").value(false));
  }

  @Test
  void 끄면_계약과_방문의_담당을_바꿔도_배정_이력이_늘지_않고_일괄_인계는_그대로_된다() throws Exception {
    long next = to.membership().getId();
    long customer = insertCustomer(office, from.membership().getId(), "고객");
    long property = createProperty(cookie, "매물", categoryIdOf("APARTMENT"));
    long contract =
        number(
            "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
                + " contract_status, seller_landlord_name, buyer_tenant_name) VALUES (?, ?, 'SALE',"
                + " ?, 'DRAFT', 'a', 'b') RETURNING id",
            office,
            property,
            from.membership().getId());
    long visit =
        number(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
                + " period_start_date, period_end_date) VALUES (?, ?, ?, 'CONFIRMED', '2027-01-01',"
                + " '2027-01-20') RETURNING id",
            office,
            customer,
            from.membership().getId());
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/contracts/" + contract + "/draft",
                "{\"managingMembershipId\":" + next + "}",
                cookie,
                1))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/visit-coordinations/" + visit + "/manager",
                "{\"managerMembershipId\":" + next + "}",
                cookie,
                1))
        .andExpect(status().isOk());
    assertThat(number("SELECT managing_membership_id FROM contract WHERE id = ?", contract))
        .isEqualTo(next);
    assertThat(number("SELECT manager_membership_id FROM visit_coordination WHERE id = ?", visit))
        .isEqualTo(next);
    assertThat(number("SELECT count(*) FROM work_assignment_event WHERE office_id = ?", office))
        .isZero();

    mockMvc
        .perform(
            jsonPostAs(
                "/api/work/reassign",
                "{\"toMembershipId\":"
                    + next
                    + ",\"items\":[{\"targetType\":\"CUSTOMER\",\"targetId\":"
                    + customer
                    + ",\"version\":"
                    + customerVersion(customer)
                    + "}]}",
                cookie))
        .andExpect(status().isOk());
    assertThat(number("SELECT managing_membership_id FROM customer WHERE id = ?", customer))
        .isEqualTo(next);
    for (String table : List.of("work_delegation", "work_delegation_item", "open_task")) {
      assertThat(number("SELECT count(*) FROM " + table)).as(table).isZero();
    }
  }
}
