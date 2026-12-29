package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;

@IntegrationTest
class CoOwnerDisabledIntegrationTest extends PropertyIntegrationTestBase {

  @Test
  void 기본값은_꺼짐이라_지정할_수_없고_남아_있는_권한도_열리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var partner = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie ownerCookie = cookieOf(owner);
    jdbcTemplate.update(
        "INSERT INTO office_co_owner (office_id, membership_id, status, can_manage_staff,"
            + " can_manage_consent, granted_by_membership_id, granted_at, updated_at) VALUES"
            + " (?, ?, 'ACTIVE', true, true, ?, now(), now())",
        owner.office().getId(),
        partner.membership().getId(),
        owner.membership().getId());

    mockMvc
        .perform(authedGet("/api/offices/current/co-owners", ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.canManage").value(false))
        .andExpect(jsonPath("$.items.length()").value(0));
    grantStepUp(ownerCookie);
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/offices/current/co-owners/" + partner.membership().getId(),
                "{\"permissions\":[\"STAFF\"]}",
                ownerCookie,
                null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(authedGet("/api/offices/current/work-status", cookieOf(partner))),
        ErrorCode.FORBIDDEN);
  }
}
