package com.sairo.be.support;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.task.site-visit-kind-enabled=false")
class ExistingAnswersClosedIntegrationTest extends ExistingAnswersTestBase {

  @Test
  void 임장을_꺼도_지금_있는_조회의_응답은_운영과_같다() throws Exception {
    assertExistingAnswers();
  }
}
