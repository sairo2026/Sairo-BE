package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CustomerVisitPortalMailTest {

  @Test
  void 인증_메일은_한국어이고_사무소명과_무시_안내만_담는다() {
    String body = CustomerVisitPortalService.visitCodeBody("샘플 사무소", "123456");

    assertThat(CustomerVisitPortalService.VISIT_CODE_SUBJECT).isEqualTo("[사이로] 방문 일정 확인 인증번호");
    assertThat(body)
        .contains("샘플 사무소")
        .contains("123456")
        .contains("5분 동안만")
        .contains("본인이 요청하지 않았다면 이 메일을 무시하고 샘플 사무소에 알려 주세요.")
        .doesNotContain("SAIRO");
  }
}
