package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SubprocessingConsentCopyTest {

  @Test
  void 이메일_발송_항목은_수탁자_서비스_처리_위치_국가를_적고_문구와_해시가_고정이다() {
    String label = SubprocessingConsentCopy.label(SubprocessingPurpose.CUSTOMER_EMAIL_VERIFICATION);

    assertThat(SubprocessingConsentCopy.VERSION).isEqualTo("SUBPROC-COPY-C2");
    assertThat(label)
        .contains("Amazon Web Services Korea LLC")
        .contains("Amazon SES")
        .contains("서울 리전")
        .contains("대한민국")
        .endsWith("처리 국가: 대한민국");
    assertThat(
            SubprocessingConsentCopy.labelSha256(SubprocessingPurpose.CUSTOMER_EMAIL_VERIFICATION))
        .isEqualTo("75cd9aba4a5e59f5bc6685930074360116f30e1b3731edc8fc213d475c053364");
    assertThat(SubprocessingConsentCopy.labelSha256(SubprocessingPurpose.SERVICE_INFRA))
        .isEqualTo("4adf6ac1b5a1fb80bd327041c9278bf4125e6741f2e4bf6a2414a2ff7c8dd735");
  }

  @Test
  void 국외_접근에_관한_단정이나_지원_관리_목적_국외_접근_문구를_넣지_않는다() {
    for (SubprocessingPurpose purpose : SubprocessingPurpose.values()) {
      assertThat(SubprocessingConsentCopy.label(purpose))
          .doesNotContain("국외")
          .doesNotContain("접근하지 않");
    }
  }
}
