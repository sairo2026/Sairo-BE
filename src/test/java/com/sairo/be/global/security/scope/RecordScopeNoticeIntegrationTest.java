package com.sairo.be.global.security.scope;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitRequestIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class RecordScopeNoticeIntegrationTest extends VisitRequestIntegrationTestBase {

  private static final String URL = "/api/visit-request-notices";

  private RequestFixture visit;
  private Cookie cookie;
  private long me;
  private long them;
  private long notice;

  @BeforeEach
  void notices() throws Exception {
    visit = requestFixture();
    TestData.Staff mine = staffIn(visit.owner().office(), OfficeMembershipRole.AGENT);
    cookie = cookieOf(mine);
    me = mine.membership().getId();
    them = staffIn(visit.owner().office(), OfficeMembershipRole.AGENT).membership().getId();
    long office = visit.owner().office().getId();
    long request =
        insertRequestRow(
            new TestStaffRef(office, me),
            visit.candidateId(),
            visit.propertyId(),
            visit.approvalId(),
            office,
            "PENDING",
            "now() + interval '1 day'");
    notice =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_request_notice (request_id, recipient_membership_id, notice_type)"
                + " VALUES (?, ?, 'SELECTED') RETURNING id",
            Long.class,
            request,
            me);
    manage(me);
  }

  private void manage(long member) {
    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
        member,
        visit.coordinationId());
  }

  private void narrow() {
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
            + " changed_at) VALUES (?, 'ASSIGNED_AND_SHARED', ?, now())",
        visit.owner().office().getId(),
        visit.owner().membership().getId());
  }

  private void assertUnread(int count) throws Exception {
    for (String query : new String[] {"", "?unread=true"}) {
      JsonNode page = read(URL + query);
      assertThat(page.get("items")).hasSize(count);
      assertThat(page.get("totalElements").intValue()).isEqualTo(count);
    }
    assertThat(read("/api/home").get("unreadVisitRequestNoticeCount").intValue()).isEqualTo(count);
  }

  private JsonNode read(String path) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(path, cookie)).andExpect(status().isOk()).andReturn());
  }

  private boolean unread() {
    return jdbcTemplate.queryForObject(
        "SELECT read_at IS NULL FROM visit_request_notice WHERE id = ?", Boolean.class, notice);
  }

  @Test
  void 방문을_넘긴_좁힌_직원에게는_방문_신청_알림과_건수가_남지_않고_읽음으로_바꿀_수도_없다() throws Exception {
    narrow();
    assertUnread(1);

    manage(them);

    assertUnread(0);
    assertError(
        mockMvc.perform(jsonPostAs(URL + "/" + notice + "/read", "", cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(jsonPostAs(URL + "/read-all", "", cookie))
        .andExpect(status().is2xxSuccessful());
    assertThat(unread()).isTrue();

    manage(me);
    assertUnread(1);
    mockMvc
        .perform(jsonPostAs(URL + "/" + notice + "/read", "", cookie))
        .andExpect(status().isNoContent());
    assertThat(unread()).isFalse();
    assertThat(read(URL).get("items")).hasSize(1);
    assertThat(read(URL + "?unread=true").get("items")).isEmpty();
  }

  @Test
  void 범위를_좁히지_않은_사무소에서는_방문을_넘긴_뒤에도_받은_알림이_그대로다() throws Exception {
    manage(them);

    assertUnread(1);
    mockMvc
        .perform(jsonPostAs(URL + "/read-all", "", cookie))
        .andExpect(status().is2xxSuccessful());
    assertThat(unread()).isFalse();
  }
}
