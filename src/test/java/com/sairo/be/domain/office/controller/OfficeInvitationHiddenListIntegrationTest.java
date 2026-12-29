package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.office.hide-unaccepted-invitations=true")
class OfficeInvitationHiddenListIntegrationTest extends AuthIntegrationTestBase {

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;

  @Test
  void 설정을_켜면_수락_전_초대는_구성원_목록과_상세에_없고_수락하면_보인다() throws Exception {
    TestData.Staff owner =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    Cookie cookie =
        sessions.cookie(
            sessions.createMemberSession(owner.principal(), Instant.now(), Instant.now()));
    AppUser invitee = saveEmailUser("invitee@example.com", "010-7200-0001");
    mockMvc
        .perform(
            jsonPost(
                "/api/offices/current/memberships/invite",
                "{\"email\":\"invitee@example.com\"}",
                cookie))
        .andExpect(status().isCreated());
    long membership =
        jdbcTemplate.queryForObject(
            "SELECT id FROM office_membership WHERE user_id = ?", Long.class, invitee.getId());
    var pending = get("/api/offices/current/memberships").param("status", "PENDING").cookie(cookie);
    mockMvc
        .perform(pending)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0))
        .andExpect(jsonPath("$.totalElements").value(0));
    assertError(
        mockMvc.perform(get("/api/memberships/" + membership).cookie(cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);

    mockMvc
        .perform(
            jsonPost(
                "/api/memberships/" + membership + "/accept-invitation",
                "{}",
                kakaoSessionFor(invitee)))
        .andExpect(status().isOk());
    mockMvc
        .perform(pending)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].membershipId").value(membership));
    mockMvc
        .perform(get("/api/memberships/" + membership).cookie(cookie))
        .andExpect(status().isOk());
  }
}
