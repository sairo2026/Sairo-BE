package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(properties = "sairo.office.co-owner-enabled=true")
class CoOwnerIntegrationTest extends PropertyIntegrationTestBase {

  private static final String CO_OWNERS = "/api/offices/current/co-owners";
  private static final String WORK_STATUS = "/api/offices/current/work-status";
  private static final String CONSENT_EVENTS = "/api/offices/current/subprocessing-consent/events";

  private TestData.Staff owner;
  private TestData.Staff partner;
  private Cookie ownerCookie;
  private Cookie partnerCookie;

  @BeforeEach
  void setUp() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    partner = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    ownerCookie = cookieOf(owner);
    partnerCookie = cookieOf(partner);
  }

  private static String target(TestData.Staff staff) {
    return CO_OWNERS + "/" + staff.membership().getId();
  }

  private ResultActions grant(TestData.Staff staff, String permissions, String ifMatch)
      throws Exception {
    grantStepUp(ownerCookie);
    return mockMvc.perform(
        jsonPutAs(target(staff), "{\"permissions\":[" + permissions + "]}", ownerCookie, ifMatch));
  }

  private void grantStaff() throws Exception {
    grant(partner, "\"STAFF\"", null).andExpect(status().isOk());
  }

  private ResultActions suspendMember(TestData.Staff staff, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/memberships/" + staff.membership().getId() + "/suspend",
            "{\"reason\":\"정리\"}",
            cookie));
  }

  @Test
  void 지정한_권한만_바로_열리고_결제와_폐쇄와_공동_대표_지정은_열리지_않는다() throws Exception {
    assertError(mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)), ErrorCode.FORBIDDEN);

    grant(partner, "\"STAFF\"", null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.membershipId").value(partner.membership().getId()))
        .andExpect(jsonPath("$.status").value("ACTIVE"))
        .andExpect(jsonPath("$.permissions.length()").value(1))
        .andExpect(jsonPath("$.version").value(1));

    mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)).andExpect(status().isOk());
    mockMvc
        .perform(
            authedGet("/api/offices/current/memberships", partnerCookie).param("status", "PENDING"))
        .andExpect(status().isOk());
    assertError(mockMvc.perform(authedGet(CONSENT_EVENTS, partnerCookie)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(authedGet("/api/billing/invoices", partnerCookie)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(jsonPostAs("/api/offices/current/close", "{}", partnerCookie)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(jsonPostAs("/api/offices/current/owner-transfer", "{}", partnerCookie)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(
            jsonPutAs(target(partner), "{\"permissions\":[\"STAFF\"]}", partnerCookie, null)),
        ErrorCode.FORBIDDEN);

    mockMvc
        .perform(authedGet(CO_OWNERS, partnerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(jsonPath("$.canManage").value(false))
        .andExpect(jsonPath("$.myPermissions[0]").value("STAFF"))
        .andExpect(jsonPath("$.items.length()").value(1));
  }

  @Test
  void 동의_권한은_구성원_관리와_따로_주고_권한_변경은_버전을_확인한다() throws Exception {
    grant(partner, "\"CONSENT\"", null).andExpect(status().isOk());
    mockMvc.perform(authedGet(CONSENT_EVENTS, partnerCookie)).andExpect(status().isOk());
    assertError(mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)), ErrorCode.FORBIDDEN);

    assertError(grant(partner, "\"STAFF\"", null), ErrorCode.INVALID_REQUEST);
    assertError(grant(partner, "\"STAFF\"", "9"), ErrorCode.VERSION_CONFLICT);
    grant(partner, "\"STAFF\"", "1")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(2));
    assertError(mockMvc.perform(authedGet(CONSENT_EVENTS, partnerCookie)), ErrorCode.FORBIDDEN);
    mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)).andExpect(status().isOk());
  }

  @Test
  void 동의_기록은_권한이_있는_공동_대표만_데이터베이스가_받는다() throws Exception {
    String insert =
        "INSERT INTO office_subprocessing_consent_event (office_id, purpose_code,"
            + " requirement_type, event_type, notice_version, provider_list_version,"
            + " notice_sha256, provider_list_sha256, copy_version, copy_sha256,"
            + " recorded_by_user_id, recorded_by_membership_id, recorded_role, recorded_at)"
            + " VALUES (?, 'SERVICE_INFRA', 'REQUIRED', 'CONSENT', '1', '1', repeat('a', 64),"
            + " repeat('b', 64), '1', repeat('c', 64), ?, ?, ?, now())";
    Object[] asCoOwner = {
      owner.office().getId(), partner.user().getId(), partner.membership().getId(), "CO_OWNER"
    };
    grantStaff();
    assertThatThrownBy(() -> jdbcTemplate.update(insert, asCoOwner))
        .isInstanceOf(DataIntegrityViolationException.class);
    grant(partner, "\"STAFF\",\"CONSENT\"", "1").andExpect(status().isOk());
    assertThat(jdbcTemplate.update(insert, asCoOwner)).isEqualTo(1);
    asCoOwner[3] = "OWNER";
    assertThatThrownBy(() -> jdbcTemplate.update(insert, asCoOwner))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void 정지하면_다시_로그인하지_않아도_바로_막히고_재개하면_열린다() throws Exception {
    grantStaff();
    mockMvc
        .perform(jsonPostAs(target(partner) + "/suspend", "{}", ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("SUSPENDED"));
    mockMvc
        .perform(jsonPostAs(target(partner) + "/suspend", "{}", ownerCookie))
        .andExpect(status().isOk());
    assertError(mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(jsonPostAs(target(partner) + "/resume", "{}", ownerCookie)),
        ErrorCode.STEP_UP_REQUIRED);
    grantStepUp(ownerCookie);
    mockMvc
        .perform(jsonPostAs(target(partner) + "/resume", "{}", ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACTIVE"));
    mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)).andExpect(status().isOk());

    mockMvc.perform(deleteAs(target(partner), ownerCookie)).andExpect(status().isNoContent());
    mockMvc.perform(deleteAs(target(partner), ownerCookie)).andExpect(status().isNoContent());
    assertError(mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)), ErrorCode.FORBIDDEN);
  }

  @Test
  void 공동_대표는_직원은_정지할_수_있지만_주_대표와_다른_공동_대표와_자신은_건드리지_못한다() throws Exception {
    var second = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    grantStaff();
    grant(second, "\"CONSENT\"", null).andExpect(status().isOk());

    suspendMember(agent, partnerCookie).andExpect(status().isOk());
    assertError(suspendMember(second, partnerCookie), ErrorCode.FORBIDDEN);
    assertError(suspendMember(partner, partnerCookie), ErrorCode.FORBIDDEN);
    assertError(suspendMember(owner, partnerCookie), ErrorCode.LAST_OWNER);
    assertError(suspendMember(agent, cookieOf(second)), ErrorCode.FORBIDDEN);
  }

  @Test
  void 공동_대표가_있어도_주_대표는_나갈_수_없고_소속이_끝난_공동_대표_권한은_되살아나지_않는다() throws Exception {
    grantStaff();
    assertError(
        mockMvc.perform(jsonPostAs("/api/memberships/me/leave", "{}", ownerCookie)),
        ErrorCode.LAST_OWNER);

    suspendMember(partner, ownerCookie).andExpect(status().isOk());
    mockMvc
        .perform(
            jsonPostAs(
                "/api/memberships/" + partner.membership().getId() + "/reinstate",
                "{}",
                ownerCookie))
        .andExpect(status().isOk());
    assertError(mockMvc.perform(authedGet(WORK_STATUS, cookieOf(partner))), ErrorCode.FORBIDDEN);
    mockMvc
        .perform(authedGet(CO_OWNERS, ownerCookie))
        .andExpect(jsonPath("$.canManage").value(true))
        .andExpect(jsonPath("$.items.length()").value(0));
  }

  @Test
  void 재인증_없이는_지정할_수_없고_보조원과_다른_사무소_구성원은_대상이_아니다() throws Exception {
    assertError(
        mockMvc.perform(
            jsonPutAs(target(partner), "{\"permissions\":[\"STAFF\"]}", ownerCookie, null)),
        ErrorCode.STEP_UP_REQUIRED);
    assertError(grant(partner, "", null), ErrorCode.INVALID_REQUEST);
    assertError(grant(partner, "\"BILLING\"", null), ErrorCode.INVALID_REQUEST);
    assertError(
        grant(staffIn(owner.office(), OfficeMembershipRole.DEPUTY), "\"STAFF\"", null),
        ErrorCode.INVALID_REQUEST);
    assertError(grant(owner, "\"STAFF\"", null), ErrorCode.INVALID_REQUEST);
    assertError(
        grant(newStaff(OfficeMembershipRole.AGENT), "\"STAFF\"", null),
        ErrorCode.RESOURCE_NOT_FOUND);
  }
}
