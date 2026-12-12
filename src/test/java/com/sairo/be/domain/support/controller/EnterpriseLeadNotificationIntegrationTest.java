package com.sairo.be.domain.support.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.support.service.EnterpriseLeadNotice;
import com.sairo.be.domain.support.service.EnterpriseLeadNotificationService;
import com.sairo.be.domain.support.service.EnterpriseLeadService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.support.DeskIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.support.lead-notify-email=lead-desk@example.invalid",
      "sairo.batch.enabled=false"
    })
class EnterpriseLeadNotificationIntegrationTest extends DeskIntegrationTestBase {
  @MockitoSpyBean private StubMailSender leadMailSender;
  @Autowired private EnterpriseLeadNotificationService notifications;
  @Autowired private EnterpriseLeadService leadService;

  @BeforeEach
  void prepare() {
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
    jdbcTemplate.update("DELETE FROM enterprise_lead_notification");
    leadMailSender.clear();
  }

  @Test
  void 저장된_문의의_접수번호만_메일로_한_번_보낸다() throws Exception {
    long leadId = submit("샘플 부동산");
    assertThat(leadMailSender.sent()).isEmpty();

    notifications.deliverDue();
    notifications.deliverDue();

    assertThat(leadMailSender.sent()).hasSize(1);
    MailMessage notice = leadMailSender.sent().getFirst();
    assertThat(notice.to()).isEqualTo("lead-desk@example.invalid");
    assertThat(notice.subject()).isEqualTo("[사이로] 신규 도입 문의가 접수되었습니다 (접수 번호 " + leadId + ")");
    assertThat(notice.body())
        .isEqualTo("새 도입 문의가 접수되었습니다. 접수 번호 " + leadId + ", 운영 화면에서 확인하세요.")
        .doesNotContain("샘플 부동산", "홍길동", "contact@example.com");
    String trackingKeyHash =
        jdbcTemplate.queryForObject(
            "SELECT tracking_key_hash FROM enterprise_lead WHERE id = ?", String.class, leadId);
    assertThat(notice.idempotencyKey())
        .matches("sairo-enterprise-lead/v1/[0-9a-f]{64}")
        .doesNotContain(trackingKeyHash);
  }

  @Test
  void 발송이_실패해도_접수를_보존하고_같은_알림을_재시도한다() throws Exception {
    long leadId = submit("발송 실패 표본");
    doReturn(true).when(leadMailSender).supportsIdempotency();
    doThrow(new IllegalStateException("mail down"))
        .doCallRealMethod()
        .when(leadMailSender)
        .send(any());

    notifications.deliverDue();
    assertThat(leadMailSender.sent()).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT attempt_count FROM enterprise_lead_notification WHERE lead_id = ?",
                Integer.class,
                leadId))
        .isEqualTo(1);

    jdbcTemplate.update(
        "UPDATE enterprise_lead_notification SET retry_at = now() WHERE lead_id = ?", leadId);
    notifications.deliverDue();
    notifications.deliverDue();
    assertThat(leadMailSender.sent()).hasSize(1);
    var attempts = ArgumentCaptor.forClass(MailMessage.class);
    verify(leadMailSender, times(2)).send(attempts.capture());
    assertThat(attempts.getAllValues())
        .extracting(MailMessage::idempotencyKey)
        .containsOnly(leadMailSender.sent().getFirst().idempotencyKey());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT sent_at IS NOT NULL FROM enterprise_lead_notification WHERE lead_id = ?",
                Boolean.class,
                leadId))
        .isTrue();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM enterprise_lead WHERE id = ?", Long.class, leadId))
        .isEqualTo(1L);
  }

  @Test
  void 멱등_재시도_기간이나_횟수를_초과하면_발송하지_않는다() throws Exception {
    long expired = submit("기한 만료 표본");
    long exhausted = submit("횟수 만료 표본");
    doReturn(true).when(leadMailSender).supportsIdempotency();
    jdbcTemplate.update(
        "UPDATE enterprise_lead_notification SET created_at = now() - INTERVAL '23 hours' WHERE"
            + " lead_id = ?",
        expired);
    jdbcTemplate.update(
        "UPDATE enterprise_lead_notification SET attempt_count = 8 WHERE lead_id = ?", exhausted);

    notifications.deliverDue();

    assertThat(leadMailSender.sent()).isEmpty();
  }

  @Test
  void 같은_문의_요청을_다시_보내도_한_번_접수하고_한_번_알린다() throws Exception {
    String key = UUID.randomUUID().toString();
    String body = leadBody("멱등 검증 부동산");
    var first =
        mockMvc
            .perform(jsonPost("/api/enterprise-leads", body).header(IdempotentRequests.HEADER, key))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    var replay =
        mockMvc
            .perform(jsonPost("/api/enterprise-leads", body).header(IdempotentRequests.HEADER, key))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(replay).isEqualTo(first);
    assertFieldError(
        mockMvc.perform(
            jsonPost("/api/enterprise-leads", leadBody("다른 문의"))
                .header(IdempotentRequests.HEADER, key)),
        IdempotentRequests.HEADER,
        "NOT_ALLOWED");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_lead", Long.class))
        .isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM enterprise_lead_notification", Long.class))
        .isEqualTo(1L);
    notifications.deliverDue();
    notifications.deliverDue();
    assertThat(leadMailSender.sent()).hasSize(1);
  }

  @Test
  void 응답이_유실된_뒤_고지가_바뀌어도_같은_키와_같은_요청은_기존_결과를_돌려준다() throws Exception {
    String key = UUID.randomUUID().toString();
    String oldHash = "0".repeat(64);
    String body =
        leadBody("고지 변경 표본")
            .replace(
                "\"acknowledgedNoticeVersion\":\"" + EnterpriseLeadNotice.VERSION + "\"",
                "\"acknowledgedNoticeVersion\":\"old-version\"")
            .replace(EnterpriseLeadNotice.SHA256, oldHash);
    long leadId = submitWithStoredNotice(body, key, "old-version", oldHash);

    var replay =
        mockMvc
            .perform(jsonPost("/api/enterprise-leads", body).header(IdempotentRequests.HEADER, key))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();

    assertThat(replay).contains("\"leadId\":" + leadId);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_lead", Long.class))
        .isEqualTo(1L);
    assertError(
        mockMvc.perform(
            jsonPost("/api/enterprise-leads", body)
                .header(IdempotentRequests.HEADER, UUID.randomUUID().toString())),
        ErrorCode.NOTICE_VERSION_CHANGED);
    assertFieldError(
        mockMvc.perform(
            jsonPost("/api/enterprise-leads", leadBody("고지 변경 표본"))
                .header(IdempotentRequests.HEADER, key)),
        IdempotentRequests.HEADER,
        "NOT_ALLOWED");
  }

  @Test
  void 응답이_유실된_뒤_접수_창구가_닫혀도_같은_키와_같은_요청은_기존_결과를_돌려준다() throws Exception {
    String key = UUID.randomUUID().toString();
    String body = leadBody("창구 종료 표본");
    var first =
        mockMvc
            .perform(jsonPost("/api/enterprise-leads", body).header(IdempotentRequests.HEADER, key))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    EnterpriseLeadService target = AopTestUtils.getTargetObject(leadService);
    ReflectionTestUtils.setField(target, "intakeEnabled", false);
    try {
      var replay =
          mockMvc
              .perform(
                  jsonPost("/api/enterprise-leads", body).header(IdempotentRequests.HEADER, key))
              .andExpect(status().isCreated())
              .andReturn()
              .getResponse()
              .getContentAsString();
      assertThat(replay).isEqualTo(first);
      assertError(
          mockMvc.perform(
              jsonPost("/api/enterprise-leads", body)
                  .header(IdempotentRequests.HEADER, UUID.randomUUID().toString())),
          ErrorCode.FEATURE_NOT_OPEN);
      assertError(
          mockMvc.perform(jsonPost("/api/enterprise-leads", body)), ErrorCode.FEATURE_NOT_OPEN);
    } finally {
      ReflectionTestUtils.setField(target, "intakeEnabled", true);
    }
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_lead", Long.class))
        .isEqualTo(1L);
  }

  private long submitWithStoredNotice(String body, String key, String version, String hash)
      throws Exception {
    EnterpriseLeadService target = AopTestUtils.getTargetObject(leadService);
    ReflectionTestUtils.setField(target, "intakeEnabled", true);
    String currentBody =
        body.replace(
                "\"acknowledgedNoticeVersion\":\"old-version\"",
                "\"acknowledgedNoticeVersion\":\"" + EnterpriseLeadNotice.VERSION + "\"")
            .replace("0".repeat(64), EnterpriseLeadNotice.SHA256);
    mockMvc
        .perform(
            jsonPost("/api/enterprise-leads", currentBody).header(IdempotentRequests.HEADER, key))
        .andExpect(status().isCreated());
    long leadId = jdbcTemplate.queryForObject("SELECT max(id) FROM enterprise_lead", Long.class);
    jdbcTemplate.update(
        "UPDATE enterprise_lead SET privacy_notice_version = ?, privacy_notice_sha256 = ? WHERE id"
            + " = ?",
        version,
        hash,
        leadId);
    return leadId;
  }

  private static String leadBody(String company) {
    return """
    {"companyName":"%s","contactName":"홍길동","contactEmail":"contact@example.com",
     "contactPhone":"010-0000-0000","branchCount":3,"expectedSeats":12,
     "migrationNeeded":true,"content":"지점 통합 도입 문의",
     "acknowledgedNoticeVersion":"%s","acknowledgedNoticeHash":"%s"}
    """
        .formatted(
            company,
            com.sairo.be.domain.support.service.EnterpriseLeadNotice.VERSION,
            com.sairo.be.domain.support.service.EnterpriseLeadNotice.SHA256);
  }

  private long submit(String company) throws Exception {
    mockMvc
        .perform(jsonPost("/api/enterprise-leads", leadBody(company)))
        .andExpect(status().isCreated());
    return jdbcTemplate.queryForObject("SELECT max(id) FROM enterprise_lead", Long.class);
  }
}
