package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.config.BatchConfig;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoleDataSource;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
class RevokedApprovalSpreadIntegrationTest extends VisitOutcomeTestBase {

  @Autowired private RevokedApprovalSpreadService spreadService;
  @Autowired private RevokedApprovalSpreadProcessor processor;
  @Autowired private TransactionTemplate transaction;
  @Autowired private DataSource dataSource;
  @Autowired private PostgreSQLContainer postgres;

  private record Shared(SelectionFixture revoking, SecondRequest other) {
    long approvalId() {
      return revoking.base().approvalId();
    }
  }

  private Shared sharedApproval() throws Exception {
    SelectionFixture first = confirmed();
    SecondRequest second = secondRequest(first.base(), first.cookie(), "14:00", "14:30", 9, 17);
    selectNow(first.token(), second.requestId()).andExpect(status().isOk());
    assertThat(coordinationStatus(second.coordinationId())).isEqualTo("CONFIRMED");
    return new Shared(first, second);
  }

  private void revoke(Shared shared) throws Exception {
    long coordinationId = shared.revoking().coordinationId();
    postVersioned(
            coordinationUrl(coordinationId) + "/access-revocations",
            "{\"approvalId\":"
                + shared.approvalId()
                + ",\"revokedAt\":\""
                + minutesAgo(1)
                + "\",\"revocationReason\":\"점유자 요청\"}",
            shared.revoking().cookie(),
            coordinationVersion(coordinationId))
        .andExpect(status().isOk());
    assertThat(coordinationStatus(coordinationId)).isEqualTo("RESCHEDULE_REQUIRED");
  }

  private long openLinks(long coordinationId) {
    return count(
        "SELECT count(*) FROM visit_customer_link WHERE coordination_id = ? AND revoked_at IS NULL",
        coordinationId);
  }

  private long raisedBySystem(long coordinationId) {
    return count(
        "SELECT count(*) FROM visit_coordination_status_history WHERE coordination_id = ? AND"
            + " from_status = 'CONFIRMED' AND to_status = 'RESCHEDULE_REQUIRED' AND source ="
            + " 'SYSTEM' AND actor_membership_id IS NULL",
        coordinationId);
  }

  @Test
  void 같은_승인을_쓴_다른_확정_조율도_한_번만_재조율로_바꾸고_고객_링크를_닫는다() throws Exception {
    Shared shared = sharedApproval();
    SelectionFixture unrelated = confirmed();
    revoke(shared);
    long other = shared.other().coordinationId();
    long item = scheduledItem(other);
    Map<String, Object> visit = itemSnapshot(item);
    assertThat(coordinationStatus(other)).isEqualTo("CONFIRMED");
    assertThat(openLinks(other)).isEqualTo(1);
    long notices = count("SELECT count(*) FROM notification");
    long requestNotices = count("SELECT count(*) FROM visit_request_notice");

    assertThat(spreadService.spread()).isEqualTo(1);

    Map<String, Object> raised =
        jdbcTemplate.queryForMap(
            "SELECT status, reschedule_trigger_type, reschedule_approval_id, reschedule_reason"
                + " FROM visit_coordination WHERE id = ?",
            other);
    assertThat(raised)
        .containsEntry("status", "RESCHEDULE_REQUIRED")
        .containsEntry("reschedule_trigger_type", "ACCESS_REVOKED")
        .containsEntry("reschedule_approval_id", shared.approvalId())
        .containsEntry("reschedule_reason", RevokedApprovalSpreadProcessor.REASON);
    assertThat(raisedBySystem(other)).isEqualTo(1);
    assertThat(openLinks(other)).isZero();
    assertThat(itemSnapshot(item)).isEqualTo(visit);
    assertThat(coordinationStatus(unrelated.coordinationId())).isEqualTo("CONFIRMED");
    assertThat(count("SELECT count(*) FROM notification")).isEqualTo(notices);
    assertThat(count("SELECT count(*) FROM visit_request_notice")).isEqualTo(requestNotices);

    long version = coordinationVersion(other);
    assertThat(spreadService.spread()).isZero();
    assertThat(processor.raise(other)).isFalse();
    assertThat(coordinationVersion(other)).isEqualTo(version);
    assertThat(raisedBySystem(other)).isEqualTo(1);
  }

  @Test
  void 지난_방문과_아직_다_확정하지_않은_조율은_그대로_둔다() throws Exception {
    Shared past = sharedApproval();
    revoke(past);
    startVisit(scheduledItem(past.other().coordinationId()));
    Shared partial = sharedApproval();
    revoke(partial);
    setCoordinationStatus(partial.other().coordinationId(), "APPLYING");

    assertThat(spreadService.spread()).isZero();

    assertThat(coordinationStatus(past.other().coordinationId())).isEqualTo("CONFIRMED");
    assertThat(coordinationStatus(partial.other().coordinationId())).isEqualTo("APPLYING");
    assertThat(openLinks(partial.other().coordinationId())).isEqualTo(1);
  }

  @Test
  void 승인_행을_다른_처리가_잡고_있어도_기다리지_않고_조율_하나만_잠근다() throws Exception {
    Shared shared = sharedApproval();
    revoke(shared);
    long other = shared.other().coordinationId();
    var worker = Executors.newSingleThreadExecutor();
    try {
      transaction.executeWithoutResult(
          held -> {
            jdbcTemplate.queryForList(
                "SELECT id FROM property_access_approval WHERE id = ? FOR NO KEY UPDATE",
                shared.approvalId());
            jdbcTemplate.queryForList(
                "SELECT id FROM visit_coordination WHERE id = ? FOR NO KEY UPDATE",
                shared.revoking().coordinationId());
            try {
              assertThat(worker.submit(() -> processor.raise(other)).get(20, TimeUnit.SECONDS))
                  .isTrue();
            } catch (Exception failed) {
              throw new IllegalStateException(failed);
            }
          });
    } finally {
      worker.shutdownNow();
    }
    assertThat(coordinationStatus(other)).isEqualTo("RESCHEDULE_REQUIRED");
  }

  @Test
  void 운영_서버의_설정과_DB_역할로_예약_작업이_스스로_돌아_처리한다() throws Exception {
    Shared shared = sharedApproval();
    revoke(shared);
    long other = shared.other().coordinationId();
    DeployedRoles roles = new DeployedRoles(postgres);
    roles.apply();
    try {
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.OPERATOR,
          () -> {
            try (AnnotationConfigApplicationContext operator = operatorContext()) {
              operator.refresh();
              await()
                  .atMost(Duration.ofSeconds(30))
                  .until(() -> "RESCHEDULE_REQUIRED".equals(coordinationStatus(other)));
            }
          });
    } finally {
      roles.remove();
    }
    assertThat(raisedBySystem(other)).isEqualTo(1);
    assertThat(openLinks(other)).isZero();
  }

  private AnnotationConfigApplicationContext operatorContext() {
    AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "operator",
                Map.of(
                    "sairo.batch.enabled",
                    "true",
                    "sairo.visit.revocation-spread-enabled",
                    "true")));
    context.registerBean(DataSource.class, () -> new DelegatingDataSource(dataSource));
    context.registerBean(RevokedApprovalSpreadService.class, () -> spreadService);
    context.register(BatchConfig.class, RevokedApprovalSpreadScheduler.class);
    return context;
  }
}
