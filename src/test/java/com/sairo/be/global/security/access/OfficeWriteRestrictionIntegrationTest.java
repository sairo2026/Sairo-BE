package com.sairo.be.global.security.access;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@IntegrationTest
class OfficeWriteRestrictionIntegrationTest extends VisitOutcomeTestBase {

  /**
   * 업무 데이터를 쓰는 컨트롤러는 가드 대상이어야 한다. 아래 컨트롤러는 계정·결제·알림·문의·내보내기처럼 제한 중에도 써야 하거나, 사무소 구성원이 아닌 주체가 호출하거나,
   * 서비스 계층에서 따로 판정하는 예외다. 운영자 콘솔(Ops로 시작하는 컨트롤러와 ops 패키지)은 전부 예외다. 새 컨트롤러는 어느 쪽인지 여기에서 정해야 이 시험이
   * 통과한다.
   */
  private static final Set<String> EXEMPT_CONTROLLERS =
      Set.of(
          "AccountDeviceController",
          "AccountNotificationController",
          "AccountSettingsController",
          "AppSessionController",
          "ApplyGrantController",
          "ApproverAccountController",
          "ApproverPortalApprovalController",
          "ApproverPortalPrivacyIntakeController",
          "ArchiveGrantController",
          "AuthSessionController",
          "BillingController",
          "EnterpriseLeadController",
          "ExportController",
          "GrantAuthController",
          "ImportSupportRequestController",
          "KakaoWebhookController",
          "LegalNoticeController",
          "LoginMethodController",
          "MembershipController",
          "NotificationController",
          "OfficeCloseController",
          "OfficeController",
          "OfficeMemberController",
          "OfficeRegistrationController",
          "PasswordStepUpController",
          "PrivacyRequestController",
          "PublicApproverConditionController",
          "PublicApproverRequestController",
          "PublicApproverReviewController",
          "PublicApproverScheduleController",
          "PublicCustomerVisitLinkController",
          "PublicGuestConsentController",
          "CustomerVisitPortalController",
          "CustomerVisitPortalIndexController",
          "PublicPrivacyIntakeController",
          "PushPreferenceController",
          "ReturnGrantController",
          "ReturnGrantVisitController",
          "SupportInquiryController",
          "TermsController",
          "VisitAssistantNoticeController",
          "VisitRequestNoticeController");

  private static final Set<String> MEMBERSHIP_QUERY_POSTS =
      Set.of(
          "POST /api/addresses/buildings/register",
          "POST /api/addresses/buildings/search",
          "POST /api/addresses/buildings/unit-area",
          "POST /api/addresses/buildings/units",
          "POST /api/addresses/search",
          "POST /api/field-search",
          "POST /api/property-buildings/slice",
          "POST /api/property-buildings/units",
          "POST /api/properties/duplicate-check",
          "POST /api/properties/search",
          "POST /api/properties/slice",
          "POST /api/properties/count",
          "POST /api/properties/count-jobs",
          "POST /api/customers/count-jobs",
          "POST /api/customers/duplicate-candidates",
          "POST /api/customers/search",
          "POST /api/customers/slice",
          "POST /api/customers/count",
          "POST /api/customers/filter",
          "POST /api/tasks/slice",
          "POST /api/contracts/search",
          "POST /api/bulk-jobs/preview");

  // 승인된 구성원이 가드 밖에서 호출하는 기존 변경 경로를 명시한다.
  private static final Set<String> MEMBERSHIP_WRITE_EXEMPTIONS =
      Set.of(
          "DELETE /api/customers/count-jobs/{jobId}",
          "POST /api/bulk-jobs/{jobId}/cancel",
          "POST /api/import-batches/{batchId}/stop",
          "POST /api/import-sessions/{sessionId}/stop",
          "DELETE /api/devices/{deviceId}",
          "DELETE /api/properties/count-jobs/{jobId}",
          "DELETE /api/memberships/{membershipId}",
          "DELETE /api/subscriptions/billing-key",
          "PATCH /api/memberships/{membershipId}/role",
          "PATCH /api/offices/current",
          "PATCH /api/offices/current/employment-roster/{rosterId}",
          "POST /api/devices",
          "POST /api/devices/unregister",
          "POST /api/exports",
          "POST /api/exports/{exportId}/cancel",
          "POST /api/exports/{exportId}/retry",
          "PUT /api/exports/schedule",
          "POST /api/import-support-requests",
          "POST /api/import-support-requests/{requestId}/accept-quote",
          "POST /api/import-support-requests/{requestId}/approve",
          "POST /api/import-support-requests/{requestId}/cancel",
          "POST /api/import-support-requests/{requestId}/payment/confirm",
          "POST /api/import-support-requests/{requestId}/request-changes",
          "POST /api/memberships/me/leave",
          "POST /api/memberships/{membershipId}/approve",
          "POST /api/memberships/{membershipId}/invitation/cancel",
          "POST /api/memberships/{membershipId}/invitation/resend",
          "POST /api/memberships/{membershipId}/reinstate",
          "POST /api/memberships/{membershipId}/reject",
          "POST /api/memberships/{membershipId}/suspend",
          "POST /api/notifications/read-all",
          "POST /api/notifications/{notificationId}/read",
          "POST /api/office-change-requests",
          "POST /api/billing/promotion-periods/redeem",
          "POST /api/offices/current/close",
          "POST /api/offices/current/employment-roster",
          "POST /api/offices/current/memberships/invite",
          "POST /api/offices/current/owner-transfer",
          "POST /api/offices/current/subprocessing-consent",
          "POST /api/offices/current/subprocessing-consent/withdrawals",
          "POST /api/owner-transfers/{transferId}/accept",
          "POST /api/owner-transfers/{transferId}/reject",
          "POST /api/owner-transfers/{transferId}/withdraw",
          "POST /api/refund-requests",
          "POST /api/subscriptions/billing-key",
          "POST /api/subscriptions/billing-key/session",
          "POST /api/subscriptions/cancel",
          "POST /api/subscriptions/cancel/withdraw",
          "POST /api/subscriptions/first-payment",
          "POST /api/subscriptions/flat-rate-contract",
          "POST /api/subscriptions/flat-rate-paid-conversion",
          "POST /api/subscriptions/flat-rate-quotes",
          "POST /api/subscriptions/flat-rate-quotes/{quoteId}/accept",
          "POST /api/subscriptions/launch-paid-promotion/contract",
          "POST /api/subscriptions/launch-paid-promotion/consent",
          "POST /api/subscriptions/launch-paid-promotion/withdraw",
          "POST /api/subscriptions/launch-promotion/apply",
          "POST /api/subscriptions/price-change-notices/{noticeId}/decline",
          "POST /api/subscriptions/purchase-consent",
          "POST /api/subscriptions/retry-payment",
          "POST /api/subscriptions/retry-payment/confirmed",
          "POST /api/subscriptions/start-customer-agreement/acknowledge",
          "POST /api/visit-assistant-notices/{noticeId}/confirm",
          "POST /api/visit-request-notices/read-all",
          "POST /api/visit-request-notices/{noticeId}/read",
          "PUT /api/billing/tax-recipient",
          "PUT /api/offices/{officeId}/memberships/{membershipId}/legal-identity",
          "PUT /api/offices/current/export-policy");

  private static final Map<String, String> PREVIOUSLY_UNGUARDED =
      Map.of(
          "/api/owner-occupants/1", "{}",
          "/api/customer-property-interests/1", "{}",
          "/api/demand-conditions/1", "{}",
          "/api/customer-consultations/1", "{}");

  @Autowired
  @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping handlerMapping;

  private static String taskBody(long assignee) {
    return "{\"title\":\"제한 시험\",\"assigneeMembershipId\":"
        + assignee
        + ",\"dueDate\":\""
        + java.time.LocalDate.now()
        + "\"}";
  }

  private void setSubscription(long officeId, String status) {
    jdbcTemplate.update("DELETE FROM subscription WHERE office_id = ?", officeId);
    if ("TRIAL".equals(status)) {
      long event =
          new BillingFixtures(jdbcTemplate)
              .trialEvent(
                  "GENERAL",
                  "DURATION",
                  Instant.now().minus(5, ChronoUnit.DAYS),
                  Instant.now().plus(30, ChronoUnit.DAYS),
                  null,
                  "ACTIVE");
      jdbcTemplate.update(
          "INSERT INTO subscription (office_id, plan, status, trial_event_id, trial_started_at,"
              + " trial_ends_at) VALUES (?, 'SOLO', 'TRIAL', ?, now(), now() + interval '60 days')",
          officeId,
          event);
      return;
    }
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, ended_at)"
            + " VALUES (?, 'SOLO', ?, CASE WHEN ? = 'ENDED' THEN now() END)",
        officeId,
        status,
        status);
  }

  @Test
  void 읽기_전용_사무소는_업무_쓰기를_서버가_거부하고_읽기와_알림은_허용한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    String body = taskBody(owner.membership().getId());

    for (String restricted : new String[] {"PAST_DUE_RESTRICTED", "SUSPENDED", "ENDED"}) {
      setSubscription(officeId, restricted);
      assertError(
          mockMvc.perform(jsonPostAs("/api/tasks", body, cookie)),
          ErrorCode.OFFICE_WRITE_RESTRICTED);
      assertError(
          mockMvc.perform(jsonPostAs("/api/customers", "{}", cookie)),
          ErrorCode.OFFICE_WRITE_RESTRICTED);
      assertError(
          mockMvc.perform(jsonPostAs("/api/work/reassign", "{}", cookie)),
          ErrorCode.OFFICE_WRITE_RESTRICTED);
      assertError(
          mockMvc.perform(
              jsonPostAs("/api/offices/current/memberships/1/work-handover", "{}", cookie)),
          ErrorCode.OFFICE_WRITE_RESTRICTED);
      mockMvc.perform(authedGet("/api/tasks", cookie)).andExpect(status().isOk());
      mockMvc
          .perform(jsonPostAs("/api/notifications/read-all", "", cookie))
          .andExpect(status().isNoContent());
    }
  }

  @Test
  void 반환_기간이_끝나면_업무_조회와_내보내기를_차단하고_계정과_결제_조회는_유지한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    String export = "{\"scope\":\"TABLES\",\"tables\":[\"CUSTOMER\"]}";
    setSubscription(officeId, "PAST_DUE_RESTRICTED");
    mockMvc.perform(jsonPostAs("/api/exports", export, cookie)).andExpect(status().isCreated());

    setSubscription(officeId, "ENDED");
    jdbcTemplate.update(
        "UPDATE subscription SET ended_at = now() - interval '29 days' WHERE office_id = ?",
        officeId);

    mockMvc.perform(authedGet("/api/tasks", cookie)).andExpect(status().isOk());
    mockMvc.perform(jsonPostAs("/api/exports", export, cookie)).andExpect(status().isCreated());

    jdbcTemplate.update(
        "UPDATE subscription SET ended_at = now() - interval '31 days' WHERE office_id = ?",
        officeId);
    assertError(mockMvc.perform(authedGet("/api/tasks", cookie)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet("/api/exports", cookie)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(jsonPostAs("/api/exports", export, cookie)), ErrorCode.FORBIDDEN);
    mockMvc.perform(authedGet("/api/subscriptions/current", cookie)).andExpect(status().isOk());
    mockMvc.perform(authedGet("/api/me", cookie)).andExpect(status().isOk());
  }

  @Test
  void 제한이_풀리면_같은_세션으로_다시_쓸_수_있다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    String body = taskBody(owner.membership().getId());

    setSubscription(officeId, "PAST_DUE_RESTRICTED");
    assertError(
        mockMvc.perform(jsonPostAs("/api/tasks", body, cookie)), ErrorCode.OFFICE_WRITE_RESTRICTED);

    setSubscription(officeId, "ACTIVE");
    mockMvc
        .perform(jsonPostAs("/api/tasks", body, cookie))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.taskId").isNumber());
  }

  @Test
  void 상태별로_쓰기는_허용_상태만_성공하고_복구_경로는_제한_상태에서도_성공한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    String body = taskBody(owner.membership().getId());

    for (String writable : new String[] {"ACTIVE", "PAST_DUE_GRACE"}) {
      setSubscription(officeId, writable);
      mockMvc.perform(jsonPostAs("/api/tasks", body, cookie)).andExpect(status().isCreated());
    }
    for (String restricted :
        new String[] {"PRE_PAYMENT", "PAST_DUE_RESTRICTED", "SUSPENDED", "ENDED"}) {
      setSubscription(officeId, restricted);
      assertError(
          mockMvc.perform(jsonPostAs("/api/tasks", body, cookie)),
          ErrorCode.OFFICE_WRITE_RESTRICTED);
      mockMvc.perform(authedGet("/api/subscriptions/current", cookie)).andExpect(status().isOk());
      mockMvc
          .perform(jsonPostAs("/api/notifications/read-all", "", cookie))
          .andExpect(status().isNoContent());
    }
  }

  @Test
  void 고객_관계와_상담_정정_경로도_제한_상태에서_거부한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();

    for (String restricted :
        new String[] {"PRE_PAYMENT", "PAST_DUE_RESTRICTED", "SUSPENDED", "ENDED"}) {
      setSubscription(officeId, restricted);
      for (Map.Entry<String, String> sample : PREVIOUSLY_UNGUARDED.entrySet()) {
        assertError(
            mockMvc.perform(jsonPatchAs(sample.getKey(), sample.getValue(), cookie, 1)),
            ErrorCode.OFFICE_WRITE_RESTRICTED);
      }
    }
  }

  @Test
  void 고객_관계와_상담_정정_경로는_허용_상태에서_제한_오류로_막히지_않는다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();

    for (String writable : new String[] {"TRIAL", "ACTIVE", "PAST_DUE_GRACE"}) {
      setSubscription(officeId, writable);
      for (Map.Entry<String, String> sample : PREVIOUSLY_UNGUARDED.entrySet()) {
        mockMvc
            .perform(jsonPatchAs(sample.getKey(), sample.getValue(), cookie, 1))
            .andExpect(
                result ->
                    assertThat(result.getResponse().getContentAsString())
                        .doesNotContain(ErrorCode.OFFICE_WRITE_RESTRICTED.name()));
      }
    }
  }

  @Test
  void 쓰기가_막힌_사무소에서도_내_기기와_수신_설정은_바꿀_수_있다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    setSubscription(owner.office().getId(), "SUSPENDED");
    String token = "synthetic-device-token-".repeat(3);
    long device =
        jdbcTemplate.queryForObject(
            "INSERT INTO mobile_device (user_id, platform, token_hash, token_cipher, app_build)"
                + " VALUES (?, 'ANDROID', ?, 'cipher', 1) RETURNING id",
            Long.class,
            owner.user().getId(),
            "0".repeat(64));

    mockMvc
        .perform(deleteAs("/api/me/devices/" + device, cookie))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(jsonPostAs("/api/me/devices/unregister", "{\"token\":\"" + token + "\"}", cookie))
        .andExpect(status().isNoContent());
    for (MockHttpServletRequestBuilder request :
        List.of(
            jsonPostAs(
                "/api/me/devices",
                "{\"platform\":\"ANDROID\",\"tokenKind\":\"FID\",\"token\":\""
                    + token
                    + "\",\"appBuild\":7}",
                cookie),
            put("/api/me/push-preferences")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"categories\":{\"VISIT\":false}}")
                .cookie(cookie))) {
      assertThat(mockMvc.perform(request).andReturn().getResponse().getContentAsString())
          .doesNotContain(ErrorCode.OFFICE_WRITE_RESTRICTED.name());
    }
  }

  @Test
  void 변경성_엔드포인트는_모두_가드_대상이거나_예외_컨트롤러로_분류되어야_한다() {
    Set<RequestMethod> mutating =
        Set.of(RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE);
    List<String> unclassified = new ArrayList<>();
    Set<String> guardedControllers = new TreeSet<>();
    Set<String> membershipExemptions = new TreeSet<>();
    Set<String> membershipQueryPosts = new TreeSet<>();
    for (Map.Entry<RequestMappingInfo, HandlerMethod> entry :
        handlerMapping.getHandlerMethods().entrySet()) {
      Class<?> controller = entry.getValue().getBeanType();
      String name = controller.getSimpleName();
      if (!controller.getPackageName().startsWith("com.sairo.be.domain")
          || entry.getKey().getPathPatternsCondition() == null) {
        continue;
      }
      var access = AccessInterceptor.findAnnotation(entry.getValue());
      boolean requiresMembership = access != null && access.value().requiresApprovedMembership();
      boolean exempt =
          EXEMPT_CONTROLLERS.contains(name)
              || name.startsWith("Ops")
              || controller.getPackageName().contains(".domain.ops.");
      for (RequestMethod method : entry.getKey().getMethodsCondition().getMethods()) {
        if (!mutating.contains(method)) {
          continue;
        }
        for (String pattern : entry.getKey().getPathPatternsCondition().getPatternValues()) {
          String sample = pattern.replaceAll("\\{[^}]*}", "1");
          String route = method + " " + pattern;
          if (OfficeWriteRestrictionInterceptor.isRestrictedPath(method.name(), sample)) {
            guardedControllers.add(name);
          } else if (requiresMembership && MEMBERSHIP_QUERY_POSTS.contains(route)) {
            membershipQueryPosts.add(route);
          } else if (requiresMembership) {
            membershipExemptions.add(route);
          } else if (!exempt) {
            unclassified.add(route + " [" + name + "]");
          }
        }
      }
    }
    assertThat(unclassified).as("가드 대상에도 예외에도 없는 변경성 엔드포인트").isEmpty();
    assertThat(membershipExemptions)
        .as("가입 승인된 구성원이 쓰기 가드 밖에서 변경할 수 있는 경로")
        .containsExactlyInAnyOrderElementsOf(MEMBERSHIP_WRITE_EXEMPTIONS);
    assertThat(membershipQueryPosts).containsExactlyInAnyOrderElementsOf(MEMBERSHIP_QUERY_POSTS);
    assertThat(guardedControllers)
        .contains("CustomerRelationController", "CustomerConsultationController");
  }

  @Test
  void 제한된_경로만_검사한다() {
    assertThat(
            OfficeWriteRestrictionInterceptor.isRestrictedPath("PUT", "/api/import-permissions/3"))
        .isTrue();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("POST", "/api/tasks")).isTrue();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("PATCH", "/api/properties/3"))
        .isTrue();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("GET", "/api/tasks")).isFalse();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("POST", "/api/addresses/search"))
        .isFalse();
    assertThat(
            OfficeWriteRestrictionInterceptor.isRestrictedPath(
                "POST", "/api/addresses/buildings/unit-area"))
        .isFalse();
    assertThat(
            OfficeWriteRestrictionInterceptor.isRestrictedPath(
                "POST", "/api/properties/duplicate-check"))
        .isFalse();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("POST", "/api/customers/search"))
        .isFalse();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("POST", "/api/customers/slice"))
        .isFalse();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("POST", "/api/customers/count"))
        .isFalse();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("POST", "/api/contracts/search"))
        .isFalse();
    assertThat(
            OfficeWriteRestrictionInterceptor.isRestrictedPath("DELETE", "/api/customers/search"))
        .isTrue();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("POST", "/api/exports"))
        .isFalse();
    assertThat(OfficeWriteRestrictionInterceptor.isRestrictedPath("POST", "/api/support-inquiries"))
        .isFalse();
    assertThat(
            OfficeWriteRestrictionInterceptor.isRestrictedPath(
                "POST", "/api/offices/current/subscription/cancel"))
        .isFalse();
  }
}
