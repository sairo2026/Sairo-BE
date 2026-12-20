package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.TestcontainersConfiguration;
import java.util.List;
import org.junit.jupiter.api.Test;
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
class StartupWarmupIntegrationTest {

  @Autowired StartupWarmupRunner runner;
  @Autowired FindByIndexNameSessionRepository<?> sessions;
  @Autowired JdbcTemplate jdbc;

  @Test
  void 기동_예열은_준비_전에_대표_업무_경로를_불러보고_자료를_남기지_않으며_임시_세션을_지운다() {
    StartupWarmupRunner.Result result = runner.lastResult();

    assertThat(result).isNotNull();
    assertThat(result.rounds()).isEqualTo(2);
    assertThat(result.serverError()).isZero();
    assertThat(result.failed()).isZero();
    assertThat(result.lastStatuses())
        .as("경로별 마지막 상태 %s", StartupWarmupRunner.CALLS)
        .containsExactlyElementsOf(
            List.of(200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 200, 400, 404));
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
}
