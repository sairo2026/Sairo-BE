package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SubprocessingConsentCopyTest {

  @Test
  void 이메일_발송_항목은_수탁자_서비스_처리_위치_국가를_적고_문구와_해시가_고정이다() {
    String label = SubprocessingConsentCopy.label(SubprocessingPurpose.CUSTOMER_EMAIL_VERIFICATION);

    assertThat(SubprocessingConsentCopy.VERSION).isEqualTo("SUBPROC-COPY-C3");
    assertThat(label)
        .contains("Amazon Web Services Korea LLC")
        .contains("Amazon SES")
        .contains("서울 리전")
        .contains("대한민국")
        .endsWith("처리 국가: 대한민국");
    assertThat(
            SubprocessingConsentCopy.labelSha256(SubprocessingPurpose.CUSTOMER_EMAIL_VERIFICATION))
        .isEqualTo("4362af0e6271a093eaf56a181d61820f4df93fab10f4cd7da851087493f8007a");
    assertThat(SubprocessingConsentCopy.labelSha256(SubprocessingPurpose.SERVICE_INFRA))
        .isEqualTo("44b27cf62470d166e253705f6c1b3ad8b409a23f522d7c2a73caef4d2b34e2e1");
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
