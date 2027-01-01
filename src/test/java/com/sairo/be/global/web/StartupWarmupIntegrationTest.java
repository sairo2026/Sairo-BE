package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.TestcontainersConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.session.FindByIndexNameSessionRepository;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "server.address=127.0.0.1",
      "sairo.warmup.rounds=2",
      "sairo.integrations.kakao-oauth=stub",
      "sairo.launch.customer-intake=true",
      "kakao.admin-key=test-admin-key",
      "kakao.app-id=1234567",
      "sairo.migration.import-executor=sync",
      "sairo.support.scan-dispatch=manual"
    })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StartupWarmupIntegrationTest {

  @Autowired StartupWarmupRunner runner;
  @Autowired FindByIndexNameSessionRepository<?> sessions;
  @Autowired JdbcTemplate jdbc;
  @Autowired MeterRegistry registry;

  @Test
  @Order(1)
  void 기동_예열은_준비_전에_대표_업무_경로를_불러보고_자료를_남기지_않으며_임시_세션을_지운다() {
    StartupWarmupRunner.Result result = runner.lastResult();

    assertThat(result).isNotNull();
    assertThat(result.rounds()).isEqualTo(2);
    assertThat(result.serverError()).isZero();
    assertThat(result.failed()).isZero();
    assertThat(StartupWarmupRunner.CALLS)
        .extracting(StartupWarmupRunner.Call::path)
        .contains(
            "/api/home?todayVisitLimit=20",
            "/api/home",
            "/api/notifications?unreadOnly=true&page=0&size=25");
    assertWarmupStatuses(result);
    assertThat(result.healthWhileWarming()).as("예열 중 집계 health는 준비 전이라 트래픽을 받지 않는다").isEqualTo(503);
    assertThat(result.readinessWhileWarming()).isEqualTo(503);
    assertThat(
            sessions.findByIndexNameAndIndexValue(
                FindByIndexNameSessionRepository.PRINCIPAL_NAME_INDEX_NAME,
                String.valueOf(StartupWarmupRunner.ABSENT_ID)))
        .isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id = ?",
                Long.class,
                StartupWarmupRunner.ABSENT_ID))
        .isZero();
  }

  @Test
  @Order(2)
  void 예열_요청은_warmup_라벨로만_세고_빌드_없음에_섞이지_않는다() {
    var warmup = registry.find(ClientBuildMetricsFilter.METER).tag("build", "warmup").counter();
    assertThat(warmup).isNotNull();
    assertThat(warmup.count()).isGreaterThanOrEqualTo(StartupWarmupRunner.CALLS.size());
    assertThat(registry.find(ClientBuildMetricsFilter.METER).tag("build", "none").counter())
        .isNull();
  }

  @Test
  @Order(4)
  void 예열을_한_번_더_돌려도_고객_매물_계약_업무_전체_건수가_그대로다() {
    List<String> tables = List.of("customer", "property", "contract", "task");
    List<Long> before = tables.stream().map(this::countAll).toList();

    runner.run(new org.springframework.boot.DefaultApplicationArguments());

    assertThat(runner.lastResult().serverError()).isZero();
    assertWarmupStatuses(runner.lastResult());
    assertThat(tables.stream().map(this::countAll).toList()).isEqualTo(before);
  }

  private static void assertWarmupStatuses(StartupWarmupRunner.Result result) {
    assertThat(result.lastStatuses())
        .as("경로별 마지막 상태 %s", StartupWarmupRunner.CALLS)
        .containsExactlyElementsOf(
            List.of(
                200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200,
                200, 200, 400, 400));
  }

  private Long countAll(String table) {
    return jdbc.queryForObject("SELECT count(*) FROM public." + table, Long.class);
  }

  @Test
  @Order(3)
  void 예열은_사무소_범위_표_어디에도_자료를_쓰지_않는다() {
    List<String> tables =
        jdbc.queryForList(
            "SELECT table_name FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND column_name = 'office_id'"
                + " AND table_name NOT IN (SELECT table_name FROM information_schema.views"
                + " WHERE table_schema = 'public')",
            String.class);
    assertThat(tables).isNotEmpty();
    for (String table : tables) {
      Long rows =
          jdbc.queryForObject(
              "SELECT count(*) FROM public.\"" + table + "\" WHERE office_id = ?",
              Long.class,
              StartupWarmupRunner.ABSENT_ID);
      assertThat(rows).as("표 %s", table).isZero();
    }
  }
}
