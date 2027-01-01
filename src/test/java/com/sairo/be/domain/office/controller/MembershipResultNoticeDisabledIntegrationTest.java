package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class MembershipResultNoticeDisabledIntegrationTest extends AuthIntegrationTestBase {

  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;

  @Test
  void 결과_알림을_켜지_않으면_승인과_거절은_지금처럼_알림을_만들지_않는다() throws Exception {
    TestData.Staff owner =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    Cookie cookie =
        sessions.cookie(
            sessions.createMemberSession(owner.principal(), Instant.now(), Instant.now()));
    post(pending(owner, 1), "approve", "", cookie);
    post(pending(owner, 2), "reject", "{\"reason\":\"사유\"}", cookie);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notification", Long.class))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM notification_delivery", Long.class))
        .isZero();
  }

  private long pending(TestData.Staff owner, int sequence) {
    long user =
        saveEmailUser("result" + sequence + "@example.com", "010-7200-000" + sequence).getId();
    return jdbcTemplate.queryForObject(
        "INSERT INTO office_membership (office_id, user_id, role, status, request_source,"
            + " qualification_number, employment_report_confirmed, training_confirmed) VALUES (?,"
            + " ?, 'AGENT', 'PENDING', 'REQUEST', '서울-2020-0001', true, true) RETURNING id",
        Long.class,
        owner.office().getId(),
        user);
  }

  private void post(long membershipId, String action, String body, Cookie cookie) throws Exception {
    mockMvc
        .perform(jsonPost("/api/memberships/" + membershipId + "/" + action, body, cookie))
        .andExpect(status().isOk());
  }
}
