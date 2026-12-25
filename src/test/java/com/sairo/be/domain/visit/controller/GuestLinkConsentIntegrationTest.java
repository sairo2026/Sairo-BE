package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.GuestLinkConsentCatalog;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ApproverAccountTestBase;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class GuestLinkConsentIntegrationTest extends ApproverAccountTestBase {

  private static final String CUSTOMER_CODE = "GUEST_LINK_CONSENT_CUSTOMER";
  private static final String APPROVER_CODE = "GUEST_LINK_CONSENT_APPROVER";
  private static final String NO_CONSENT = "";
  private static final String DECLINED =
      ",\"privacyConsent\":{\"copyVersion\":\"" + CONSENT_VERSION + "\",\"accepted\":false}";
  private static final String STALE =
      ",\"privacyConsent\":{\"copyVersion\":\"0.9\",\"accepted\":true}";

  private record CustomerLink(
      TestData.Staff owner, Cookie cookie, long coordinationId, String token, LocalDate start) {}

  private CustomerLink customerLink() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "이수요");
    LocalDate start = today().plusDays(10);
    JsonNode created =
        createCoordination(
            cookie,
            customer,
            null,
            start,
            start.plusDays(10),
            newProperty(cookie),
            newProperty(cookie));
    long id = created.get("coordinationId").longValue();
    return new CustomerLink(owner, cookie, id, issueToken(cookie, id), start);
  }

  private static String timeBody(LocalDate day, String consent) {
    return "{\"timeSlots\":[{\"startsAt\":\""
        + day
        + "T10:00:00+09:00\",\"endsAt\":\""
        + day
        + "T12:00:00+09:00\"}],\"acknowledgedNoticeVersion\":\""
        + NOTICE_VERSION
        + "\""
        + consent
        + "}";
  }

  private static String submitUrl(String token) {
    return "/api/public/customer-visit-links/" + token + "/available-times";
  }

  private long consentRows(String termsCode) {
    return count("SELECT count(*) FROM consent_guest_notice_ack WHERE terms_code = ?", termsCode);
  }

  private static String withConsent(String body) {
    return body.substring(0, body.length() - 1) + "," + CONSENT_FIELD + "}";
  }

  private static String withConsent(String body, String consent) {
    return body.substring(0, body.length() - 1) + consent + "}";
  }

  @Test
  void 고객_시간_제출은_동의가_없거나_거부하면_400이고_저장하지_않는다() throws Exception {
    CustomerLink f = customerLink();

    assertFieldError(
        mockMvc.perform(jsonPostAs(submitUrl(f.token()), timeBody(f.start(), NO_CONSENT), null)),
        "privacyConsent",
        "REQUIRED");
    assertFieldError(
        mockMvc.perform(jsonPostAs(submitUrl(f.token()), timeBody(f.start(), DECLINED), null)),
        "privacyConsent.accepted",
        "REQUIRED");

    assertThat(count("SELECT count(*) FROM visit_customer_time_slot")).isZero();
    assertThat(consentRows(CUSTOMER_CODE)).isZero();
  }

  @Test
  void 고객_시간_제출은_구버전_동의_문구면_409이고_저장하지_않는다() throws Exception {
    CustomerLink f = customerLink();

    assertError(
        mockMvc.perform(jsonPostAs(submitUrl(f.token()), timeBody(f.start(), STALE), null)),
        ErrorCode.CONSENT_VERSION_CHANGED);

    assertThat(count("SELECT count(*) FROM visit_customer_time_slot")).isZero();
    assertThat(consentRows(CUSTOMER_CODE)).isZero();
  }

  @Test
  void 고객_시간_제출은_정상_동의면_저장하고_동의_행을_한_건_남긴다() throws Exception {
    CustomerLink f = customerLink();

    mockMvc
        .perform(jsonPostAs(submitUrl(f.token()), timeBody(f.start(), "," + CONSENT_FIELD), null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.responseVersion").value(1));

    assertThat(count("SELECT count(*) FROM visit_customer_time_slot")).isEqualTo(1);
    assertThat(consentRows(CUSTOMER_CODE)).isEqualTo(1);
    Map<String, Object> row =
        jdbcTemplate.queryForMap(
            "SELECT link_kind, action_type, terms_version, office_id, resource_version,"
                + " customer_link_id, approver_property_link_id, approver_profile_id FROM"
                + " consent_guest_notice_ack WHERE terms_code = ?",
            CUSTOMER_CODE);
    assertThat(row.get("link_kind")).isEqualTo("CUSTOMER");
    assertThat(row.get("action_type")).isEqualTo("TIME_SUBMIT");
    assertThat(row.get("terms_version")).isEqualTo(GuestLinkConsentCatalog.VERSION);
    assertThat(((Number) row.get("office_id")).longValue()).isEqualTo(f.owner().office().getId());
    assertThat(((Number) row.get("resource_version")).intValue()).isEqualTo(1);
    assertThat(row.get("customer_link_id")).isNotNull();
    assertThat(row.get("approver_property_link_id")).isNull();
    assertThat(row.get("approver_profile_id")).isNull();
  }

  @Test
  void 고객_시간_제출을_같은_멱등_키로_다시_보내도_동의_행은_늘지_않는다() throws Exception {
    CustomerLink f = customerLink();
    String body = timeBody(f.start(), "," + CONSENT_FIELD);

    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(jsonPostAs(submitUrl(f.token()), body, null).header("Idempotency-Key", "k-1"))
          .andExpect(status().isOk());
    }

    assertThat(count("SELECT count(*) FROM visit_customer_time_slot")).isEqualTo(1);
    assertThat(consentRows(CUSTOMER_CODE)).isEqualTo(1);
  }

  @Test
  void 고객_링크_조회는_동의_문구와_해시와_보관_일수를_내려준다() throws Exception {
    CustomerLink f = customerLink();
    GuestLinkConsentCatalog.Copy copy =
        GuestLinkConsentCatalog.of(GuestLinkConsentCatalog.Purpose.CUSTOMER);

    mockMvc
        .perform(authedGet("/api/public/customer-visit-links/" + f.token(), null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.privacyNotice.consent.purposeCode").value(CUSTOMER_CODE))
        .andExpect(jsonPath("$.privacyNotice.consent.copyVersion").value(CONSENT_VERSION))
        .andExpect(jsonPath("$.privacyNotice.consent.checkText").value(copy.checkText()))
        .andExpect(jsonPath("$.privacyNotice.consent.contentHash").value(copy.contentHash()))
        .andExpect(jsonPath("$.privacyNotice.consent.sourceText").value(copy.sourceText()))
        .andExpect(jsonPath("$.privacyNotice.consent.retentionDays").value(90))
        .andExpect(jsonPath("$.privacyNotice.consent.items[2].code").value("RETENTION"))
        .andExpect(
            jsonPath("$.privacyNotice.consent.items[2].text")
                .value("이 링크의 사용 기한이 끝나거나 링크가 폐기된 날부터 90일이 지나면 삭제합니다."))
        .andExpect(jsonPath("$.privacyNotice.consent.items[3].text").isString());
  }

  @Test
  void 열람_요청은_동의_없이_접수되고_동의_행을_남기지_않는다() throws Exception {
    CustomerLink f = customerLink();
    String body =
        "{\"linkKind\":\"CUSTOMER\",\"token\":\""
            + f.token()
            + "\",\"requestType\":\"ACCESS\",\"requesterRole\":\"SELF\","
            + "\"contactChannel\":\"EMAIL\",\"contact\":\"hong@example.com\","
            + "\"requestNote\":\"제가 입력한 방문 가능 시간을 열람하고 싶습니다\","
            + "\"acknowledgedNoticeVersion\":\""
            + NOTICE_VERSION
            + "\"}";

    mockMvc
        .perform(AuthFlowSupport.jsonPost("/api/public/privacy-intakes", body))
        .andExpect(status().isCreated());

    assertThat(consentRows(CUSTOMER_CODE)).isZero();
    assertThat(consentRows(APPROVER_CODE)).isZero();
  }

  private record ApproverLink(RequestFixture base, String token) {}

  private ApproverLink approverLink() throws Exception {
    RequestFixture f = requestFixture(newStaff(OfficeMembershipRole.OWNER), true, false);
    return new ApproverLink(f, issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()));
  }

  private ResultActions putCondition(String token, String body) throws Exception {
    return mockMvc.perform(jsonPutAs(conditionsUrl(token), body, null, null));
  }

  @Test
  void 승인자_조건_저장은_동의가_없거나_거부하거나_구버전이면_거절하고_저장하지_않는다() throws Exception {
    ApproverLink f = approverLink();

    assertFieldError(
        putCondition(f.token(), conditionJson(false, removing("privacyConsent"))),
        "privacyConsent",
        "REQUIRED");
    assertFieldError(
        putCondition(
            f.token(),
            conditionJson(
                false, Map.of("privacyConsent", "{\"copyVersion\":\"1.0\",\"accepted\":false}"))),
        "privacyConsent.accepted",
        "REQUIRED");
    assertError(
        putCondition(
            f.token(),
            conditionJson(
                false, Map.of("privacyConsent", "{\"copyVersion\":\"0.9\",\"accepted\":true}"))),
        ErrorCode.CONSENT_VERSION_CHANGED);

    assertThat(count("SELECT count(*) FROM visit_approver_condition")).isZero();
    assertThat(consentRows(APPROVER_CODE)).isZero();
  }

  private static Map<String, String> removing(String... keys) {
    Map<String, String> overrides = new java.util.HashMap<>();
    for (String key : keys) {
      overrides.put(key, null);
    }
    return overrides;
  }

  @Test
  void 승인자_조건_저장은_정상_동의면_고지와_동의_행을_각각_한_건씩_남긴다() throws Exception {
    ApproverLink f = approverLink();

    putCondition(f.token(), conditionJson(false)).andExpect(status().isOk());

    assertThat(consentRows(APPROVER_CODE)).isEqualTo(1);
    assertThat(consentRows("GUEST_LINK_NOTICE_APPROVER")).isEqualTo(1);
    Map<String, Object> row =
        jdbcTemplate.queryForMap(
            "SELECT link_kind, action_type, terms_version, office_id, resource_version FROM"
                + " consent_guest_notice_ack WHERE terms_code = ?",
            APPROVER_CODE);
    assertThat(row.get("link_kind")).isEqualTo("APPROVER_PROPERTY");
    assertThat(row.get("action_type")).isEqualTo("CONDITION_SAVE");
    assertThat(row.get("terms_version")).isEqualTo(CONSENT_VERSION);
    assertThat(((Number) row.get("office_id")).longValue())
        .isEqualTo(f.base().owner().office().getId());
    assertThat(((Number) row.get("resource_version")).intValue()).isEqualTo(1);
  }

  @Test
  void 승인자_조건_저장을_같은_멱등_키로_다시_보내도_동의_행은_늘지_않는다() throws Exception {
    ApproverLink f = approverLink();
    String body = conditionJson(false);

    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(
              jsonPutAs(conditionsUrl(f.token()), body, null, null)
                  .header("Idempotency-Key", "k-1"))
          .andExpect(status().isOk());
    }

    assertThat(consentRows(APPROVER_CODE)).isEqualTo(1);
  }

  @Test
  void 영향_미리보기는_동의_없이도_통과하고_기록을_남기지_않는다() throws Exception {
    ApproverLink f = approverLink();
    String body = conditionJson(false, removing("acknowledgedNoticeVersion", "privacyConsent"));

    mockMvc
        .perform(jsonPostAs(conditionsUrl(f.token()) + "/impact-preview", body, null))
        .andExpect(status().isOk());

    assertThat(consentRows(APPROVER_CODE)).isZero();
  }

  @Test
  void 방문_신청_선택은_동의가_없거나_거부하거나_구버전이면_거절하고_선택하지_않는다() throws Exception {
    SelectionFixture s = selectionFixture();
    long version = requestVersion(s.requestId());
    String plain = selectBody(s.requestId());
    String stripped = plain.replace("," + CONSENT_FIELD, "");

    assertFieldError(
        select(s.token(), s.requestId(), version, stripped), "privacyConsent", "REQUIRED");
    assertFieldError(
        select(
            s.token(),
            s.requestId(),
            version,
            withConsent(
                stripped, ",\"privacyConsent\":{\"copyVersion\":\"1.0\",\"accepted\":false}")),
        "privacyConsent.accepted",
        "REQUIRED");
    assertError(
        select(s.token(), s.requestId(), version, withConsent(stripped, STALE)),
        ErrorCode.CONSENT_VERSION_CHANGED);

    assertThat(count("SELECT count(*) FROM visit_request_selection")).isZero();
    assertThat(consentRows(APPROVER_CODE)).isZero();
  }

  @Test
  void 방문_신청_선택은_정상_동의면_선택과_동의_행을_함께_남기고_재시도에는_늘지_않는다() throws Exception {
    SelectionFixture s = selectionFixture();
    long version = requestVersion(s.requestId());

    select(s.token(), s.requestId(), version, selectBody(s.requestId()), "k-1")
        .andExpect(status().isOk());
    select(s.token(), s.requestId(), version, selectBody(s.requestId()), "k-1")
        .andExpect(status().isOk());

    assertThat(count("SELECT count(*) FROM visit_request_selection")).isEqualTo(1);
    assertThat(consentRows(APPROVER_CODE)).isEqualTo(1);
    Map<String, Object> row =
        jdbcTemplate.queryForMap(
            "SELECT link_kind, action_type, office_id FROM consent_guest_notice_ack WHERE"
                + " terms_code = ?",
            APPROVER_CODE);
    assertThat(row.get("link_kind")).isEqualTo("APPROVER_PROPERTY");
    assertThat(row.get("action_type")).isEqualTo("REQUEST_SELECT");
    assertThat(((Number) row.get("office_id")).longValue())
        .isEqualTo(s.base().owner().office().getId());
  }

  @Test
  void 방문_평가_입력은_동의가_없거나_거부하거나_구버전이면_거절하고_저장하지_않는다() throws Exception {
    CompletedVisit v = completedVisit();
    long before = consentRows(APPROVER_CODE);
    String plain = reviewBody("YES", "NO", "SKIP");
    String stripped = plain.replace("," + CONSENT_FIELD, "");

    assertFieldError(
        putReview(v.token(), v.itemId(), stripped, null), "privacyConsent", "REQUIRED");
    assertFieldError(
        putReview(
            v.token(),
            v.itemId(),
            withConsent(
                stripped, ",\"privacyConsent\":{\"copyVersion\":\"1.0\",\"accepted\":false}"),
            null),
        "privacyConsent.accepted",
        "REQUIRED");
    assertError(
        putReview(v.token(), v.itemId(), withConsent(stripped, STALE), null),
        ErrorCode.CONSENT_VERSION_CHANGED);

    assertThat(count("SELECT count(*) FROM visit_review")).isZero();
    assertThat(consentRows(APPROVER_CODE)).isEqualTo(before);
  }

  @Test
  void 방문_평가_입력은_정상_동의면_동의_행을_남기고_철회에는_동의가_필요하지_않다() throws Exception {
    CompletedVisit v = completedVisit();
    long before = consentRows(APPROVER_CODE);

    putReview(v.token(), v.itemId(), reviewBody("YES", "NO", "SKIP"), null)
        .andExpect(status().isCreated());
    assertThat(consentRows(APPROVER_CODE)).isEqualTo(before + 1);
    assertThat(
            count(
                "SELECT count(*) FROM consent_guest_notice_ack WHERE terms_code = ? AND"
                    + " action_type = 'REVIEW_SUBMIT'",
                APPROVER_CODE))
        .isEqualTo(1);

    withdrawReview(v.token(), v.itemId(), 1).andExpect(status().isOk());
    assertThat(consentRows(APPROVER_CODE)).isEqualTo(before + 1);
  }

  @Test
  void 승인자_계정_세션의_조건_저장과_선택은_같은_동의를_요구한다() throws Exception {
    SelectionFixture s = selectionFixture();
    RequestFixture f = s.base();
    Cookie cookie = claim(s.token());
    String conditions = portalApproval(f.approvalId()) + "/conditions";
    String select = portalApproval(f.approvalId()) + "/visit-requests/" + s.requestId() + "/select";

    assertFieldError(
        mockMvc.perform(
            jsonPutAs(conditions, conditionJson(false, removing("privacyConsent")), cookie, null)),
        "privacyConsent",
        "REQUIRED");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(select, selectBody(s.requestId()).replace("," + CONSENT_FIELD, ""), cookie)
                .header("If-Match", String.valueOf(requestVersion(s.requestId())))),
        "privacyConsent",
        "REQUIRED");
    assertThat(consentRows(APPROVER_CODE)).isZero();

    mockMvc
        .perform(jsonPutAs(conditions, conditionJson(false), cookie, null))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            jsonPostAs(select, selectBody(s.requestId()), cookie)
                .header("If-Match", String.valueOf(requestVersion(s.requestId()))))
        .andExpect(status().isOk());

    assertThat(
            count(
                "SELECT count(*) FROM consent_guest_notice_ack WHERE terms_code = ? AND"
                    + " link_kind = 'APPROVER_PORTAL' AND approver_profile_id = ?",
                APPROVER_CODE,
                profileId()))
        .isEqualTo(2);
  }

  @Test
  void 일괄_조건_적용은_동의가_없으면_거절하고_적용한_출입승인마다_동의_행을_남긴다() throws Exception {
    SelectionFixture s = selectionFixture();
    RequestFixture f = s.base();
    Cookie cookie = claim(s.token());
    Map<String, String> overrides =
        removing("impactAcknowledged", "acknowledgedNoticeVersion", "privacyConsent");
    String body =
        "{\"approvalIds\":["
            + f.approvalId()
            + "],\"condition\":"
            + conditionJson(false, overrides)
            + ",\"acknowledgedNoticeVersion\":\""
            + NOTICE_VERSION
            + "\"";

    assertFieldError(
        mockMvc.perform(jsonPostAs(PORTAL + "/condition-bulk", body + "}", cookie)),
        "privacyConsent",
        "REQUIRED");
    assertError(
        mockMvc.perform(jsonPostAs(PORTAL + "/condition-bulk", body + STALE + "}", cookie)),
        ErrorCode.CONSENT_VERSION_CHANGED);
    assertThat(consentRows(APPROVER_CODE)).isZero();

    mockMvc
        .perform(jsonPostAs(PORTAL + "/condition-bulk", body + "," + CONSENT_FIELD + "}", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.appliedCount").value(1));

    assertThat(consentRows(APPROVER_CODE)).isEqualTo(1);
  }
}
