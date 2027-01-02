package com.sairo.be.domain.legal.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.OfficeSubprocessingConsentService;
import com.sairo.be.domain.legal.service.SubprocessingConsentCopy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@TestPropertySource(properties = "sairo.privacy.subprocessing-consent.enabled=true")
class OfficeSubprocessingConsentIntegrationTest extends PropertyIntegrationTestBase {

  private static final String URL = "/api/offices/current/subprocessing-consent";
  private static final String BOTH = "[\"SERVICE_INFRA\",\"CUSTOMER_EMAIL_VERIFICATION\"]";

  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private OfficeSubprocessingConsentService service;

  private long operatorId;

  @BeforeEach
  void createOperator() {
    operatorId =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES ('consent-op', '운영자', 'ACTIVE', true, 'x')"
                + " RETURNING id",
            Long.class);
  }

  private void publish(String docType, String version, String effective, boolean requiresConsent) {
    jdbcTemplate.update(
        "INSERT INTO policy_document (doc_type, version, status, body, change_summary,"
            + " requires_consent, effective_at, published_at, created_by_operator_id,"
            + " reviewed_by_operator_id, published_by_operator_id) VALUES (?, ?, 'PUBLISHED', ?,"
            + " '요약', ?, now() + (?::text)::interval, now() - interval '1 day', ?, ?, ?)",
        docType,
        version,
        docType + " " + version + " 본문",
        requiresConsent,
        effective,
        operatorId,
        operatorId,
        operatorId);
  }

  private void publishCurrent() {
    publish("PROCESSING_OUTSOURCING", "2.0", "-2 hours", true);
    publish("SUBPROCESSORS", "2.0", "-2 hours", true);
  }

  private static String consentBody(String purposes) {
    return consentBody("2.0", "2.0", purposes);
  }

  private static String consentBody(String notice, String providers, String purposes) {
    return "{\"noticeVersion\":\""
        + notice
        + "\",\"providerListVersion\":\""
        + providers
        + "\",\"copyVersion\":\""
        + SubprocessingConsentCopy.VERSION
        + "\",\"purposeCodes\":"
        + purposes
        + "}";
  }

  private long events(long officeId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM office_subprocessing_consent_event WHERE office_id = ?",
        Long.class,
        officeId);
  }

  @Test
  void 대표가_필수와_선택을_동의하면_버전과_해시와_동의자가_기록되고_상태가_유효해진다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);

    mockMvc
        .perform(jsonPostAs(URL, consentBody(BOTH), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.open").value(true))
        .andExpect(jsonPath("$.status.canManage").value(true))
        .andExpect(jsonPath("$.status.current.noticeVersion").value("2.0"))
        .andExpect(jsonPath("$.status.current.noticeSha256").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.status.current.providerListSha256").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.status.current.providerListBody").value("SUBPROCESSORS 2.0 본문"))
        .andExpect(jsonPath("$.status.copy.status").value("INTERNAL_CONFIRMED"))
        .andExpect(jsonPath("$.status.purposes[0].purposeCode").value("SERVICE_INFRA"))
        .andExpect(jsonPath("$.status.purposes[0].requirement").value("REQUIRED"))
        .andExpect(jsonPath("$.status.purposes[0].state").value("CONSENTED"))
        .andExpect(jsonPath("$.status.purposes[0].effective").value(true))
        .andExpect(jsonPath("$.status.purposes[1].requirement").value("OPTIONAL"))
        .andExpect(jsonPath("$.status.purposes[1].effective").value(true))
        .andExpect(jsonPath("$.status.purposes[0].recordedByName").exists());

    assertThat(events(owner.office().getId())).isEqualTo(2);
    var row =
        jdbcTemplate.queryForMap(
            "SELECT * FROM office_subprocessing_consent_event WHERE purpose_code ="
                + " 'CUSTOMER_EMAIL_VERIFICATION'");
    assertThat(row.get("event_type")).isEqualTo("CONSENT");
    assertThat(row.get("notice_version")).isEqualTo("2.0");
    assertThat(row.get("provider_list_version")).isEqualTo("2.0");
    assertThat(row.get("copy_version")).isEqualTo(SubprocessingConsentCopy.VERSION);
    assertThat(((String) row.get("notice_sha256"))).hasSize(64);
    assertThat(row.get("recorded_by_user_id")).isEqualTo(owner.user().getId());
    assertThat(row.get("recorded_by_membership_id")).isEqualTo(owner.membership().getId());
    assertThat(row.get("recorded_role")).isEqualTo("OWNER");
  }

  @Test
  void 표시와_가져오기는_별도_허용목록을_사용하고_구버전_이력의_필수값은_보전한다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(jsonPostAs(URL + "?view=display", consentBody(BOTH), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.postGracePolicy").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.status.current.noticeSha256").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.status.current.providerListSha256").doesNotHaveJsonPath());
    mockMvc
        .perform(authedGet(URL + "?view=display", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.current.providerListBody").value("SUBPROCESSORS 2.0 본문"))
        .andExpect(jsonPath("$.current.noticeVersion").value("2.0"))
        .andExpect(jsonPath("$.purposes[0].purposeCode").value("SERVICE_INFRA"))
        .andExpect(jsonPath("$.postGracePolicy").doesNotHaveJsonPath());
    mockMvc
        .perform(authedGet(URL + "/events", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].id").isNumber())
        .andExpect(jsonPath("$.items[0].purposeCode").isString())
        .andExpect(jsonPath("$.items[0].recordedByMembershipId").doesNotHaveJsonPath());
    mockMvc
        .perform(authedGet(URL + "/events?view=display", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].requirementType").isString())
        .andExpect(jsonPath("$.items[0].recordedAt").isString())
        .andExpect(jsonPath("$.items[0].id").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.items[0].purposeCode").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.items[0].recordedByMembershipId").doesNotHaveJsonPath());
    var employee = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    mockMvc
        .perform(authedGet(URL + "?view=access", employee))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(4))
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(jsonPath("$.canManage").value(false))
        .andExpect(jsonPath("$.restricted").value(false))
        .andExpect(jsonPath("$.open").value(true));
    assertError(
        mockMvc.perform(authedGet(URL + "/events?view=display", employee)), ErrorCode.FORBIDDEN);
    mockMvc
        .perform(authedGet(URL + "?view=display", employee))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.purposes[0].recordedByName").doesNotExist());
    assertThat(events(owner.office().getId())).isEqualTo(2);
    mockMvc
        .perform(
            jsonPostAs(
                URL + "/withdrawals?view=display",
                "{\"purposeCodes\":[\"CUSTOMER_EMAIL_VERIFICATION\"]}",
                cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.postGracePolicy").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.status.purposes[0].state").value("CONSENTED"))
        .andExpect(jsonPath("$.status.purposes[1].state").value("WITHDRAWN"));
    assertThat(events(owner.office().getId())).isEqualTo(3);
  }

  @Test
  void 대표가_아닌_구성원은_동의_철회_이력을_거절당하고_상태만_보며_동의자_이름은_보지_못한다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookieOf(owner))).andExpect(status().isOk());

    for (OfficeMembershipRole role :
        List.of(OfficeMembershipRole.AGENT, OfficeMembershipRole.DEPUTY)) {
      Cookie cookie = cookieOf(staffIn(owner.office(), role));
      assertError(
          mockMvc.perform(jsonPostAs(URL, consentBody("[\"SERVICE_INFRA\"]"), cookie)),
          ErrorCode.FORBIDDEN);
      assertError(
          mockMvc.perform(
              jsonPostAs(URL + "/withdrawals", "{\"purposeCodes\":[\"SERVICE_INFRA\"]}", cookie)),
          ErrorCode.FORBIDDEN);
      assertError(mockMvc.perform(authedGet(URL + "/events", cookie)), ErrorCode.FORBIDDEN);
      mockMvc
          .perform(authedGet(URL, cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.canManage").value(false))
          .andExpect(jsonPath("$.purposes[0].state").value("CONSENTED"))
          .andExpect(jsonPath("$.purposes[0].recordedByName").doesNotExist());
    }
    assertThat(events(owner.office().getId())).isEqualTo(2);
  }

  @Test
  void 대표_권한이_바뀌면_인증_시점의_역할로_상태와_이력을_읽거나_기록을_바꿀_수_없다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var original = owner.principal();
    Cookie cookie = cookieOf(owner);
    mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookie)).andExpect(status().isOk());
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'AGENT', version = version + 1 WHERE id = ?",
        original.membershipId());
    var mapper = JsonMapper.builder().build();
    var consent = mapper.readTree(consentBody(BOTH));
    var withdrawal = mapper.readTree("{\"purposeCodes\":[\"SERVICE_INFRA\"]}");

    assertForbidden(() -> service.status(original));
    assertForbidden(() -> service.access(original));
    assertForbidden(() -> service.events(original));
    assertForbidden(() -> service.record(original, consent));
    assertForbidden(() -> service.withdraw(original, withdrawal));
    assertThat(events(original.officeId())).isEqualTo(2);

    var current =
        new TestData.Staff(
            owner.user(),
            owner.office(),
            officeMembershipRepository.findById(original.membershipId()).orElseThrow());
    Cookie refreshed = cookieOf(current);
    mockMvc
        .perform(authedGet(URL + "?view=display", refreshed))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.canManage").value(false))
        .andExpect(jsonPath("$.purposes[0].recordedByName").doesNotExist());
    assertError(
        mockMvc.perform(authedGet(URL + "/events?view=display", refreshed)), ErrorCode.FORBIDDEN);
  }

  @Test
  void 정지된_소속은_이전에_인증한_상태로_다시_조회하지_못한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var member = staffIn(owner.office(), OfficeMembershipRole.DEPUTY).principal();
    assertThat(service.access(member).canManage()).isFalse();
    mockMvc
        .perform(
            jsonPostAs(
                "/api/memberships/" + member.membershipId() + "/suspend",
                "{\"reason\":\"점검\"}",
                cookieOf(owner)))
        .andExpect(status().isOk());
    assertForbidden(() -> service.status(member));
    assertForbidden(() -> service.access(member));
  }

  @Test
  void 소속과_사용자가_다르거나_계정이_탈퇴하면_간략_조회도_허용하지_않는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER).principal();
    var other = newStaff(OfficeMembershipRole.OWNER).principal();
    var wrongUser =
        new StaffPrincipal(
            other.userId(), owner.membershipId(), owner.officeId(), other.name(), owner.role());
    var wrongOffice =
        new StaffPrincipal(
            owner.userId(), owner.membershipId(), other.officeId(), owner.name(), owner.role());
    assertForbidden(() -> service.access(wrongUser));
    assertForbidden(() -> service.events(wrongOffice));
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        owner.userId());
    assertForbidden(() -> service.access(owner));
    assertForbidden(() -> service.events(owner));
    assertThat(events(owner.officeId())).isZero();
  }

  private static void assertForbidden(Runnable request) {
    assertThatThrownBy(request::run)
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
  }

  @Test
  void 로그인하지_않으면_401이다() throws Exception {
    assertError(mockMvc.perform(authedGet(URL, null)), ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), null)), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 화면이_본_버전이_현재와_다르면_409이고_기록이_생기지_않는다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);

    assertError(
        mockMvc.perform(jsonPostAs(URL, consentBody("1.0", "2.0", BOTH), cookie)),
        ErrorCode.VERSION_CONFLICT);
    assertError(
        mockMvc.perform(jsonPostAs(URL, consentBody("2.0", "1.0", BOTH), cookie)),
        ErrorCode.VERSION_CONFLICT);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                URL,
                "{\"noticeVersion\":\"2.0\",\"providerListVersion\":\"2.0\","
                    + "\"copyVersion\":\"OLD\",\"purposeCodes\":[\"SERVICE_INFRA\"]}",
                cookie)),
        ErrorCode.VERSION_CONFLICT);
    assertThat(events(owner.office().getId())).isZero();
  }

  @Test
  void 동의_기준_문서가_게시되지_않았으면_동의를_받지_않고_상태는_닫혀_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);

    mockMvc
        .perform(authedGet(URL, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(jsonPath("$.open").value(false))
        .andExpect(jsonPath("$.graceActive").value(false))
        .andExpect(jsonPath("$.graceEndsOn").doesNotExist())
        .andExpect(jsonPath("$.postGracePolicy").value("UNDECIDED"))
        .andExpect(jsonPath("$.current").doesNotExist());
    assertError(
        mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookie)), ErrorCode.FEATURE_NOT_OPEN);

    publish("PROCESSING_OUTSOURCING", "2.0", "-2 hours", true);
    assertError(
        mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookie)), ErrorCode.FEATURE_NOT_OPEN);
    publish("SUBPROCESSORS", "2.0", "2 hours", true);
    assertError(
        mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookie)), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(events(owner.office().getId())).isZero();
  }

  @Test
  void 같은_동의를_다시_보내도_새_기록이_없고_필수_없는_선택_동의는_거절한다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);

    assertFieldError(
        mockMvc.perform(jsonPostAs(URL, consentBody("[\"CUSTOMER_EMAIL_VERIFICATION\"]"), cookie)),
        "purposeCodes",
        "INVALID_VALUE");
    assertThat(events(owner.office().getId())).isZero();

    mockMvc
        .perform(jsonPostAs(URL, consentBody("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.purposes[1].state").value("NOT_CONSENTED"))
        .andExpect(jsonPath("$.status.purposes[1].effective").value(false));
    mockMvc
        .perform(jsonPostAs(URL, consentBody("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(jsonPath("$.changed").value(false));
    mockMvc
        .perform(jsonPostAs(URL, consentBody(BOTH), cookie))
        .andExpect(jsonPath("$.changed").value(true));
    mockMvc
        .perform(jsonPostAs(URL, consentBody(BOTH), cookie))
        .andExpect(jsonPath("$.changed").value(false));
    assertThat(events(owner.office().getId())).isEqualTo(2);
  }

  @Test
  void 잘못된_목적_코드와_허용되지_않는_필드는_400이다() throws Exception {
    publishCurrent();
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));

    assertFieldError(
        mockMvc.perform(jsonPostAs(URL, consentBody("[\"MARKETING\"]"), cookie)),
        "purposeCodes",
        "INVALID_VALUE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(URL, consentBody("[\"SERVICE_INFRA\",\"SERVICE_INFRA\"]"), cookie)),
        "purposeCodes",
        "INVALID_VALUE");
    assertFieldError(
        mockMvc.perform(jsonPostAs(URL, consentBody("[]"), cookie)),
        "purposeCodes",
        "OUT_OF_RANGE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                URL,
                "{\"noticeVersion\":\"2.0\",\"providerListVersion\":\"2.0\","
                    + "\"copyVersion\":\"x\",\"purposeCodes\":[\"SERVICE_INFRA\"],\"officeId\":9}",
                cookie)),
        "officeId",
        "NOT_ALLOWED");
  }

  @Test
  void 철회는_이력으로_남고_재동의는_새_행이며_이력은_수정할_수_없다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookie)).andExpect(status().isOk());

    mockMvc
        .perform(
            jsonPostAs(
                URL + "/withdrawals",
                "{\"purposeCodes\":[\"CUSTOMER_EMAIL_VERIFICATION\"]}",
                cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.purposes[0].state").value("CONSENTED"))
        .andExpect(jsonPath("$.status.purposes[1].state").value("WITHDRAWN"))
        .andExpect(jsonPath("$.status.purposes[1].effective").value(false));
    mockMvc
        .perform(
            jsonPostAs(
                URL + "/withdrawals",
                "{\"purposeCodes\":[\"CUSTOMER_EMAIL_VERIFICATION\"]}",
                cookie))
        .andExpect(jsonPath("$.changed").value(false));
    mockMvc
        .perform(jsonPostAs(URL, consentBody(BOTH), cookie))
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.purposes[1].state").value("CONSENTED"));

    mockMvc
        .perform(authedGet(URL + "/events", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(4))
        .andExpect(jsonPath("$.items[0].eventType").value("CONSENT"))
        .andExpect(jsonPath("$.items[1].eventType").value("WITHDRAWAL"))
        .andExpect(jsonPath("$.items[1].purposeCode").value("CUSTOMER_EMAIL_VERIFICATION"));

    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE office_subprocessing_consent_event SET event_type = 'WITHDRAWAL'"))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("immutable");
  }

  @Test
  void 필수_동의를_철회하면_같은_트랜잭션에서_선택_동의도_철회_행이_남고_필수만_재동의해도_되살아나지_않는다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookie)).andExpect(status().isOk());

    mockMvc
        .perform(jsonPostAs(URL + "/withdrawals", "{\"purposeCodes\":[\"SERVICE_INFRA\"]}", cookie))
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.purposes[0].state").value("WITHDRAWN"))
        .andExpect(jsonPath("$.status.purposes[1].state").value("WITHDRAWN"))
        .andExpect(jsonPath("$.status.purposes[1].effective").value(false));
    assertThat(events(owner.office().getId())).isEqualTo(4);

    mockMvc
        .perform(jsonPostAs(URL, consentBody("[\"SERVICE_INFRA\"]"), cookie))
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.purposes[0].state").value("CONSENTED"))
        .andExpect(jsonPath("$.status.purposes[0].effective").value(true))
        .andExpect(jsonPath("$.status.purposes[1].state").value("WITHDRAWN"))
        .andExpect(jsonPath("$.status.purposes[1].effective").value(false));

    mockMvc
        .perform(jsonPostAs(URL, consentBody(BOTH), cookie))
        .andExpect(jsonPath("$.status.purposes[1].state").value("CONSENTED"))
        .andExpect(jsonPath("$.status.purposes[1].effective").value(true));
  }

  @Test
  void 이전_문구_버전으로_한_동의는_현재_문구에_유효하지_않고_다시_동의하면_새_행이_쌓인다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    for (String purpose : List.of("SERVICE_INFRA", "CUSTOMER_EMAIL_VERIFICATION")) {
      insertEvent(owner, purpose, "SUBPROC-COPY-C1");
    }

    mockMvc
        .perform(authedGet(URL, cookie))
        .andExpect(jsonPath("$.purposes[0].state").value("RECONSENT_REQUIRED"))
        .andExpect(jsonPath("$.purposes[0].effective").value(false))
        .andExpect(jsonPath("$.purposes[1].state").value("RECONSENT_REQUIRED"))
        .andExpect(jsonPath("$.purposes[1].effective").value(false));

    mockMvc
        .perform(jsonPostAs(URL, consentBody(BOTH), cookie))
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.purposes[0].state").value("CONSENTED"))
        .andExpect(jsonPath("$.status.purposes[1].effective").value(true));
    assertThat(events(owner.office().getId())).isEqualTo(4);
  }

  @Test
  void 기준_문서가_없으면_동의_행이_있어도_상태의_유효가_거짓이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    for (String purpose : List.of("SERVICE_INFRA", "CUSTOMER_EMAIL_VERIFICATION")) {
      insertEvent(owner, purpose, SubprocessingConsentCopy.VERSION);
    }

    mockMvc
        .perform(authedGet(URL, cookieOf(owner)))
        .andExpect(jsonPath("$.open").value(false))
        .andExpect(jsonPath("$.purposes[0].effective").value(false))
        .andExpect(jsonPath("$.purposes[1].effective").value(false));
  }

  @Test
  void 동의_이력은_데이터베이스에서도_삭제할_수_없고_파기_경로만_지울_수_있다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    insertEvent(owner, "SERVICE_INFRA", SubprocessingConsentCopy.VERSION);

    assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM office_subprocessing_consent_event"))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("append-only");
    assertThat(events(owner.office().getId())).isEqualTo(1);

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              jdbcTemplate.queryForObject(
                  "SELECT set_config('sairo.privacy_evidence_purge', 'on', true)", String.class);
              jdbcTemplate.update("DELETE FROM office_subprocessing_consent_event");
            });
    assertThat(events(owner.office().getId())).isZero();
  }

  private void insertEvent(TestData.Staff owner, String purpose, String copyVersion) {
    jdbcTemplate.update(
        "INSERT INTO office_subprocessing_consent_event (office_id, purpose_code,"
            + " requirement_type, event_type, notice_version, provider_list_version,"
            + " notice_sha256, provider_list_sha256, copy_version, copy_sha256,"
            + " recorded_by_user_id, recorded_by_membership_id, recorded_role, recorded_at)"
            + " VALUES (?, ?, ?, 'CONSENT', '2.0', '2.0', ?, ?, ?, ?, ?, ?, 'OWNER', now())",
        owner.office().getId(),
        purpose,
        "SERVICE_INFRA".equals(purpose) ? "REQUIRED" : "OPTIONAL",
        "a".repeat(64),
        "b".repeat(64),
        copyVersion,
        "c".repeat(64),
        owner.user().getId(),
        owner.membership().getId());
  }

  @Test
  void 수탁사_목록이_새_버전으로_바뀌면_다시_동의해야_하고_안내만_가벼운_버전이면_유지된다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookie)).andExpect(status().isOk());

    publish("PROCESSING_OUTSOURCING", "2.1", "-1 hours", false);
    mockMvc
        .perform(authedGet(URL, cookie))
        .andExpect(jsonPath("$.purposes[0].state").value("CONSENTED"))
        .andExpect(jsonPath("$.current.noticeVersion").value("2.0"));

    publish("SUBPROCESSORS", "3.0", "-30 minutes", true);
    mockMvc
        .perform(authedGet(URL, cookie))
        .andExpect(jsonPath("$.current.providerListVersion").value("3.0"))
        .andExpect(jsonPath("$.purposes[0].state").value("RECONSENT_REQUIRED"))
        .andExpect(jsonPath("$.purposes[0].effective").value(false))
        .andExpect(jsonPath("$.purposes[1].state").value("RECONSENT_REQUIRED"));

    assertError(
        mockMvc.perform(jsonPostAs(URL, consentBody("2.0", "2.0", BOTH), cookie)),
        ErrorCode.VERSION_CONFLICT);
    mockMvc
        .perform(jsonPostAs(URL, consentBody("2.0", "3.0", BOTH), cookie))
        .andExpect(jsonPath("$.changed").value(true))
        .andExpect(jsonPath("$.status.purposes[0].state").value("CONSENTED"))
        .andExpect(jsonPath("$.status.purposes[0].consentedProviderListVersion").value("3.0"));
    assertThat(events(owner.office().getId())).isEqualTo(4);
  }

  @Test
  void 사무소마다_상태와_이력이_분리돼_다른_사무소_동의가_보이지_않는다() throws Exception {
    publishCurrent();
    var first = newStaff(OfficeMembershipRole.OWNER);
    var second = newStaff(OfficeMembershipRole.OWNER);
    mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookieOf(first))).andExpect(status().isOk());

    mockMvc
        .perform(authedGet(URL, cookieOf(second)))
        .andExpect(jsonPath("$.purposes[0].state").value("NOT_CONSENTED"))
        .andExpect(jsonPath("$.purposes[1].state").value("NOT_CONSENTED"));
    mockMvc
        .perform(authedGet(URL + "/events", cookieOf(second)))
        .andExpect(jsonPath("$.items.length()").value(0));
    mockMvc
        .perform(
            jsonPostAs(
                URL + "/withdrawals", "{\"purposeCodes\":[\"SERVICE_INFRA\"]}", cookieOf(second)))
        .andExpect(jsonPath("$.changed").value(false));
    assertThat(events(first.office().getId())).isEqualTo(2);
    assertThat(events(second.office().getId())).isZero();
  }

  @Test
  void 대표가_아닌_소속으로는_데이터베이스에서도_기록할_수_없다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);

    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "INSERT INTO office_subprocessing_consent_event (office_id, purpose_code,"
                        + " requirement_type, event_type, notice_version, provider_list_version,"
                        + " notice_sha256, provider_list_sha256, copy_version, copy_sha256,"
                        + " recorded_by_user_id, recorded_by_membership_id, recorded_role,"
                        + " recorded_at) VALUES (?, 'SERVICE_INFRA', 'REQUIRED', 'CONSENT', '1',"
                        + " '1', ?, ?, 'c', ?, ?, ?, 'OWNER', now())",
                    owner.office().getId(),
                    "a".repeat(64),
                    "b".repeat(64),
                    "c".repeat(64),
                    agent.user().getId(),
                    agent.membership().getId()))
        .isInstanceOf(DataAccessException.class)
        .hasMessageContaining("approved owner");
    assertThat(events(owner.office().getId())).isZero();
  }

  @Test
  void 같은_사무소에서_동시에_동의해도_목적마다_한_건만_기록된다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      results.add(
          pool.submit(
              () -> {
                start.await();
                return mockMvc
                    .perform(jsonPostAs(URL, consentBody(BOTH), cookie))
                    .andReturn()
                    .getResponse()
                    .getStatus();
              }));
    }
    start.countDown();
    for (Future<Integer> result : results) {
      assertThat(result.get(30, TimeUnit.SECONDS)).isEqualTo(200);
    }
    pool.shutdown();

    assertThat(events(owner.office().getId())).isEqualTo(2);
  }

  @Test
  void 동의와_철회가_경합해도_마지막_기록이_상태가_되고_이력은_순서대로_쌓인다() throws Exception {
    publishCurrent();
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    mockMvc.perform(jsonPostAs(URL, consentBody(BOTH), cookie)).andExpect(status().isOk());
    int threads = 6;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    for (int i = 0; i < threads; i++) {
      boolean withdraw = i % 2 == 0;
      results.add(
          pool.submit(
              () -> {
                start.await();
                var request =
                    withdraw
                        ? jsonPostAs(
                            URL + "/withdrawals",
                            "{\"purposeCodes\":[\"CUSTOMER_EMAIL_VERIFICATION\"]}",
                            cookie)
                        : jsonPostAs(URL, consentBody(BOTH), cookie);
                return mockMvc.perform(request).andReturn().getResponse().getStatus();
              }));
    }
    start.countDown();
    for (Future<Integer> result : results) {
      assertThat(result.get(30, TimeUnit.SECONDS)).isEqualTo(200);
    }
    pool.shutdown();

    List<String> types =
        jdbcTemplate.queryForList(
            "SELECT event_type FROM office_subprocessing_consent_event WHERE purpose_code ="
                + " 'CUSTOMER_EMAIL_VERIFICATION' ORDER BY id",
            String.class);
    for (int i = 1; i < types.size(); i++) {
      assertThat(types.get(i)).as("연속 같은 이벤트는 기록하지 않는다").isNotEqualTo(types.get(i - 1));
    }
    String last = types.get(types.size() - 1);
    mockMvc
        .perform(authedGet(URL, cookie))
        .andExpect(
            jsonPath("$.purposes[1].state")
                .value("CONSENT".equals(last) ? "CONSENTED" : "WITHDRAWN"));
  }
}
