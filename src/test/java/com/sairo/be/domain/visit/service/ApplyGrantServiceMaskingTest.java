package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ApplyGrantServiceMaskingTest {

  @Test
  void 실제_탈퇴_표기는_그대로_둔다() {
    assertThat(ApplyGrantService.maskedMemberName("탈퇴한 구성원")).isEqualTo("탈퇴한 구성원");
    assertThat(ApplyGrantService.maskedMemberName("탈퇴한 구성원 1")).isEqualTo("탈퇴한 구성원 1");
    assertThat(ApplyGrantService.maskedMemberName("탈퇴한 구성원 12")).isEqualTo("탈퇴한 구성원 12");
  }

  @Test
  void 탈퇴_접두사로_시작하는_다른_이름은_가린다() {
    assertThat(ApplyGrantService.maskedMemberName("탈퇴한 구성원 김민수")).isEqualTo("탈**********");
    assertThat(ApplyGrantService.maskedMemberName("탈퇴한 구성원 1a")).isEqualTo("탈*********");
    assertThat(ApplyGrantService.maskedMemberName("탈퇴한 구성원 ")).isEqualTo("탈*******");
    assertThat(ApplyGrantService.maskedMemberName("탈퇴한 구성원김")).isEqualTo("탈*******");
  }

  @Test
  void 일반_이름은_첫_글자만_남긴다() {
    assertThat(ApplyGrantService.maskedMemberName("홍길동")).isEqualTo("홍**");
    assertThat(ApplyGrantService.maskedMemberName("")).isEmpty();
  }
}
