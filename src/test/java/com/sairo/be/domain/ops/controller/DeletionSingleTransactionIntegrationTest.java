package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.DeletionHoldService;
import com.sairo.be.domain.legal.service.DeletionTargetService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.domain.ops.repository.OpsDeletionQueueRepository;
import com.sairo.be.domain.ops.service.OperatorDecisionGuard;
import com.sairo.be.domain.ops.service.OpsDeletionQueueService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockWaits;
import com.sairo.be.support.LockWaits.Lock;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.TestData;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class DeletionSingleTransactionIntegrationTest extends OpsConsoleTestBase {

  private static final String QUEUE = "/api/ops/deletion-queue/";
  private static final Lock AUDIT_INSERT = Lock.inserts("ops_audit_log");
  private static final Duration LOCK_WAIT = Duration.ofMillis(500);

  @Autowired private OpsDeletionQueueRepository repository;
  @Autowired private DeletionTargetService targets;
  @Autowired private OperatorAccountRepository accounts;
  @Autowired private OpsAuditLogRepository auditLog;
  @Autowired private OperatorStepUpState stepUpState;
  @Autowired private OperatorDecisionGuard decisions;
  @Autowired private DeletionHoldService holds;
  @Autowired private TransactionTemplate transaction;
  @Autowired private Clock clock;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcConnectionDetails connectionDetails;
  @MockitoSpyBean private InMemoryObjectStorage storage;

  private Operator operator;
  private Cookie cookie;
  private long userId;
  private long queueId;
  private String exportKey;

  @AfterEach
  void clearPendingObjects() {
    jdbcTemplate.update("DELETE FROM deletion_pending_object");
  }

  @BeforeEach
  void prepareWithdrawnMember() {
    clearPendingObjects();
    operator = operator("파기담당", OperatorRole.PRIVACY);
    cookie = steppedUp(operator);
    TestData.Staff owner = staff(OfficeMembershipRole.OWNER);
    userId = owner.user().getId();
    verifyEmail(userId);
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        userId);
    exportKey = "exports/single-transaction-" + System.nanoTime() + ".zip";
    storage.put(exportKey, new byte[] {1, 2, 3}, "application/zip");
    jdbcTemplate.update(
        "INSERT INTO export_job (office_id, created_by_membership_id, scope, status,"
            + " file_object_key, file_expires_at) VALUES (?, ?, 'FULL', 'COMPLETED', ?, now() +"
            + " interval '1 day')",
        owner.office().getId(),
        owner.membership().getId(),
        exportKey);
    queueId =
        jdbcTemplate.queryForObject(
            "INSERT INTO deletion_queue (target_type, target_id, reason, scheduled_at) VALUES"
                + " ('MEMBER', ?, '회원 탈퇴', now() - interval '3 hours') RETURNING id",
            Long.class,
            userId);
  }

  private Cookie steppedUp(Operator account) {
    Cookie session = sessionOf(account);
    stepUp(session);
    return session;
  }

  private ResultActions execute(Cookie session) throws Exception {
    return post(QUEUE + queueId + "/execute", "", session);
  }

  private ResultActions requestHold(Cookie session, Operator approver) throws Exception {
    OffsetDateTime until = OffsetDateTime.now().plusMonths(3);
    return post(
        QUEUE + queueId + "/exclude",
        "{\"exclusionReason\":\"분쟁\",\"holdExpiresAt\":\""
            + until
            + "\",\"exclusionReviewedAt\":\""
            + until.minusMonths(1)
            + "\",\"approvedByOperatorId\":"
            + approver.id()
            + "}",
        session);
  }

  private void verifyExport(String result) throws Exception {
    verifyResults("SUCCESS", result).andExpect(status().isOk());
  }

  private ResultActions verifyResults(String storageResult, String exportResult) throws Exception {
    return post(
        QUEUE + queueId + "/verify",
        "{\"storageResult\":\""
            + storageResult
            + "\",\"searchIndexResult\":\"SUCCESS\",\"fileResult\":"
            + "\"SUCCESS\",\"temporaryExportResult\":\""
            + exportResult
            + "\",\"evidence\":\"대조 기록\"}",
        steppedUp(operator("검증담당", OperatorRole.PRIVACY)));
  }

  private JsonNode read(String path) throws Exception {
    return json(mockMvc.perform(get(path).cookie(cookie)).andExpect(status().isOk()).andReturn());
  }

  private JsonNode detail() throws Exception {
    return read(QUEUE + queueId);
  }

  private JsonNode previewed() throws Exception {
    return read(QUEUE + queueId + "/preview");
  }

  private Map<String, Object> queue() {
    return jdbcTemplate.queryForMap("SELECT * FROM deletion_queue WHERE id = ?", queueId);
  }

  private long executedAudits() {
    return count(
        "SELECT count(*) FROM ops_audit_log WHERE action_type = 'DELETION_QUEUE_EXECUTED' AND"
            + " target_id = ?",
        queueId);
  }

  private boolean personalDataLeft() {
    return count("SELECT count(*) FROM app_user WHERE id = ? AND email IS NOT NULL", userId) > 0;
  }

  private void assertPurgedAndRecorded(int retryCount) {
    assertThat(personalDataLeft()).isFalse();
    assertThat(queue())
        .containsEntry("executed_by_operator_id", operator.id())
        .containsEntry("result", null)
        .containsEntry("storage_result", "SUCCESS")
        .containsEntry("retry_count", retryCount);
    assertThat(queue().get("executed_at")).isNotNull();
    assertThat(executedAudits()).isEqualTo(retryCount + 1L);
  }

  private void assertUntouched() {
    assertThat(personalDataLeft()).isTrue();
    assertThat(storage.find(exportKey)).isPresent();
    verify(storage, never()).delete(anyString());
  }

  private void assertLocked() throws Exception {
    assertError(execute(cookie), ErrorCode.INVALID_TRANSITION);
    assertError(
        post(QUEUE + queueId + "/cancel", "{\"reason\":\"늦은 취소\"}", cookie),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        requestHold(cookie, operator("승인담당", OperatorRole.PRIVACY)), ErrorCode.INVALID_TRANSITION);
  }

  private void disconnect(int backend) {
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT pg_terminate_backend(?, 5000)", Boolean.class, backend))
        .isTrue();
  }

  private void disconnectHoldLockOwner() {
    disconnect(
        jdbcTemplate.queryForObject(
            "SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND granted AND "
                + LockWaits.ADVISORY_KEY,
            Integer.class,
            "deletion-hold-scope"));
  }

  private void awaitHoldLockWaiters(JdbcTemplate jdbc, int expected) {
    int waiting = 0;
    for (int i = 0; i < 300 && waiting < expected; i++) {
      jdbc.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          jdbc.queryForObject(
              "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted AND "
                  + LockWaits.ADVISORY_KEY,
              Integer.class,
              "deletion-hold-scope");
    }
    assertThat(waiting).isEqualTo(expected);
  }

  private record Responses(ResultActions execution, ResultActions hold) {}

  private Responses requestHoldJustBeforeCommit(boolean disconnect) throws Exception {
    Cookie requester = steppedUp(operator("보류요청", OperatorRole.PRIVACY));
    Operator approver = operator("승인담당", OperatorRole.PRIVACY);
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<ResultActions>> running = new ArrayList<>();
      transaction.executeWithoutResult(
          status -> {
            AUDIT_INSERT.hold(jdbcTemplate);
            running.add(pool.submit(() -> execute(cookie)));
            int recorder = LockWaits.awaitWaiter(jdbcTemplate, running.get(0), AUDIT_INSERT);
            running.add(pool.submit(() -> requestHold(requester, approver)));
            awaitHoldLockWaiters(jdbcTemplate, 1);
            if (disconnect) {
              disconnect(recorder);
            }
          });
      return new Responses(
          running.get(0).get(60, TimeUnit.SECONDS), running.get(1).get(60, TimeUnit.SECONDS));
    }
  }

  @Test
  void 커밋_직전에_온_보류_요청은_파기와_기록이_함께_끝난_뒤_거절한다() throws Exception {
    Responses responses = requestHoldJustBeforeCommit(false);

    responses.execution().andExpect(status().isAccepted());
    assertError(responses.hold(), ErrorCode.INVALID_TRANSITION);
    assertPurgedAndRecorded(0);
    assertThat(queue()).containsEntry("target_count", 2L);
  }

  @Test
  void 감사_기록을_쓰다_연결이_끊긴_사이_보류가_등록되면_지우지_않고_보류를_지킨다() throws Exception {
    Responses responses = requestHoldJustBeforeCommit(true);

    responses.hold().andExpect(status().isOk());
    assertError(responses.execution(), ErrorCode.INVALID_TRANSITION);
    assertUntouched();
    assertThat(queue())
        .containsEntry("executed_at", null)
        .containsEntry("storage_result", null)
        .containsEntry("hold_request_version", 1L);
    assertThat(executedAudits()).isZero();
  }

  @Test
  void 감사_기록을_쓰다_연결이_끊기면_파기까지_되돌리고_실패만_따로_남긴다() throws Exception {
    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<ResultActions> response =
          transaction.execute(
              status -> {
                AUDIT_INSERT.hold(jdbcTemplate);
                var running = pool.submit(() -> execute(cookie));
                disconnect(LockWaits.awaitWaiter(jdbcTemplate, running, AUDIT_INSERT));
                return running;
              });
      response
          .get(60, TimeUnit.SECONDS)
          .andExpect(status().isAccepted())
          .andExpect(jsonPath("$.storageResult").value("FAILED"));
    }

    assertUntouched();
    assertThat(queue()).containsEntry("storage_result", "FAILED").containsEntry("result", null);
    assertThat(executedAudits()).isEqualTo(1);
  }

  @Test
  void 연결_수만큼_동시에_실행해도_기다리다_실패하지_않고_한_번만_지운다() throws Exception {
    int requests =
        dataSource.unwrap(HikariDataSource.class).getHikariConfigMXBean().getMaximumPoolSize();
    assertThat(requests).isGreaterThanOrEqualTo(10);
    List<Cookie> sessions = new ArrayList<>();
    for (int i = 0; i < requests; i++) {
      sessions.add(steppedUp(operator("파기담당" + i, OperatorRole.PRIVACY)));
    }
    List<Future<ResultActions>> running = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(requests)) {
      try (var outside =
          DriverManager.getConnection(
              connectionDetails.getJdbcUrl(),
              connectionDetails.getUsername(),
              connectionDetails.getPassword())) {
        JdbcTemplate blocker = new JdbcTemplate(new SingleConnectionDataSource(outside, true));
        outside.setAutoCommit(false);
        Lock.advisory("deletion-hold-scope").hold(blocker);
        for (Cookie session : sessions) {
          running.add(pool.submit(() -> execute(session)));
        }
        awaitHoldLockWaiters(blocker, requests);
        outside.rollback();
      }
      List<Integer> statuses = new ArrayList<>();
      for (Future<ResultActions> response : running) {
        statuses.add(response.get(60, TimeUnit.SECONDS).andReturn().getResponse().getStatus());
      }
      List<Integer> expected = new ArrayList<>(Collections.nCopies(requests - 1, 409));
      expected.add(202);
      assertThat(statuses).containsExactlyInAnyOrderElementsOf(expected);
    }

    assertThat(personalDataLeft()).isFalse();
    assertThat(queue()).containsEntry("retry_count", 0).containsEntry("storage_result", "SUCCESS");
    assertThat(executedAudits()).isEqualTo(1);
    verify(storage, times(1)).delete(exportKey);
  }

  private abstract static class Transactions implements PlatformTransactionManager {

    final PlatformTransactionManager delegate;
    private boolean first = true;

    Transactions(PlatformTransactionManager delegate) {
      this.delegate = delegate;
    }

    abstract void commitPurge(TransactionStatus status);

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) {
      return delegate.getTransaction(definition);
    }

    @Override
    public void commit(TransactionStatus status) {
      if (first) {
        first = false;
        commitPurge(status);
      } else {
        delegate.commit(status);
      }
    }

    @Override
    public void rollback(TransactionStatus status) {
      delegate.rollback(status);
    }
  }

  private OpsDeletionQueueService server(PlatformTransactionManager transactions, Clock time) {
    return server(transactions, time, Duration.ofSeconds(30));
  }

  private OpsDeletionQueueService server(
      PlatformTransactionManager transactions, Clock time, Duration limit) {
    return new OpsDeletionQueueService(
        repository,
        targets,
        accounts,
        auditLog,
        stepUpState,
        decisions,
        holds,
        new TransactionTemplate(transactions),
        time,
        LOCK_WAIT,
        limit);
  }

  private MockHttpSession session() {
    MockHttpSession session = new MockHttpSession();
    stepUpState.grant(session);
    return session;
  }

  private Transactions losingResponse(boolean committed) {
    return new Transactions(transaction.getTransactionManager()) {
      @Override
      void commitPurge(TransactionStatus status) {
        if (committed) {
          delegate.commit(status);
        } else {
          delegate.rollback(status);
        }
        throw new TransactionSystemException("커밋 응답 유실");
      }
    };
  }

  @Test
  void 커밋됐는데_응답을_받지_못하면_남은_결과를_읽어_성공으로_답하고_파일까지_지운다() {
    var response = server(losingResponse(true), clock).execute(operator.id(), queueId, session());

    assertThat(response.storageResult()).isEqualTo("SUCCESS");
    assertThat(response.temporaryExportResult()).isEqualTo("SUCCESS");
    assertPurgedAndRecorded(0);
    assertThat(queue()).containsEntry("temporary_export_result", "SUCCESS");
    verify(storage, times(1)).delete(exportKey);
  }

  @Test
  void 커밋되지_않고_응답도_받지_못하면_실패로_남기고_검증한_뒤_다시_실행할_수_있다() throws Exception {
    var response = server(losingResponse(false), clock).execute(operator.id(), queueId, session());

    assertThat(response.storageResult()).isEqualTo("FAILED");
    assertUntouched();
    assertThat(executedAudits()).isEqualTo(1);

    assertError(verifyResults("SUCCESS", "SUCCESS"), ErrorCode.VERIFICATION_INCOMPLETE);
    assertError(verifyResults("EXCLUDED", "SUCCESS"), ErrorCode.VERIFICATION_INCOMPLETE);
    assertError(verifyResults("SUCCESS", "FAILED"), ErrorCode.VERIFICATION_INCOMPLETE);
    assertThat(queue()).containsEntry("result", null).containsEntry("storage_result", "FAILED");
    verifyResults("FAILED", "SUCCESS")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("FAILED"));
    execute(cookie)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.storageResult").value("SUCCESS"))
        .andExpect(jsonPath("$.retryCount").value(1));
    assertPurgedAndRecorded(1);
  }

  @Test
  void 커밋_응답을_잃고_결과도_다시_읽지_못하면_실패로_적지_않고_파기와_기록은_함께_남는다() throws Exception {
    AtomicReference<Boolean> down = new AtomicReference<>(false);
    Transactions unreachable =
        new Transactions(transaction.getTransactionManager()) {
          @Override
          public TransactionStatus getTransaction(TransactionDefinition definition) {
            if (down.get()) {
              throw new CannotCreateTransactionException("연결 없음");
            }
            return super.getTransaction(definition);
          }

          @Override
          void commitPurge(TransactionStatus status) {
            delegate.commit(status);
            down.set(true);
            throw new TransactionSystemException("커밋 응답 유실");
          }
        };

    OpsDeletionQueueService server = server(unreachable, clock, Duration.ofSeconds(1));
    assertThatThrownBy(() -> server.execute(operator.id(), queueId, session()))
        .isInstanceOf(TransactionSystemException.class);

    assertPurgedAndRecorded(0);
    assertThat(queue()).containsEntry("temporary_export_result", "PENDING");
    assertLocked();
    finishFilesByRetry();
  }

  private void finishFilesByRetry() throws Exception {
    reset(storage);
    assertThat(storage.find(exportKey)).isPresent();
    verifyExport("FAILED");
    execute(cookie)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.temporaryExportResult").value("SUCCESS"))
        .andExpect(jsonPath("$.retryCount").value(1));
    assertThat(storage.find(exportKey)).isEmpty();
    verifyExport("SUCCESS");
    assertThat(queue()).containsEntry("result", "SUCCESS");
  }

  @Test
  void 파일을_지우다_연결이_끊겨도_파기와_기록은_남고_다시_실행해_파일만_끝낸다() throws Exception {
    doAnswer(
            call -> {
              CompletableFuture.runAsync(this::disconnectHoldLockOwner).join();
              throw new IllegalStateException("S3_TIMEOUT");
            })
        .when(storage)
        .delete(anyString());

    execute(cookie)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.storageResult").value("SUCCESS"))
        .andExpect(jsonPath("$.temporaryExportResult").value("PENDING"));

    assertPurgedAndRecorded(0);
    assertLocked();
    finishFilesByRetry();
  }

  @Test
  void 파일_삭제가_실패하면_실패로_남고_다시_실행해_파일만_끝낸다() throws Exception {
    doThrow(new IllegalStateException("S3_DOWN")).when(storage).delete(anyString());

    execute(cookie)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.storageResult").value("SUCCESS"))
        .andExpect(jsonPath("$.temporaryExportResult").value("FAILED"));

    assertPurgedAndRecorded(0);
    assertLocked();
    finishFilesByRetry();
  }

  @Test
  void 파기가_커밋된_뒤_파일을_지우기_전에_보류가_생기면_파일은_남긴다() throws Exception {
    AtomicReference<Long> held = new AtomicReference<>();
    Transactions holding =
        new Transactions(transaction.getTransactionManager()) {
          @Override
          void commitPurge(TransactionStatus status) {
            delegate.commit(status);
            held.set(insertHold());
          }
        };

    var response = server(holding, clock).execute(operator.id(), queueId, session());

    assertThat(response.temporaryExportResult()).isEqualTo("PENDING");
    assertPurgedAndRecorded(0);
    verify(storage, never()).delete(anyString());
    String reason = "파기 건 " + held.get() + "번의 보류(";
    for (JsonNode shown : List.of(detail(), previewed())) {
      assertThat(shown.get("holdReasons")).hasSize(1);
      assertThat(shown.get("holdReasons").get(0).asString()).startsWith(reason).endsWith("분쟁");
    }
    jdbcTemplate.update("DELETE FROM deletion_queue WHERE id = ?", held.get());
    assertThat(detail().get("holdReasons")).isEmpty();
    finishFilesByRetry();
  }

  private long insertHold() {
    return jdbcTemplate.queryForObject(
        "INSERT INTO deletion_queue (target_type, target_id, reason, scheduled_at,"
            + " exclusion_reason, hold_expires_at, exclusion_reviewed_at,"
            + " hold_requested_by_operator_id, hold_requested_approver_id, hold_request_version)"
            + " VALUES ('MEMBER', ?, '분쟁', now(), '분쟁', now() + interval '1 month', now() +"
            + " interval '7 days', ?, ?, 1) RETURNING id",
        Long.class,
        userId,
        operator.id(),
        operator("승인담당", OperatorRole.PRIVACY).id());
  }

  @Test
  void 시계가_느린_서버가_다시_실행해도_완료로_남아_어느_서버에서도_또_실행하지_않는다() throws Exception {
    doThrow(new IllegalStateException("S3_DOWN")).when(storage).delete(anyString());
    execute(cookie).andExpect(status().isAccepted());
    verifyExport("FAILED");
    Object firstExecutedAt = queue().get("executed_at");
    reset(storage);
    Clock slow = Clock.offset(clock, Duration.ofHours(-1));
    OpsDeletionQueueService slowServer = server(transaction.getTransactionManager(), slow);

    assertThat(slowServer.execute(operator.id(), queueId, session()).retryCount()).isEqualTo(1);

    assertThat((java.sql.Timestamp) queue().get("executed_at"))
        .isBefore((java.sql.Timestamp) firstExecutedAt);
    assertPurgedAndRecorded(1);
    assertThatThrownBy(() -> slowServer.execute(operator.id(), queueId, session()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_TRANSITION));
    assertLocked();
    assertPurgedAndRecorded(1);
    verify(storage, times(1)).delete(exportKey);
  }

  private record ClosedOffice(long queueId, String fileKey, long exportId) {}

  private ClosedOffice closedOffice() {
    TestData.Staff owner = staff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    String key = "exports/closed-" + System.nanoTime() + ".zip";
    storage.put(key, new byte[] {1, 2, 3}, "application/zip");
    long exportId =
        jdbcTemplate.queryForObject(
            "INSERT INTO export_job (office_id, created_by_membership_id, scope, status,"
                + " file_object_key, file_expires_at) VALUES (?, ?, 'FULL', 'COMPLETED', ?, now() +"
                + " interval '1 day') RETURNING id",
            Long.class,
            officeId,
            owner.membership().getId(),
            key);
    jdbcTemplate.update(
        "UPDATE office SET closed_at = now() - interval '60 days' WHERE id = ?", officeId);
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO deletion_queue (target_type, target_id, office_id, reason, scheduled_at)"
                + " VALUES ('OFFICE_DATA', ?, ?, '사무소 종료', now() - interval '1 hour') RETURNING"
                + " id",
            Long.class,
            officeId,
            officeId);
    return new ClosedOffice(id, key, exportId);
  }

  private abstract class OverlappingPurge extends Transactions implements AutoCloseable {

    final ClosedOffice other = closedOffice();
    private final Connection outside;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private final int releaseAfterAttempts;
    private Future<ResultActions> running;
    private int attempts;

    OverlappingPurge(int releaseAfterAttempts) throws Exception {
      super(transaction.getTransactionManager());
      this.releaseAfterAttempts = releaseAfterAttempts;
      outside =
          DriverManager.getConnection(
              connectionDetails.getJdbcUrl(),
              connectionDetails.getUsername(),
              connectionDetails.getPassword());
      outside.setAutoCommit(false);
    }

    void startOther() {
      JdbcTemplate blocker = new JdbcTemplate(new SingleConnectionDataSource(outside, true));
      Lock file = Lock.row("export_job", other.exportId());
      file.hold(blocker);
      Cookie session = steppedUp(operator("다른담당", OperatorRole.PRIVACY));
      running = pool.submit(() -> post(QUEUE + other.queueId() + "/execute", "", session));
      LockWaits.awaitWaiter(blocker, running, file);
    }

    @Override
    public TransactionStatus getTransaction(TransactionDefinition definition) {
      if (running != null && ++attempts == releaseAfterAttempts) {
        finishOther();
      }
      return super.getTransaction(definition);
    }

    void finishOther() {
      try {
        outside.rollback();
        running
            .get(60, TimeUnit.SECONDS)
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.storageResult").value("SUCCESS"))
            .andExpect(jsonPath("$.fileResult").value("SUCCESS"));
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }

    boolean otherStillRunning() {
      return !running.isDone();
    }

    @Override
    public void close() throws Exception {
      outside.close();
      pool.shutdown();
      assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
    }
  }

  private OverlappingPurge overlapping(boolean committed, int releaseAfterAttempts)
      throws Exception {
    return new OverlappingPurge(releaseAfterAttempts) {
      @Override
      void commitPurge(TransactionStatus status) {
        if (committed) {
          delegate.commit(status);
        } else {
          delegate.rollback(status);
        }
        startOther();
        if (!committed) {
          throw new TransactionSystemException("파기 되돌림");
        }
      }
    };
  }

  private static final int NEVER = Integer.MAX_VALUE;

  @Test
  void 다른_사무소의_긴_파기가_보류_잠금을_쥐어도_끝나기를_기다려_파일까지_지운다() throws Exception {
    ClosedOffice own = closedOffice();
    try (OverlappingPurge overlap = overlapping(true, 4)) {
      var response = server(overlap, clock).execute(operator.id(), own.queueId(), session());

      assertThat(response.storageResult()).isEqualTo("SUCCESS");
      assertThat(response.fileResult()).isEqualTo("SUCCESS");
      assertThat(storage.find(own.fileKey())).isEmpty();
      assertThat(storage.find(overlap.other.fileKey())).isEmpty();
    }
  }

  @Test
  void 다른_사무소의_긴_파기가_보류_잠금을_쥐어도_되돌아간_파기의_실패를_기록한다() throws Exception {
    try (OverlappingPurge overlap = overlapping(false, 4)) {
      var response = server(overlap, clock).execute(operator.id(), queueId, session());

      assertThat(response.storageResult()).isEqualTo("FAILED");
      assertThat(personalDataLeft()).isTrue();
      assertThat(storage.find(exportKey)).isPresent();
      assertThat(queue()).containsEntry("storage_result", "FAILED");
      assertThat(executedAudits()).isEqualTo(1);
    }
  }

  @Test
  void 다른_파기가_끝까지_비켜_주지_않으면_파일은_대기로_남기고_나중에_다시_실행해_지운다() throws Exception {
    try (OverlappingPurge overlap = overlapping(true, NEVER)) {
      var response =
          server(overlap, clock, Duration.ofSeconds(2)).execute(operator.id(), queueId, session());

      assertThat(overlap.otherStillRunning()).isTrue();
      assertThat(response.storageResult()).isEqualTo("SUCCESS");
      assertThat(response.temporaryExportResult()).isEqualTo("PENDING");
      assertPurgedAndRecorded(0);
      verify(storage, never()).delete(exportKey);
      assertThat(detail().get("holdReasons")).isEmpty();
    }
    finishFilesByRetry();
  }

  @Test
  void 다른_파기가_끝까지_비켜_주지_않아도_되돌아간_파기의_실패는_반드시_남긴다() throws Exception {
    try (OverlappingPurge overlap = overlapping(false, NEVER)) {
      var response =
          server(overlap, clock, Duration.ofSeconds(2)).execute(operator.id(), queueId, session());

      assertThat(overlap.otherStillRunning()).isTrue();
      assertThat(response.storageResult()).isEqualTo("FAILED");
      assertThat(personalDataLeft()).isTrue();
      assertThat(queue()).containsEntry("storage_result", "FAILED");
      assertThat(executedAudits()).isEqualTo(1);
    }
  }

  private Transactions afterCommit(boolean responseLost, boolean committed, Callable<?> between) {
    return new Transactions(transaction.getTransactionManager()) {
      @Override
      void commitPurge(TransactionStatus status) {
        if (committed) {
          delegate.commit(status);
        } else {
          delegate.rollback(status);
        }
        try {
          between.call();
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
        if (responseLost) {
          throw new TransactionSystemException("커밋 응답 유실");
        }
      }
    };
  }

  @Test
  void 되돌아간_뒤_다른_운영자가_미리보기로_건수를_고쳐도_실패를_기록한다() throws Exception {
    Transactions transactions = afterCommit(true, false, this::previewed);

    var response = server(transactions, clock).execute(operator.id(), queueId, session());

    assertThat(response.storageResult()).isEqualTo("FAILED");
    assertUntouched();
    assertThat(queue()).containsEntry("target_count", 2L).containsEntry("storage_result", "FAILED");
    assertThat(executedAudits()).isEqualTo(1);
  }

  @Test
  void 파일을_지우기_전에_다른_운영자가_실패로_검증했으면_그_검증_결과로_답한다() throws Exception {
    Transactions transactions =
        afterCommit(
            false,
            true,
            () -> {
              verifyExport("FAILED");
              return null;
            });

    var response = server(transactions, clock).execute(operator.id(), queueId, session());

    assertThat(response.result()).isEqualTo("FAILED");
    assertThat(response.temporaryExportResult()).isEqualTo("FAILED");
    assertThat(response.retryCount()).isZero();
    verify(storage, never()).delete(anyString());
  }

  private void answersWithOwnResultAfterRetryByAnother(boolean responseLost) throws Exception {
    Operator other = operator("다른담당", OperatorRole.PRIVACY);
    Transactions transactions =
        afterCommit(
            responseLost,
            true,
            () -> {
              verifyExport("FAILED");
              return execute(steppedUp(other)).andExpect(status().isAccepted());
            });

    var response = server(transactions, clock).execute(operator.id(), queueId, session());

    assertThat(response.result()).isNull();
    assertThat(response.storageResult()).isEqualTo("SUCCESS");
    assertThat(response.temporaryExportResult()).isEqualTo("PENDING");
    assertThat(response.retryCount()).isZero();
    assertThat(queue())
        .containsEntry("executed_by_operator_id", other.id())
        .containsEntry("temporary_export_result", "SUCCESS")
        .containsEntry("retry_count", 1);
    verify(storage, times(1)).delete(exportKey);
  }

  @Test
  void 파일을_지우기_전에_다른_운영자가_다시_실행했으면_남의_결과가_아니라_처음_실행의_결과로_답한다() throws Exception {
    answersWithOwnResultAfterRetryByAnother(false);
  }

  @Test
  void 커밋_응답을_잃은_사이_다른_운영자가_다시_실행했어도_처음_실행의_결과로_답한다() throws Exception {
    answersWithOwnResultAfterRetryByAnother(true);
  }
}
