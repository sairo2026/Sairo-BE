package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.service.OfficeClosureMembershipService;
import com.sairo.be.domain.office.service.OfficeWithdrawalService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
@TestPropertySource(properties = "sairo.office.co-owner-enabled=true")
class CoOwnerIntegrationTest extends PropertyIntegrationTestBase {

  private static final String CO_OWNERS = "/api/offices/current/co-owners";
  private static final String WORK_STATUS = "/api/offices/current/work-status";
  private static final String CONSENT_EVENTS = "/api/offices/current/subprocessing-consent/events";

  @Autowired private OfficeWithdrawalService withdrawalService;
  @Autowired private OfficeClosureMembershipService closureService;
  @Autowired private PlatformTransactionManager transactions;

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

  private String storedStatus() {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM office_co_owner WHERE membership_id = ? ORDER BY id DESC LIMIT 1",
        String.class,
        partner.membership().getId());
  }

  private void history(String from, String to, String reason) {
    jdbcTemplate.update(
        "INSERT INTO office_membership_status_history (membership_id, from_status, to_status,"
            + " changed_by_type, changed_by_membership_id, reason, created_at) VALUES (?, ?, ?,"
            + " 'OWNER', ?, ?, clock_timestamp())",
        partner.membership().getId(),
        from,
        to,
        owner.membership().getId(),
        reason);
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

    mockMvc
        .perform(authedGet(WORK_STATUS, partnerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.members.length()").value(2));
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

  private void release(String path) throws Exception {
    switch (path) {
      case "SUSPENDED_THEN_ENDED" -> {
        mockMvc
            .perform(jsonPostAs(target(partner) + "/suspend", "{}", ownerCookie))
            .andExpect(status().isOk());
        mockMvc.perform(deleteAs(target(partner), ownerCookie)).andExpect(status().isNoContent());
      }
      case "MEMBERSHIP_SUSPENDED" -> {
        suspendMember(partner, ownerCookie).andExpect(status().isOk());
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/memberships/" + partner.membership().getId() + "/reinstate",
                    "{}",
                    ownerCookie))
            .andExpect(status().isOk());
      }
      default ->
          mockMvc.perform(deleteAs(target(partner), ownerCookie)).andExpect(status().isNoContent());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"ENDED", "SUSPENDED_THEN_ENDED", "MEMBERSHIP_SUSPENDED"})
  void 해제되기_전에_열어_둔_화면의_저장은_권한을_되살리지_않는다(String path) throws Exception {
    grantStaff();
    release(path);

    for (String stale : List.of("1", "2", "3")) {
      assertError(grant(partner, "\"STAFF\",\"CONSENT\"", stale), ErrorCode.VERSION_CONFLICT);
    }

    assertThat(storedStatus()).isEqualTo("ENDED");
    assertError(mockMvc.perform(authedGet(WORK_STATUS, cookieOf(partner))), ErrorCode.FORBIDDEN);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ENDED", "SUSPENDED_THEN_ENDED", "MEMBERSHIP_SUSPENDED"})
  void 해제한_뒤_다시_지정해도_예전_버전은_맞지_않는다(String path) throws Exception {
    grantStaff();
    release(path);
    grantStaff();

    for (String stale : List.of("1", "2")) {
      assertError(grant(partner, "\"STAFF\",\"CONSENT\"", stale), ErrorCode.VERSION_CONFLICT);
    }
    assertError(grant(partner, "\"CONSENT\"", null), ErrorCode.INVALID_REQUEST);

    assertError(mockMvc.perform(authedGet(CONSENT_EVENTS, cookieOf(partner))), ErrorCode.FORBIDDEN);
    String current =
        jdbcTemplate.queryForObject(
            "SELECT version::text FROM office_co_owner WHERE membership_id = ? AND status ="
                + " 'ACTIVE'",
            String.class,
            partner.membership().getId());
    grant(partner, "\"STAFF\",\"CONSENT\"", current).andExpect(status().isOk());
  }

  @Test
  void 공동_대표인_적이_없는_구성원에게_버전을_보내면_지정하지_않는다() throws Exception {
    assertError(grant(partner, "\"STAFF\"", "1"), ErrorCode.VERSION_CONFLICT);
    assertError(grant(partner, "\"STAFF\"", "old"), ErrorCode.INVALID_REQUEST);

    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM office_co_owner", Long.class))
        .isZero();
  }

  @Test
  void 동의_기록은_권한이_있는_공동_대표만_데이터베이스가_받는다() throws Exception {
    grantStaff();
    assertThatThrownBy(() -> recordConsent("CO_OWNER"))
        .isInstanceOf(DataIntegrityViolationException.class);
    grant(partner, "\"STAFF\",\"CONSENT\"", "1").andExpect(status().isOk());
    assertThat(recordConsent("CO_OWNER")).isEqualTo(1);
    assertThatThrownBy(() -> recordConsent("OWNER"))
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
    resume("2").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
    mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)).andExpect(status().isOk());

    mockMvc.perform(deleteAs(target(partner), ownerCookie)).andExpect(status().isNoContent());
    mockMvc.perform(deleteAs(target(partner), ownerCookie)).andExpect(status().isNoContent());
    assertError(mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)), ErrorCode.FORBIDDEN);
  }

  private ResultActions resume(String ifMatch) throws Exception {
    grantStepUp(ownerCookie);
    var request = jsonPostAs(target(partner) + "/resume", "{}", ownerCookie);
    return mockMvc.perform(ifMatch == null ? request : request.header("If-Match", ifMatch));
  }

  private void suspendCoOwner() throws Exception {
    mockMvc
        .perform(jsonPostAs(target(partner) + "/suspend", "{}", ownerCookie))
        .andExpect(status().isOk());
  }

  @Test
  void 정지_해제는_지금_버전을_보내야_하고_예전에_본_버전으로는_풀리지_않는다() throws Exception {
    grantStaff();
    suspendCoOwner();

    assertError(resume(null), ErrorCode.INVALID_REQUEST);
    assertError(resume("1"), ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.currentVersion").value(2));
    assertThat(storedStatus()).isEqualTo("SUSPENDED");

    resume("2").andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));
    suspendCoOwner();
    for (String stale : List.of("1", "2", "3")) {
      assertError(resume(stale), ErrorCode.VERSION_CONFLICT)
          .andExpect(jsonPath("$.currentVersion").value(4));
    }
    assertThat(storedStatus()).isEqualTo("SUSPENDED");
    assertError(mockMvc.perform(authedGet(WORK_STATUS, cookieOf(partner))), ErrorCode.FORBIDDEN);
  }

  @Test
  void 이미_풀린_정지도_예전_버전이면_거절하고_해제된_공동_대표는_찾을_수_없다() throws Exception {
    grantStaff();
    suspendCoOwner();
    resume("2").andExpect(status().isOk());
    assertError(resume("2"), ErrorCode.VERSION_CONFLICT);
    resume("3").andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));

    mockMvc.perform(deleteAs(target(partner), ownerCookie)).andExpect(status().isNoContent());
    for (String version : List.of("3", "4")) {
      assertError(resume(version), ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertError(resume(null), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(storedStatus()).isEqualTo("ENDED");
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

  @ParameterizedTest
  @ValueSource(strings = {"SUSPENDED", "ROLE", "ROLE_CHANGED", "TRANSFER"})
  void 꺼_둔_동안_소속이_끊기거나_역할이_바뀐_권한은_다시_켜도_살아나지_않고_새로_지정할_수_있다(String interruption) throws Exception {
    grant(partner, "\"STAFF\",\"CONSENT\"", null).andExpect(status().isOk());
    history("APPROVED", "APPROVED", "LEGAL_IDENTITY_RECORDED: EMPLOYED_AGENT");
    mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)).andExpect(status().isOk());

    switch (interruption) {
      case "SUSPENDED" -> {
        history("APPROVED", "SUSPENDED", "정리");
        history("SUSPENDED", "APPROVED", null);
      }
      case "ROLE" -> history("APPROVED", "APPROVED", "ROLE_PROMOTED_TO_AGENT: 확인");
      case "ROLE_CHANGED" -> history("APPROVED", "APPROVED", "ROLE_CHANGED_TO_DEPUTY");
      default ->
          jdbcTemplate.update(
              "INSERT INTO office_owner_transfer (office_id, from_membership_id, to_membership_id,"
                  + " status, requested_at, accept_deadline_at, accepted_at, completed_at) VALUES"
                  + " (?, ?, ?, 'COMPLETED', now(), now() + interval '7 days', now(),"
                  + " clock_timestamp())",
              owner.office().getId(),
              owner.membership().getId(),
              partner.membership().getId());
    }

    assertThat(storedStatus()).isEqualTo("ACTIVE");
    assertError(mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet(CONSENT_EVENTS, partnerCookie)), ErrorCode.FORBIDDEN);
    assertThatThrownBy(() -> recordConsent("CO_OWNER"))
        .isInstanceOf(DataIntegrityViolationException.class);
    mockMvc
        .perform(authedGet(CO_OWNERS, ownerCookie))
        .andExpect(jsonPath("$.items.length()").value(0));

    grantStaff();
    mockMvc.perform(authedGet(WORK_STATUS, partnerCookie)).andExpect(status().isOk());
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void 탈퇴하거나_사무소가_종료되면_권한도_함께_끝난다(boolean withdrawal) throws Exception {
    grantStaff();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              if (withdrawal) {
                withdrawalService.releaseForWithdrawal(partner.user().getId(), Instant.now());
              } else {
                closureService.releaseAll(owner.office().getId(), Instant.now());
              }
            });
    assertThat(storedStatus()).isEqualTo("ENDED");
  }

  private int recordConsent(String role) {
    return jdbcTemplate.update(
        "INSERT INTO office_subprocessing_consent_event (office_id, purpose_code,"
            + " requirement_type, event_type, notice_version, provider_list_version,"
            + " notice_sha256, provider_list_sha256, copy_version, copy_sha256,"
            + " recorded_by_user_id, recorded_by_membership_id, recorded_role, recorded_at)"
            + " VALUES (?, 'SERVICE_INFRA', 'REQUIRED', 'CONSENT', '1', '1', repeat('a', 64),"
            + " repeat('b', 64), '1', repeat('c', 64), ?, ?, ?, now())",
        owner.office().getId(),
        partner.user().getId(),
        partner.membership().getId(),
        role);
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
