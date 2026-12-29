package com.sairo.be.support;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.customer.inquiry-enabled=false",
      "sairo.quick-record.enabled=false",
      "sairo.quick-record.unclassified-property-enabled=false",
      "sairo.record-scope.settings-enabled=false",
      "sairo.task.create-retry-enabled=false",
      "sairo.task.site-visit-kind-enabled=false",
      "sairo.work.handoff-enabled=false"
    })
class ExistingAnswersClosedIntegrationTest extends ExistingAnswersTestBase {

  @Test
  void 새_기능을_모두_꺼도_지금_있는_조회의_응답은_운영과_같다() throws Exception {
    assertExistingAnswers();
  }
}
