package com.sairo.be.global.countjob;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class ExactCountReachabilityTest {

  private static List<String> filesContaining(String text) throws IOException {
    try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
      return files
          .filter(path -> path.toString().endsWith(".java"))
          .filter(
              path -> {
                try {
                  return Files.readString(path).contains(text);
                } catch (IOException e) {
                  throw new IllegalStateException(e);
                }
              })
          .map(path -> path.getFileName().toString())
          .sorted()
          .toList();
    }
  }

  @Test
  void 정확_건수_작업_메서드는_건수_작업_컨트롤러들만_호출한다() throws IOException {
    assertThat(filesContaining(".countForJob("))
        .containsExactly("CustomerCountJobController.java", "PropertyCountJobController.java");
  }

  @Test
  void 정확_건수_SQL은_건수_작업과_조건_없는_매물_건수_외에는_호출되지_않는다() throws IOException {
    assertThat(filesContaining("readRepository.countList("))
        .containsExactly("CustomerQueryService.java", "PropertyQueryService.java");
    assertThat(filesContaining("readRepository.prepareJobCount("))
        .containsExactly("CustomerQueryService.java", "PropertyQueryService.java");
  }
}
