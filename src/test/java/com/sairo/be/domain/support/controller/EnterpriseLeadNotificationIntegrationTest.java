package com.sairo.be.domain.support.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.support.DeskIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
@TestPropertySource(properties = "sairo.support.lead-notify-email=lead-desk@example.invalid")
class EnterpriseLeadNotificationIntegrationTest extends DeskIntegrationTestBase {

  @MockitoSpyBean private StubMailSender leadMailSender;

  private static String body(String companyName) {
    return "{\"companyName\":\""
        + companyName
        + "\",\"contactName\":\"홍길동\",\"contactEmail\":\"contact@example.com\","
        + "\"contactPhone\":\"010-0000-0000\",\"branchCount\":3,\"expectedSeats\":12,"
        + "\"migrationNeeded\":true,\"content\":\"지점 3곳 통합 도입을 검토 중입니다.\","
        + "\"privacyNoticeAcknowledged\":true}";
  }

  @Test
  void 도입_문의를_접수하면_지정한_주소로_요약_알림_메일이_간다() throws Exception {
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
    leadMailSender.clear();

    mockMvc
        .perform(jsonPost("/api/enterprise-leads", body("(주)샘플부동산")))
        .andExpect(status().isCreated());

    var notices =
        leadMailSender.sent().stream()
            .filter(message -> message.subject().startsWith("[사이로 도입 문의]"))
            .toList();
    assertThat(notices).hasSize(1);
    MailMessage notice = notices.get(0);
    assertThat(notice.to()).isEqualTo("lead-desk@example.invalid");
    assertThat(notice.subject()).isEqualTo("[사이로 도입 문의] (주)샘플부동산");
    assertThat(notice.body()).contains("회사명: (주)샘플부동산", "담당자: 홍길동", "예상 사용 인원: 12", "기존 자료 이전: 필요");
  }

  @Test
  void 메일_발송이_실패해도_접수는_성공하고_문의는_저장된다() throws Exception {
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
    Long before = jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_lead", Long.class);
    doThrow(new IllegalStateException("mail down")).when(leadMailSender).send(any());

    mockMvc
        .perform(jsonPost("/api/enterprise-leads", body("메일장애부동산")))
        .andExpect(status().isCreated());

    Long after = jdbcTemplate.queryForObject("SELECT count(*) FROM enterprise_lead", Long.class);
    assertThat(after).isEqualTo(before + 1);
  }
}
