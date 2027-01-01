package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.service.MembershipInvitationRunner;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.office.co-owner-enabled=true",
      "sairo.office.private-invitations.enabled=true",
      "sairo.office.invitation-dispatch=sync"
    })
class CoOwnerInvitationIntegrationTest extends PropertyIntegrationTestBase {

  private static final String INVITATIONS = "/api/offices/current/invitations";

  @Autowired private MembershipInvitationRunner runner;

  private TestData.Staff partner;
  private Cookie partnerCookie;

  @BeforeEach
  void setUp() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    partner = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    partnerCookie = cookieOf(partner);
    jdbcTemplate.update(
        "INSERT INTO office_co_owner (office_id, membership_id, status, can_manage_staff,"
            + " can_manage_consent, granted_by_membership_id, granted_at, updated_at) VALUES"
            + " (?, ?, 'ACTIVE', true, false, ?, now(), now())",
        owner.office().getId(),
        partner.membership().getId(),
        owner.membership().getId());
  }

  private ResultActions invite(String email, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/offices/current/memberships/invite",
            "{\"email\":\"" + email + "\",\"role\":\"STAFF\"}",
            cookie));
  }

  private long memberships(AppUser user) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM office_membership WHERE user_id = ?", Long.class, user.getId());
  }

  @Test
  void 구성원_관리를_맡은_공동_대표도_초대하고_목록을_보고_취소한다() throws Exception {
    AppUser invited = saveEmailUser("free@example.com", null);

    invite("free@example.com", partnerCookie).andExpect(status().isCreated());

    assertThat(memberships(invited)).isEqualTo(1);
    mockMvc
        .perform(authedGet(INVITATIONS, partnerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1));
    Long id =
        jdbcTemplate.queryForObject("SELECT id FROM office_membership_invitation", Long.class);
    mockMvc
        .perform(jsonPostAs(INVITATIONS + "/" + id + "/cancel", "{}", partnerCookie))
        .andExpect(status().isOk());

    Cookie agent = cookieOf(staffIn(partner.office(), OfficeMembershipRole.AGENT));
    assertError(invite("free@example.com", agent), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet(INVITATIONS, agent)), ErrorCode.FORBIDDEN);
  }

  @Test
  void 처리하기_전에_공동_대표_권한이_정지되면_그_초대는_소속을_만들지_않는다() throws Exception {
    invite("later@example.com", partnerCookie).andExpect(status().isCreated());
    AppUser invited = saveEmailUser("later@example.com", null);
    jdbcTemplate.update(
        "UPDATE office_membership_invitation SET processed_at = NULL, next_attempt_at = now()");
    jdbcTemplate.update("UPDATE office_co_owner SET status = 'SUSPENDED', suspended_at = now()");

    runner.runDue();

    assertThat(memberships(invited)).isZero();
  }
}
