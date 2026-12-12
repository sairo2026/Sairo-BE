package com.sairo.be.domain.support.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class EnterpriseLeadNoticeTest {

  @Test
  void 접수_고지는_키_버전_본문_해시가_고정이다() {
    assertThat(EnterpriseLeadNotice.CODE).isEqualTo("ENTERPRISE_LEAD_NOTICE");
    assertThat(EnterpriseLeadNotice.VERSION).isEqualTo("1");
    assertThat(EnterpriseLeadNotice.STATUS).isEqualTo("INTERNAL_CONFIRMED");
    assertThat(EnterpriseLeadNotice.TEXT)
        .startsWith("도입 상담과 견적 안내를 위해")
        .endsWith("개인정보처리방침에서 확인할 수 있습니다.")
        .doesNotContain("\n");
    assertThat(EnterpriseLeadNotice.SHA256)
        .isEqualTo("98576b9abe8e49d713bda85efb6cfe212db6f0a2cbc637b45ed622cc53bfdec0");
  }
}
