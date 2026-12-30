package com.sairo.be.support;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ExistingAnswersDumpTest extends ExistingAnswersTestBase {

  @Test
  void 기준_응답을_남긴다() throws Exception {
    Files.createDirectories(Path.of("build"));
    Files.writeString(
        Path.of("build", "existing-answers.json"),
        MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(everyAnswer()));
  }
}
