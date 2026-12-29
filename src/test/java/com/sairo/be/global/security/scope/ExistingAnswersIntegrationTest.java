package com.sairo.be.global.security.scope;

import com.sairo.be.support.ExistingAnswersTestBase;
import com.sairo.be.support.IntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ExistingAnswersIntegrationTest extends ExistingAnswersTestBase {

  @Test
  void 지금_있는_조회의_응답은_운영_54f12afb와_같고_항목만_더해진다() throws Exception {
    Files.createDirectories(Path.of("build"));
    Files.writeString(
        Path.of("build", "existing-answers.json"),
        MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(everyAnswer()));
    assertExistingAnswers();
  }
}
