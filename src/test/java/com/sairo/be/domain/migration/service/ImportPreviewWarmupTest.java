package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;

@IntegrationTest
class ImportPreviewWarmupTest extends ImportIntegrationTestBase {

  private static final List<String> TABLES =
      List.of("customer", "property", "import_batch", "import_record_link");
  private static final Duration BUDGET = Duration.ofSeconds(4);
  private static final Duration START_LIMIT = BUDGET.plusSeconds(1);

  @Autowired private ImportRowNormalizer normalizer;
  @Autowired private ImportDuplicateClassifier classifier;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void 예열은_가상_줄을_모두_새_자료로_판정하고_자료를_남기지_않는다() {
    List<Long> before = counts();

    ImportPreviewWarmup.Result result =
        warmup(classifier, "MEMBER", Duration.ofMinutes(1)).warm(after(Duration.ofMinutes(1)), 3);

    assertThat(result.rounds()).isEqualTo(3);
    assertThat(result.newRows()).isEqualTo(3 * ImportPreviewWarmup.ROWS);
    assertThat(counts()).isEqualTo(before);
  }

  @Test
  void 남은_시간이_없으면_첫_시트도_시작하지_않는다() {
    ImportDuplicateClassifier untouched = mock(ImportDuplicateClassifier.class);

    ImportPreviewWarmup.Result result =
        warmup(untouched, "MEMBER", Duration.ofSeconds(1)).warm(System.nanoTime(), 3);

    assertThat(result.rounds()).isZero();
    verifyNoInteractions(untouched);
  }

  @Test
  void 시트_하나가_시간을_다_쓰면_다음_시트를_시작하지_않는다() {
    ImportDuplicateClassifier slow = mock(ImportDuplicateClassifier.class);
    ImportDuplicateClassifier.Session session = classifier.open(-1L, null, "WARMUP", List.of());
    long deadline = after(BUDGET);
    when(slow.open(anyLong(), any(), anyString(), anyList()))
        .thenAnswer(
            call -> {
              TimeUnit.NANOSECONDS.sleep(deadline - System.nanoTime());
              return session;
            });

    warmup(slow, "MEMBER", BUDGET).warm(deadline, 3);

    verify(slow, times(1)).open(anyLong(), any(), anyString(), anyList());
  }

  @Test
  void 디비_조회가_늦으면_남은_시간에_맞춰_조회를_끊고_기동을_이어_간다() throws Exception {
    ImportDuplicateClassifier slow = mock(ImportDuplicateClassifier.class);
    when(slow.open(anyLong(), any(), anyString(), anyList()))
        .thenAnswer(
            call -> {
              jdbcTemplate.queryForList("SELECT pg_sleep(61)");
              return null;
            });
    ImportPreviewWarmup warmup = warmup(slow, "MEMBER", BUDGET);

    assertThat(startup(warmup)).isLessThan(START_LIMIT);

    assertThat(warmup.lastResult()).isNull();
    verify(slow, times(1)).open(anyLong(), any(), anyString(), anyList());
    long limit = after(START_LIMIT);
    while (sleeping() > 0 && System.nanoTime() < limit) {
      Thread.sleep(100);
    }
    assertThat(sleeping()).isZero();
  }

  @Test
  void 예열이_멈춰_응답하지_않아도_정한_시간_뒤에_기동을_이어_간다() {
    ImportDuplicateClassifier stuck = mock(ImportDuplicateClassifier.class);
    CountDownLatch release = new CountDownLatch(1);
    when(stuck.open(anyLong(), any(), anyString(), anyList()))
        .thenAnswer(
            call -> {
              while (release.getCount() > 0) {
                try {
                  release.await();
                } catch (InterruptedException e) {
                  continue;
                }
              }
              return null;
            });
    ImportPreviewWarmup warmup = warmup(stuck, "MEMBER", BUDGET);
    try {
      assertThat(startup(warmup)).isLessThan(START_LIMIT);
      assertThat(warmup.lastResult()).isNull();
    } finally {
      release.countDown();
    }
  }

  @Test
  void 운영자_실행에서는_분류기를_부르지_않는다() {
    ImportDuplicateClassifier untouched = mock(ImportDuplicateClassifier.class);

    warmup(untouched, "OPERATOR", Duration.ofSeconds(2)).run(new DefaultApplicationArguments());

    verifyNoInteractions(untouched);
  }

  @Test
  void 회원_실행에서는_정한_시간_안에서_예열_결과를_남긴다() {
    ImportPreviewWarmup warmup = warmup(classifier, "MEMBER", BUDGET);

    assertThat(startup(warmup)).isLessThan(START_LIMIT);

    assertThat(warmup.lastResult()).isNotNull();
    assertThat(warmup.lastResult().newRows())
        .isEqualTo(warmup.lastResult().rounds() * ImportPreviewWarmup.ROWS);
  }

  private static Duration startup(ImportPreviewWarmup warmup) {
    long started = System.nanoTime();
    warmup.run(new DefaultApplicationArguments());
    return Duration.ofNanos(System.nanoTime() - started);
  }

  private static long after(Duration duration) {
    return System.nanoTime() + duration.toNanos();
  }

  private ImportPreviewWarmup warmup(
      ImportDuplicateClassifier target, String runtimeMode, Duration budget) {
    WebServerApplicationContext web = mock(WebServerApplicationContext.class);
    when(web.getWebServer()).thenReturn(mock(WebServer.class));
    return new ImportPreviewWarmup(
        web, normalizer, target, transactionManager, runtimeMode, budget);
  }

  private long sleeping() {
    Long active =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND pid <>"
                + " pg_backend_pid() AND query LIKE '%pg_sleep(61)%'",
            Long.class);
    return active == null ? -1 : active;
  }

  private List<Long> counts() {
    return TABLES.stream()
        .map(table -> jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class))
        .toList();
  }
}
