package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class NotificationPublisherEmailContentTest {

  @Test
  void 메일_제목은_한_줄로_합치고_길이를_제한한다() {
    assertThat(NotificationPublisherService.emailSubject("[사이로]\n  결제  안내\r\n"))
        .isEqualTo("[사이로] 결제 안내");
    assertThat(NotificationPublisherService.emailSubject("가".repeat(500))).hasSize(200);
    assertThat(NotificationPublisherService.emailSubject("  ")).isNull();
    assertThat(NotificationPublisherService.emailSubject(null)).isNull();
  }

  @Test
  void 메일_본문은_알림_문구의_500자_제한과_무관하게_보존한다() {
    assertThat(NotificationPublisherService.emailBody("가".repeat(1800))).hasSize(1800);
    assertThat(NotificationPublisherService.emailBody(" 본문\n줄 ")).isEqualTo("본문\n줄");
    assertThat(NotificationPublisherService.emailBody("")).isNull();
    assertThat(NotificationPublisherService.emailBody("가".repeat(9000))).hasSize(8000);
  }
}
