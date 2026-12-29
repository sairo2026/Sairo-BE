package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.context.ApplicationContext;

@IntegrationTest
class ImportPreviewWarmupTest extends ImportIntegrationTestBase {

  private static final List<String> TABLES =
      List.of("customer", "property", "import_batch", "import_record_link");

  @Autowired private ApplicationContext context;
  @Autowired private ImportRowNormalizer normalizer;
  @Autowired private ImportDuplicateClassifier classifier;

  @Test
  void 예열은_가상_줄을_모두_새_자료로_판정하고_자료를_남기지_않는다() {
    List<Long> before = counts();

    ImportPreviewWarmup.Result result = warmup("LEGACY", Duration.ZERO).warm();

    assertThat(result.rounds()).isEqualTo(3);
    assertThat(result.newRows()).isEqualTo(3 * ImportPreviewWarmup.ROWS);
    assertThat(counts()).isEqualTo(before);
  }

  @Test
  void 예열은_정한_시간_안에서만_되풀이한다() {
    long started = System.nanoTime();

    ImportPreviewWarmup.Result result = warmup("LEGACY", Duration.ofMillis(200)).warm();

    assertThat(result.newRows()).isEqualTo(result.rounds() * ImportPreviewWarmup.ROWS);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(30));
  }

  @Test
  void 운영자_실행에서는_분류기를_부르지_않는다() {
    new ImportPreviewWarmup(context, null, null, "OPERATOR", Duration.ofSeconds(1))
        .run(new DefaultApplicationArguments());
  }

  private ImportPreviewWarmup warmup(String runtimeMode, Duration budget) {
    return new ImportPreviewWarmup(context, normalizer, classifier, runtimeMode, budget);
  }

  private List<Long> counts() {
    return TABLES.stream()
        .map(table -> jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class))
        .toList();
  }
}
