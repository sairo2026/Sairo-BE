package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.GuestConsentCopy;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.privacy.guest-consent.enabled=true",
      "sairo.privacy.guest-consent.customer-email-gate=true",
      "sairo.privacy.guest-consent.subject-hmac-secret=guest-consent-test-subject-secret-0123456789",
      "sairo.privacy.subprocessing-consent.enabled=true"
    })
class GuestConsentIntegrationTest extends VisitIntegrationTestBase {

  @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
  private com.sairo.be.domain.visit.service.CustomerVisitPortalService portal;

  private static final String EMAIL = "guest-consent@example.test";
  private static final String OTHER_EMAIL = "guest-consent-other@example.test";
  private static final String EMAIL_PURPOSE = "CUSTOMER_EMAIL_VERIFICATION";
  private static final String PREFERENCE_PURPOSE = "CUSTOMER_DEFAULT_VISIT_PREFERENCE";
  private static final Pattern CODE = Pattern.compile("([0-9]{6})");

  @BeforeEach
  void publishSubprocessorDocuments() {
    long operatorId =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES ('guest-consent-op', '운영자', 'ACTIVE', true, 'x')"
                + " RETURNING id",
            Long.class);
    for (String docType : List.of("PROCESSING_OUTSOURCING", "SUBPROCESSORS")) {
      jdbcTemplate.update(
          "INSERT INTO policy_document (doc_type, version, status, body, change_summary,"
              + " requires_consent, effective_at, published_at, created_by_operator_id,"
              + " reviewed_by_operator_id, published_by_operator_id) VALUES (?, '2.0',"
              + " 'PUBLISHED', ?, '요약', true, now() - interval '2 hours', now(), ?, ?, ?)",
          docType,
          docType + " 2.0 본문",
          operatorId,
          operatorId,
          operatorId);
    }
  }

  private record Office(
      Cookie staff,
      long officeId,
      long membershipId,
      long customerId,
      long coordinationId,
      String token) {}

  private Office office(String email) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie staff = cookieOf(owner);
    long customerId = createCustomer(staff, "동의 QA", "010-7777-8888", owner.membership().getId());
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", email, customerId);
    return coordinate(staff, owner.office().getId(), owner.membership().getId(), customerId);
  }

  private Office coordinate(Cookie staff, long officeId, long membershipId, long customerId)
      throws Exception {
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(staff, customerId, null, start, start.plusDays(3), newProperty(staff))
            .get("coordinationId")
            .longValue();
    return new Office(
        staff,
        officeId,
        membershipId,
        customerId,
        coordinationId,
        issueToken(staff, coordinationId));
  }

  private static String consents(String token) {
    return "/api/public/customer-visit-links/" + token + "/consents";
  }

  private static String otp(String token) {
    return "/api/public/customer-visit-links/" + token + "/portal/otp";
  }

  private static String recordBody(String purposes) {
    return "{\"noticeVersion\":\""
        + NOTICE_VERSION
        + "\",\"copyVersion\":\""
        + GuestConsentCopy.EMAIL_VERSION
        + "\",\"purposeCodes\":"
        + purposes
        + "}";
  }

  private static String withdrawBody(String purposes) {
    return "{\"purposeCodes\":" + purposes + "}";
  }

  private void record(String token) throws Exception {
    mockMvc
        .perform(jsonPostAs(consents(token), recordBody("[\"" + EMAIL_PURPOSE + "\"]"), null))
        .andExpect(status().isOk());
  }

  private void withdraw(String token, String purpose) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                consents(token) + "/withdrawals", withdrawBody("[\"" + purpose + "\"]"), null))
        .andExpect(status().isOk());
  }

  private void resetRateLimits() {
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
  }

  private long mailsTo(String email) {
    return mailSender.sent().stream().filter(message -> email.equals(message.to())).count();
  }

  private List<Map<String, Object>> events(long officeId, String purpose) {
    return jdbcTemplate.queryForList(
        "SELECT * FROM guest_privacy_consent_event WHERE office_id = ? AND purpose_code = ?"
            + " ORDER BY id",
        officeId,
        purpose);
  }

  @Test
  void 기본_상태는_모든_선택_항목이_미동의이고_문구는_승인_전_후보다() throws Exception {
    Office office = office(EMAIL);

    mockMvc
        .perform(authedGet(consents(office.token()), null))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(jsonPath("$.customerEmailGateEnforced").value(true))
        .andExpect(jsonPath("$.noticeVersion").value(NOTICE_VERSION))
        .andExpect(jsonPath("$.purposes[0].purposeCode").value(EMAIL_PURPOSE))
        .andExpect(jsonPath("$.purposes[0].requirement").value("OPTIONAL"))
        .andExpect(jsonPath("$.purposes[0].state").value("NOT_CONSENTED"))
        .andExpect(jsonPath("$.purposes[0].effective").value(false))
        .andExpect(jsonPath("$.purposes[0].copy.status").value("INTERNAL_CONFIRMED"))
        .andExpect(jsonPath("$.purposes[0].providerScope").value("OFFICE_CUSTOMER_EMAIL_ONLY"))
        .andExpect(jsonPath("$.purposes[1].purposeCode").value(PREFERENCE_PURPOSE))
        .andExpect(jsonPath("$.purposes[1].state").value("NOT_CONSENTED"));
    assertThat(events(office.officeId(), EMAIL_PURPOSE)).isEmpty();
  }

  @Test
  void 새_동의_쓰기만_한도가_있고_철회는_한도_뒤에도_된다() throws Exception {
    Office office = office(EMAIL);
    for (int i = 0; i < 20; i++) {
      record(office.token());
      if (i < 19) {
        withdraw(office.token(), EMAIL_PURPOSE);
      }
    }
    assertThat(events(office.officeId(), EMAIL_PURPOSE)).hasSize(39);

    withdraw(office.token(), EMAIL_PURPOSE);

    List<Map<String, Object>> events = events(office.officeId(), EMAIL_PURPOSE);
    assertThat(events).hasSize(40);
    assertThat(events.get(39).get("event_type")).isEqualTo("WITHDRAWAL");
    mockMvc
        .perform(
            jsonPostAs(consents(office.token()), recordBody("[\"" + EMAIL_PURPOSE + "\"]"), null))
        .andExpect(status().isTooManyRequests());
    assertThat(events(office.officeId(), EMAIL_PURPOSE)).hasSize(40);
  }

  @Test
  void 동의_중복_요청으로_다른_링크에서_받아_둔_인증번호가_폐기되지_않는다() throws Exception {
    Office first = office(EMAIL);
    Office second =
        coordinate(first.staff(), first.officeId(), first.membershipId(), first.customerId());
    record(first.token());
    mockMvc.perform(jsonPostAs(otp(second.token()), "{}", null)).andExpect(status().isOk());
    var matcher = CODE.matcher(mailSender.sent().get(mailSender.sent().size() - 1).body());
    assertThat(matcher.find()).isTrue();

    record(first.token());

    mockMvc
        .perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + second.token() + "/portal/verify",
                "{\"code\":\"" + matcher.group(1) + "\"}",
                null))
        .andExpect(status().isOk());
  }

  @Test
  void 철회_뒤에는_다른_링크에서_받아_둔_인증번호로_세션을_만들_수_없다() throws Exception {
    Office first = office(EMAIL);
    Office second =
        coordinate(first.staff(), first.officeId(), first.membershipId(), first.customerId());
    record(first.token());
    mockMvc.perform(jsonPostAs(otp(second.token()), "{}", null)).andExpect(status().isOk());
    var matcher = CODE.matcher(mailSender.sent().get(mailSender.sent().size() - 1).body());
    assertThat(matcher.find()).isTrue();

    withdraw(first.token(), EMAIL_PURPOSE);

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + second.token() + "/portal/verify",
                "{\"code\":\"" + matcher.group(1) + "\"}",
                null)),
        ErrorCode.TOKEN_INVALID);
    record(first.token());
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + second.token() + "/portal/verify",
                "{\"code\":\"" + matcher.group(1) + "\"}",
                null)),
        ErrorCode.TOKEN_INVALID);
  }

  @Test
  void 동의하면_증거를_추가_전용으로_남기고_토큰과_연락처는_저장하지_않는다() throws Exception {
    Office office = office(EMAIL);

    record(office.token());
    record(office.token());

    List<Map<String, Object>> rows = events(office.officeId(), EMAIL_PURPOSE);
    assertThat(rows).hasSize(1);
    Map<String, Object> row = rows.get(0);
    assertThat(row.get("event_type")).isEqualTo("CONSENT");
    assertThat(row.get("requirement_type")).isEqualTo("OPTIONAL");
    assertThat(row.get("legal_basis")).isEqualTo("CONSENT");
    assertThat(row.get("subject_type")).isEqualTo("CUSTOMER");
    assertThat(row.get("copy_version")).isEqualTo(GuestConsentCopy.EMAIL_VERSION);
    assertThat(row.get("copy_sha256")).isEqualTo(GuestConsentCopy.EMAIL_SHA256);
    assertThat(row.get("notice_version")).isEqualTo(NOTICE_VERSION);
    assertThat(row.get("provider_scope")).isEqualTo("OFFICE_CUSTOMER_EMAIL_ONLY");
    assertThat(row.get("withdrawal_channel")).isNull();
    assertThat((String) row.get("subject_hmac")).matches("[0-9a-f]{64}");
    assertThat(row.toString()).doesNotContain(office.token(), EMAIL, "010-7777-8888");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE guest_privacy_consent_event SET event_type = 'WITHDRAWAL'"))
        .hasMessageContaining("immutable");
    mockMvc
        .perform(authedGet(consents(office.token()), null))
        .andExpect(jsonPath("$.purposes[0].state").value("CONSENTED"))
        .andExpect(jsonPath("$.purposes[0].effective").value(true));
  }

  @Test
  void 안내나_문구_버전이_다르거나_알_수_없는_목적이면_거절하고_기록하지_않는다() throws Exception {
    Office office = office(EMAIL);

    assertError(
        mockMvc.perform(
            jsonPostAs(
                consents(office.token()),
                recordBody("[\"" + EMAIL_PURPOSE + "\"]").replace(NOTICE_VERSION, "0.1"),
                null)),
        ErrorCode.NOTICE_VERSION_CHANGED);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                consents(office.token()),
                recordBody("[\"" + EMAIL_PURPOSE + "\"]")
                    .replace(GuestConsentCopy.EMAIL_VERSION, "OLD"),
                null)),
        ErrorCode.NOTICE_VERSION_CHANGED);
    mockMvc
        .perform(jsonPostAs(consents(office.token()), recordBody("[\"UNKNOWN\"]"), null))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            jsonPostAs(
                consents(office.token()), recordBody("[\"" + PREFERENCE_PURPOSE + "\"]"), null))
        .andExpect(status().isBadRequest());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM guest_privacy_consent_event", Integer.class))
        .isZero();
  }

  @Test
  void 동의가_없거나_철회했으면_인증번호_메일을_보내지_않고_재동의하면_보낸다() throws Exception {
    Office office = office(EMAIL);

    assertError(
        mockMvc.perform(jsonPostAs(otp(office.token()), "{}", null)),
        ErrorCode.GUEST_CONSENT_REQUIRED);
    assertThat(mailsTo(EMAIL)).isZero();

    record(office.token());
    mockMvc.perform(jsonPostAs(otp(office.token()), "{}", null)).andExpect(status().isOk());
    assertThat(mailsTo(EMAIL)).isEqualTo(1);

    withdraw(office.token(), EMAIL_PURPOSE);
    resetRateLimits();
    assertError(
        mockMvc.perform(jsonPostAs(otp(office.token()), "{}", null)),
        ErrorCode.GUEST_CONSENT_REQUIRED);
    assertThat(mailsTo(EMAIL)).isEqualTo(1);

    record(office.token());
    resetRateLimits();
    mockMvc.perform(jsonPostAs(otp(office.token()), "{}", null)).andExpect(status().isOk());
    assertThat(mailsTo(EMAIL)).isEqualTo(2);

    List<Map<String, Object>> rows = events(office.officeId(), EMAIL_PURPOSE);
    assertThat(rows)
        .extracting(row -> row.get("event_type"))
        .containsExactly("CONSENT", "WITHDRAWAL", "CONSENT");
    assertThat(rows.get(1).get("withdrawal_channel")).isEqualTo("LINK_SCREEN");
    assertThat(rows.get(1).get("copy_sha256")).isEqualTo(rows.get(0).get("copy_sha256"));
  }

  @Test
  void 철회하면_대기_중인_인증번호도_쓸_수_없다() throws Exception {
    Office office = office(EMAIL);
    record(office.token());
    mockMvc.perform(jsonPostAs(otp(office.token()), "{}", null)).andExpect(status().isOk());
    var matcher = CODE.matcher(mailSender.sent().get(mailSender.sent().size() - 1).body());
    assertThat(matcher.find()).isTrue();

    withdraw(office.token(), EMAIL_PURPOSE);

    String verify = "/api/public/customer-visit-links/" + office.token() + "/portal/verify";
    String verifyBody = "{\"code\":\"" + matcher.group(1) + "\"}";
    assertError(mockMvc.perform(jsonPostAs(verify, verifyBody, null)), ErrorCode.TOKEN_INVALID);
    record(office.token());
    assertError(mockMvc.perform(jsonPostAs(verify, verifyBody, null)), ErrorCode.TOKEN_INVALID);
  }

  @Test
  void 링크를_다시_발급해도_같은_고객의_동의가_이어지고_폐기된_링크로는_바꿀_수_없다() throws Exception {
    Office office = office(EMAIL);
    record(office.token());

    String reissued =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/visit-coordinations/"
                                + office.coordinationId()
                                + "/customer-link/reissue",
                            "",
                            office.staff()))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("token")
            .asString();

    mockMvc
        .perform(authedGet(consents(reissued), null))
        .andExpect(jsonPath("$.purposes[0].state").value("CONSENTED"));
    mockMvc.perform(authedGet(consents(office.token()), null)).andExpect(status().isNotFound());
    assertError(
        mockMvc.perform(
            jsonPostAs(
                consents(office.token()) + "/withdrawals",
                withdrawBody("[\"" + EMAIL_PURPOSE + "\"]"),
                null)),
        ErrorCode.PUBLIC_LINK_NOT_FOUND);
    withdraw(reissued, EMAIL_PURPOSE);
    assertThat(events(office.officeId(), EMAIL_PURPOSE)).hasSize(2);
  }

  @Test
  void 만료된_링크로도_조회와_철회는_되지만_새_동의는_받지_않는다() throws Exception {
    Office office = office(EMAIL);
    record(office.token());
    jdbcTemplate.update(
        "UPDATE visit_customer_link SET expires_at = now() - interval '1 minute',"
            + " issued_at = now() - interval '2 minutes'");

    mockMvc.perform(authedGet(consents(office.token()), null)).andExpect(status().isOk());
    assertError(
        mockMvc.perform(
            jsonPostAs(consents(office.token()), recordBody("[\"" + EMAIL_PURPOSE + "\"]"), null)),
        ErrorCode.PUBLIC_LINK_EXPIRED);
    withdraw(office.token(), EMAIL_PURPOSE);
    mockMvc
        .perform(authedGet(consents(office.token()), null))
        .andExpect(jsonPath("$.purposes[0].state").value("WITHDRAWN"));
  }

  @Test
  void 다른_고객과_다른_사무소의_동의와_섞이지_않는다() throws Exception {
    Office first = office(EMAIL);
    long otherCustomer =
        createCustomer(first.staff(), "같은 사무소 다른 고객", "010-2222-3333", first.membershipId());
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", OTHER_EMAIL, otherCustomer);
    Office sameOfficeOther =
        coordinate(first.staff(), first.officeId(), first.membershipId(), otherCustomer);
    Office otherOffice = office(OTHER_EMAIL + ".kr");
    record(first.token());

    mockMvc
        .perform(authedGet(consents(sameOfficeOther.token()), null))
        .andExpect(jsonPath("$.purposes[0].state").value("NOT_CONSENTED"));
    mockMvc
        .perform(authedGet(consents(otherOffice.token()), null))
        .andExpect(jsonPath("$.purposes[0].state").value("NOT_CONSENTED"));
    assertError(
        mockMvc.perform(jsonPostAs(otp(sameOfficeOther.token()), "{}", null)),
        ErrorCode.GUEST_CONSENT_REQUIRED);
    assertError(
        mockMvc.perform(jsonPostAs(otp(otherOffice.token()), "{}", null)),
        ErrorCode.GUEST_CONSENT_REQUIRED);

    withdraw(otherOffice.token(), EMAIL_PURPOSE);
    mockMvc
        .perform(authedGet(consents(first.token()), null))
        .andExpect(jsonPath("$.purposes[0].state").value("CONSENTED"));
    resetRateLimits();
    mockMvc
        .perform(
            jsonPostAs(
                otp(first.token()),
                "{\"email\":\"attacker@example.test\",\"to\":\"attacker@example.test\"}",
                null))
        .andExpect(status().isOk());
    assertThat(mailsTo(EMAIL)).isEqualTo(1);
    assertThat(mailsTo("attacker@example.test")).isZero();
    assertThat(mailsTo(OTHER_EMAIL)).isZero();
  }

  @Test
  void 같은_링크를_여러_탭에서_동시에_동의해도_기록은_한_건이다() throws Exception {
    org.mockito.Mockito.doThrow(
            new org.springframework.data.redis.RedisConnectionFailureException(
                "person@example.test secret-token-value"))
        .doCallRealMethod()
        .when(portal)
        .discardPendingCodes(
            org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong());
    Office office = office(EMAIL);
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      List<Callable<Integer>> calls = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        calls.add(
            () ->
                mockMvc
                    .perform(
                        jsonPostAs(
                            consents(office.token()),
                            recordBody("[\"" + EMAIL_PURPOSE + "\"]"),
                            null))
                    .andReturn()
                    .getResponse()
                    .getStatus());
      }
      for (Future<Integer> result : pool.invokeAll(calls)) {
        assertThat(result.get()).isEqualTo(200);
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(events(office.officeId(), EMAIL_PURPOSE)).hasSize(1);
  }

  @Test
  void 동의와_철회가_동시에_들어와도_기록이_번갈아_쌓이고_게이트는_마지막_기록을_따른다() throws Exception {
    Office office = office(EMAIL);
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Callable<Integer>> calls = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        boolean consent = i % 2 == 0;
        calls.add(
            () ->
                mockMvc
                    .perform(
                        consent
                            ? jsonPostAs(
                                consents(office.token()),
                                recordBody("[\"" + EMAIL_PURPOSE + "\"]"),
                                null)
                            : jsonPostAs(
                                consents(office.token()) + "/withdrawals",
                                withdrawBody("[\"" + EMAIL_PURPOSE + "\"]"),
                                null))
                    .andReturn()
                    .getResponse()
                    .getStatus());
      }
      for (Future<Integer> result : pool.invokeAll(calls)) {
        assertThat(result.get()).isEqualTo(200);
      }
    } finally {
      pool.shutdownNow();
    }

    List<Map<String, Object>> rows = events(office.officeId(), EMAIL_PURPOSE);
    assertThat(rows).isNotEmpty();
    assertThat(rows.get(0).get("event_type")).isEqualTo("CONSENT");
    for (int i = 1; i < rows.size(); i++) {
      assertThat(rows.get(i).get("event_type")).isNotEqualTo(rows.get(i - 1).get("event_type"));
    }
    boolean consented = "CONSENT".equals(rows.get(rows.size() - 1).get("event_type"));
    resetRateLimits();
    var result = mockMvc.perform(jsonPostAs(otp(office.token()), "{}", null)).andReturn();
    assertThat(result.getResponse().getStatus()).isEqualTo(consented ? 200 : 403);
    assertThat(mailsTo(EMAIL)).isEqualTo(consented ? 1 : 0);
  }

  private Cookie verifiedSession(Office office) throws Exception {
    mockMvc.perform(jsonPostAs(otp(office.token()), "{}", null)).andExpect(status().isOk());
    var matcher = CODE.matcher(mailSender.sent().get(mailSender.sent().size() - 1).body());
    assertThat(matcher.find()).isTrue();
    return mockMvc
        .perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + office.token() + "/portal/verify",
                "{\"code\":\"" + matcher.group(1) + "\"}",
                null))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getCookie("SAIRO_CUSTOMER_PORTAL");
  }

  @Test
  void 이메일_인증_동의를_철회하면_그_고객의_인증_세션이_바로_무효가_되고_재동의해도_되살아나지_않는다() throws Exception {
    Office office = office(EMAIL);
    record(office.token());
    Cookie session = verifiedSession(office);
    String endpoint = "/api/public/customer-visit-links/portal/preferences";
    mockMvc.perform(authedGet(endpoint, null).cookie(session)).andExpect(status().isOk());

    withdraw(office.token(), EMAIL_PURPOSE);

    assertError(
        mockMvc.perform(authedGet(endpoint, null).cookie(session)),
        ErrorCode.PUBLIC_LINK_NOT_FOUND);
    record(office.token());
    assertError(
        mockMvc.perform(authedGet(endpoint, null).cookie(session)),
        ErrorCode.PUBLIC_LINK_NOT_FOUND);
  }

  @Test
  void 선호_저장은_동의로_철회는_철회로_남기고_링크_화면_철회는_저장된_선호를_지운다() throws Exception {
    Office office = office(EMAIL);
    record(office.token());
    mockMvc.perform(jsonPostAs(otp(office.token()), "{}", null)).andExpect(status().isOk());
    var matcher = CODE.matcher(mailSender.sent().get(mailSender.sent().size() - 1).body());
    assertThat(matcher.find()).isTrue();
    Cookie session =
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/public/customer-visit-links/" + office.token() + "/portal/verify",
                    "{\"code\":\"" + matcher.group(1) + "\"}",
                    null))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getCookie("SAIRO_CUSTOMER_PORTAL");
    String endpoint = "/api/public/customer-visit-links/portal/preferences";
    String preference =
        mockMvc
            .perform(authedGet(endpoint, null).cookie(session))
            .andReturn()
            .getResponse()
            .getContentAsString();
    var binding = Pattern.compile("\"sessionBinding\":\"([a-f0-9]+)\"").matcher(preference);
    assertThat(binding.find()).isTrue();
    String body =
        "{\"expectedVersion\":0,\"preferredWeekdays\":[\"MONDAY\"],"
            + "\"preferredStartTime\":\"10:00:00\",\"preferredEndTime\":\"18:00:00\","
            + "\"acknowledgedNoticeVersion\":\""
            + NOTICE_VERSION
            + "\",\"acknowledgedPreferenceDisclosureVersion\":\"1.0\",\"sessionBinding\":\""
            + binding.group(1)
            + "\"";
    assertError(
        mockMvc.perform(jsonPutAs(endpoint, body + "}", session, null)),
        ErrorCode.NOTICE_VERSION_CHANGED);
    assertThat(events(office.officeId(), PREFERENCE_PURPOSE)).isEmpty();
    body =
        body
            + ",\"acknowledgedConsentCopyVersion\":\""
            + GuestConsentCopy.PREFERENCE_VERSION
            + "\"}";
    mockMvc.perform(jsonPutAs(endpoint, body, session, null)).andExpect(status().isOk());

    List<Map<String, Object>> saved = events(office.officeId(), PREFERENCE_PURPOSE);
    assertThat(saved).hasSize(1);
    assertThat(saved.get(0).get("event_type")).isEqualTo("CONSENT");
    assertThat(saved.get(0).get("provider_scope")).isEqualTo("NONE");
    assertThat(saved.get(0).get("provider_list_version")).isNull();

    withdraw(office.token(), PREFERENCE_PURPOSE);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT active FROM customer_visit_preference WHERE customer_id = ?",
                Boolean.class,
                office.customerId()))
        .isFalse();
    List<Map<String, Object>> after = events(office.officeId(), PREFERENCE_PURPOSE);
    assertThat(after)
        .extracting(row -> row.get("event_type"))
        .containsExactly("CONSENT", "WITHDRAWAL");
    assertThat(after.get(1).get("withdrawal_channel")).isEqualTo("LINK_SCREEN");
    mockMvc
        .perform(authedGet(consents(office.token()), null))
        .andExpect(jsonPath("$.purposes[1].state").value("WITHDRAWN"));
  }

  @Test
  void 동의_기록이_없는_기존_저장_선호도_저장_자료_표시로_알리고_링크_화면에서_철회된다() throws Exception {
    Office office = office(EMAIL);
    jdbcTemplate.update(
        "INSERT INTO customer_visit_preference (office_id, customer_id, preferred_weekdays,"
            + " preferred_start_time, preferred_end_time, active, retention_until, confirmed_at,"
            + " updated_at, version) VALUES (?, ?, 'MONDAY', '10:00', '18:00', true,"
            + " CURRENT_DATE + 30, now(), now(), 1)",
        office.officeId(),
        office.customerId());

    mockMvc
        .perform(authedGet(consents(office.token()), null))
        .andExpect(jsonPath("$.purposes[0].hasStoredData").value(false))
        .andExpect(jsonPath("$.purposes[1].state").value("NOT_CONSENTED"))
        .andExpect(jsonPath("$.purposes[1].hasStoredData").value(true));
    assertThat(events(office.officeId(), PREFERENCE_PURPOSE)).isEmpty();

    withdraw(office.token(), PREFERENCE_PURPOSE);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT active FROM customer_visit_preference WHERE customer_id = ?",
                Boolean.class,
                office.customerId()))
        .isFalse();
    assertThat(events(office.officeId(), PREFERENCE_PURPOSE))
        .extracting(row -> row.get("event_type"))
        .containsExactly("WITHDRAWAL");
    mockMvc
        .perform(authedGet(consents(office.token()), null))
        .andExpect(jsonPath("$.purposes[1].state").value("WITHDRAWN"))
        .andExpect(jsonPath("$.purposes[1].hasStoredData").value(false));
  }

  @Test
  void 세션_선호_조회는_선호_동의_문구와_버전을_함께_내린다() throws Exception {
    Office office = office(EMAIL);
    record(office.token());
    Cookie session = verifiedSession(office);

    mockMvc
        .perform(
            authedGet("/api/public/customer-visit-links/portal/preferences", null).cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.consentCopy.version").value(GuestConsentCopy.PREFERENCE_VERSION))
        .andExpect(jsonPath("$.consentCopy.status").value("INTERNAL_CONFIRMED"))
        .andExpect(jsonPath("$.consentCopy.text").value(GuestConsentCopy.PREFERENCE_TEXT))
        .andExpect(jsonPath("$.consentCopy.sha256").value(GuestConsentCopy.PREFERENCE_SHA256));
  }
}
