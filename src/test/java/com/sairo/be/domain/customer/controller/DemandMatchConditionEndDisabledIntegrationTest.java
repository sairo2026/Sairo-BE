package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

@IntegrationTest
class DemandMatchConditionEndDisabledIntegrationTest extends CustomerIntegrationTestBase {

  @Test
  void 켜기_전에는_조건을_끝내거나_삭제할_수_없고_그대로_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long customer = createCustomer(cookie, "희망 고객", null, owner.membership().getId());
    var created =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/customers/" + customer + "/demand-conditions",
                        "{\"dealType\":\"SALE\"}",
                        cookie))
                .andExpect(status().isCreated())
                .andReturn());
    String url = "/api/demand-conditions/" + created.get("conditionId").longValue();
    long version = customerVersion(customer);

    assertError(
        mockMvc.perform(
            jsonPostAs(url + "/end", "{\"reason\":\"FAILED\"}", cookie)
                .header(HttpHeaders.IF_MATCH, version)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(deleteAs(url, cookie).header(HttpHeaders.IF_MATCH, version)),
        ErrorCode.RESOURCE_NOT_FOUND);

    assertThat(customerVersion(customer)).isEqualTo(version);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer_demand_condition WHERE customer_id = ?"
                    + " AND ended_at IS NULL AND deleted_at IS NULL",
                Integer.class,
                customer))
        .isOne();
    var shown =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/customers/" + customer, cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(shown.get("demandConditions").get(0).get("endSupported").asBoolean()).isFalse();
  }
}
