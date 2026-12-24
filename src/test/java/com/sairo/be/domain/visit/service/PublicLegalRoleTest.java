package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PublicLegalRoleTest {

  @Test
  void 자격번호를_신고하지_않은_직원은_고객에게_소속공인중개사로_표시하지_않는다() {
    assertThat(PublicCustomerLinkQueryService.legalRole("AGENT", false)).isEqualTo("STAFF");
    assertThat(PublicCustomerLinkQueryService.legalRole("AGENT", true))
        .isEqualTo("AFFILIATED_AGENT");
    assertThat(PublicCustomerLinkQueryService.legalRole("OWNER", false))
        .isEqualTo("REPRESENTATIVE_AGENT");
    assertThat(PublicCustomerLinkQueryService.legalRole("DEPUTY", false)).isEqualTo("ASSISTANT");
  }
}
