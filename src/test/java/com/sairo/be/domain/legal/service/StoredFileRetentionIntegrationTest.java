package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.service.ImportFileReader;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.dto.request.OpsFileRetentionRequests.HoldRequest;
import com.sairo.be.domain.ops.dto.request.OpsFileRetentionRequests.ReleaseRequest;
import com.sairo.be.domain.ops.dto.request.OpsOfficeRevokeRequest;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.domain.ops.service.OperatorRegistrationReviewService;
import com.sairo.be.domain.ops.service.OpsFileRetentionService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockWaits;
import com.sairo.be.support.LockWaits.Lock;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.TestData;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class StoredFileRetentionIntegrationTest extends ImportIntegrationTestBase {

  @Autowired private StoredFileRetentionRepository repository;
  @Autowired private ObjectStorage objectStorage;
  @Autowired private TransactionTemplate transaction;
  @Autowired private JdbcClient jdbc;
  @Autowired private MailSender mailSender;
  @Autowired private Clock clock;
  @Autowired private OpsFileRetentionService opsService;
  @Autowired private ImportBatchRepository batchRepository;
  @Autowired private ImportFileReader fileReader;
  @Autowired private DeletionHoldService deletionHolds;
  @Autowired private OperatorRegistrationReviewService reviewService;
  @Autowired private JdbcConnectionDetails connectionDetails;
  @MockitoSpyBean private InMemoryObjectStorage storage;
  @MockitoSpyBean private OpsAuditLogRepository auditLog;

  private int sequence;

  @BeforeEach
  void seedRules() {
    for (String rule : List.of("OFFICE_REGISTRATION_EVIDENCE", "IMPORT_SOURCE_FILE")) {
      jdbcTemplate.update(
          "INSERT INTO legal_retention_rule (rule_code, data_group_label, retention_days,"
              + " anchor_event, basis_note, status, effective_from) VALUES (?, '시험', 30,"
              + " 'CLOSED_AT', '시험', 'ASSUMPTION', DATE '2000-01-01')",
          rule);
    }
  }

  private StoredFileRetentionService service(boolean deleteEnabled) {
    return new StoredFileRetentionService(
        repository, storage, transaction, jdbc, mailSender, clock, deleteEnabled, "");
  }

  private static final Lock HOLD_SCOPE = Lock.advisory("deletion-hold-scope");

  private StoredFileRetentionService tracked(Set<Integer> backends) {
    return startingEachTransactionWith(() -> backends.add(backend()));
  }

  private StoredFileRetentionService startingEachTransactionWith(Runnable first) {
    TransactionTemplate prepared =
        new TransactionTemplate(transaction.getTransactionManager()) {
          @Override
          public <T> T execute(TransactionCallback<T> action) {
            return super.execute(
                status -> {
                  first.run();
                  return action.doInTransaction(status);
                });
          }
        };
    return new StoredFileRetentionService(
        repository, storage, prepared, jdbc, mailSender, clock, true, "");
  }

  private int backend() {
    return jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
  }

  private long registration(long applicantId, int daysAgo, String... keys) {
    sequence++;
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
                + " registration_authority, real_estate_license_number,"
                + " business_registration_number, requested_office_name,"
                + " requested_representative_name, requested_representative_phone,"
                + " requested_address, applicant_registration_relation, rejection_reason,"
                + " reviewed_at) VALUES (?, 'REJECTED', 'INDIVIDUAL', '서울특별시 종로구', ?, ?,"
                + " '시험중개', '홍대표', '02-123-4567', '서울 종로구 1', 'REPRESENTATIVE', '시험',"
                + " now() - make_interval(days => ?)) RETURNING id",
            Long.class,
            applicantId,
            "LIC-" + sequence,
            String.format("%010d", 4_000_000_000L + sequence),
            daysAgo);
    String[] types = {"BROKERAGE_LICENSE", "BUSINESS_CERTIFICATE", "REPRESENTATIVE_QUALIFICATION"};
    for (int revisionNo = 1; revisionNo <= 2; revisionNo++) {
      long revisionId =
          jdbcTemplate.queryForObject(
              "INSERT INTO office_registration_revision (registration_id, revision_no,"
                  + " requested_office_name, requested_address) VALUES (?, ?, '시험중개',"
                  + " '서울 종로구 1') RETURNING id",
              Long.class,
              id,
              revisionNo);
      for (int i = 0; i < keys.length; i++) {
        jdbcTemplate.update(
            "INSERT INTO office_registration_evidence (revision_id, evidence_type, object_key)"
                + " VALUES (?, ?, ?)",
            revisionId,
            types[i],
            keys[i]);
      }
    }
    for (String key : keys) {
      objectStorage.put(key, "%PDF-1.4".getBytes(StandardCharsets.ISO_8859_1), "application/pdf");
    }
    return id;
  }

  private long applicant() {
    return appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()).getId();
  }

  private long importBatch(TestData.Staff owner, String key, int daysAgo, String status) {
    long id = insertExecutedBatch(owner, "src-" + (++sequence));
    objectStorage.put(key, "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8), "text/csv");
    jdbcTemplate.update(
        "UPDATE import_batch SET file_object_key = ?, status = ?, updated_at = now() -"
            + " make_interval(days => ?), executed_at = now() - make_interval(days => ?),"
            + " cancellable_until = now() - make_interval(days => ?) + interval '24 hours'"
            + " WHERE id = ?",
        key,
        status,
        daysAgo,
        daysAgo,
        daysAgo,
        id);
    return id;
  }

  private String retentionStatus(String type, long targetId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM stored_file_retention WHERE target_type = ? AND target_id = ?",
        String.class,
        type,
        targetId);
  }

  private long retentionId(String type, long targetId) {
    return jdbcTemplate.queryForObject(
        "SELECT id FROM stored_file_retention WHERE target_type = ? AND target_id = ?",
        Long.class,
        type,
        targetId);
  }

  private long events(long retentionId, String type) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM stored_file_retention_event WHERE retention_id = ? AND event_type"
            + " = ?",
        Long.class,
        retentionId,
        type);
  }

  @Test
  void 보관_기간이_지난_신청_증빙은_복사된_키까지_한_번씩_지우고_기록한다() {
    long id = registration(applicant(), 40, "reg/a.pdf", "reg/b.pdf", "reg/c.pdf");

    var result = service(true).sweep();

    assertThat(result.deleted()).isEqualTo(1);
    assertThat(objectStorage.find("reg/a.pdf")).isEmpty();
    assertThat(objectStorage.find("reg/b.pdf")).isEmpty();
    assertThat(objectStorage.find("reg/c.pdf")).isEmpty();
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("DELETED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT object_count FROM stored_file_retention WHERE target_id = ?",
                Integer.class,
                id))
        .isEqualTo(3);
    assertThat(events(retentionId("REGISTRATION_EVIDENCE", id), "DELETED")).isEqualTo(1);
  }

  @Test
  void 보관_기간_안이면_대상으로만_기록하고_지우지_않는다() {
    long id = registration(applicant(), 5, "reg/new.pdf");

    var result = service(true).sweep();

    assertThat(result.deleted()).isZero();
    assertThat(objectStorage.find("reg/new.pdf")).isPresent();
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("PENDING");
  }

  @Test
  void 규칙_일수를_줄여도_이미_기록된_대상의_기한은_당겨지지_않는다() {
    long id = registration(applicant(), 20, "reg/rule-change.pdf");
    service(true).sweep();
    jdbcTemplate.update(
        "UPDATE legal_retention_rule SET retention_days = 10 WHERE rule_code = ?",
        StoredFileRetentionRepository.REGISTRATION_RULE);

    var result = service(true).sweep();

    assertThat(result.deleted()).isZero();
    assertThat(objectStorage.find("reg/rule-change.pdf")).isPresent();
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("PENDING");
  }

  @Test
  void 자동_삭제_스위치가_꺼져_있으면_대상만_기록하고_지우지_않는다() {
    long id = registration(applicant(), 40, "reg/off.pdf");

    var result = service(false).sweep();

    assertThat(result.dryRun()).isEqualTo(1);
    assertThat(result.deleted()).isZero();
    assertThat(objectStorage.find("reg/off.pdf")).isPresent();
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("PENDING");

    assertThat(service(true).sweep().deleted()).isEqualTo(1);
    assertThat(objectStorage.find("reg/off.pdf")).isEmpty();
  }

  @Test
  void 같은_대상은_두_번_돌려도_한_번만_지운다() {
    registration(applicant(), 40, "reg/once.pdf");

    assertThat(service(true).sweep().deleted()).isEqualTo(1);
    var second = service(true).sweep();

    assertThat(second.deleted()).isZero();
    assertThat(second.due()).isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM stored_file_retention_event WHERE event_type = 'DELETED'",
                Long.class))
        .isEqualTo(1);
  }

  @Test
  void 보호_시각_이전에_만들어진_신청과_이전_원본은_기한이_지나도_대상에_올리지_않는다() {
    long registrationId = registration(applicant(), 40, "reg/legacy.pdf");
    jdbcTemplate.update(
        "UPDATE office_registration SET created_at = TIMESTAMPTZ '2000-01-01 00:00:00+00' WHERE id"
            + " = ?",
        registrationId);
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long batchId = importBatch(owner, "imp/legacy.csv", 40, "COMPLETED");
    jdbcTemplate.update(
        "UPDATE import_batch SET created_at = TIMESTAMPTZ '2000-01-01 00:00:00+00' WHERE id = ?",
        batchId);

    var result = service(true).sweep();

    assertThat(result.deleted()).isZero();
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM stored_file_retention", Long.class))
        .isZero();
    assertThat(objectStorage.find("reg/legacy.pdf")).isPresent();
    assertThat(objectStorage.find("imp/legacy.csv")).isPresent();
  }

  @Test
  void 다른_신청이_함께_쓰는_키는_지우지_않고_삭제_완료로_기록하지_않는다() {
    long applicant = applicant();
    long first = registration(applicant, 40, "reg/own.pdf", "reg/shared.pdf");
    long other = registration(applicant(), 5, "reg/shared.pdf");

    var result = service(true).sweep();

    assertThat(result.deleted()).isZero();
    assertThat(result.failed()).isEqualTo(1);
    assertThat(objectStorage.find("reg/own.pdf")).isEmpty();
    assertThat(objectStorage.find("reg/shared.pdf")).isPresent();
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", first)).isEqualTo("PENDING");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM stored_file_retention WHERE target_id = ?",
                String.class,
                first))
        .isEqualTo("SHARED_OBJECT_KEY");
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", other)).isEqualTo("PENDING");
  }

  @Test
  void 삭제된_원본이_있는_이전은_실행과_재시도_요청을_업무_오류로_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,홍길동,01012345678,a@b.co,메모");
    jdbcTemplate.update("UPDATE import_batch SET file_deleted_at = now() WHERE id = ?", batchId);

    com.sairo.be.support.ErrorResponseAssertions.assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + batchId + "/execute", "", cookie)),
        ErrorCode.IMPORT_FILE_DELETED);
  }

  @Test
  void 운영자가_보류한_대상은_지우지_않고_해제하면_지운다() {
    long id = registration(applicant(), 40, "reg/hold.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    long operatorId = operatorId();

    assertThat(
            repository.hold(
                retentionId,
                clock.instant().plusSeconds(86_400),
                "분쟁",
                operatorId,
                clock.instant()))
        .isEqualTo(1);
    assertThat(service(true).sweep().deleted()).isZero();
    assertThat(objectStorage.find("reg/hold.pdf")).isPresent();

    assertThat(repository.release(retentionId, operatorId, clock.instant())).isEqualTo(1);
    assertThat(service(true).sweep().deleted()).isEqualTo(1);
    assertThat(objectStorage.find("reg/hold.pdf")).isEmpty();
    assertThat(events(retentionId, "HELD")).isEqualTo(1);
    assertThat(events(retentionId, "RELEASED")).isEqualTo(1);
  }

  @Test
  void 삭제가_막_시작된_대상은_보류하지_못한다() {
    long id = registration(applicant(), 40, "reg/claimed.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    jdbcTemplate.update(
        "UPDATE stored_file_retention SET claimed_at = now() WHERE id = ?", retentionId);

    assertThat(
            repository.hold(
                retentionId,
                clock.instant().plusSeconds(86_400),
                "분쟁",
                operatorId(),
                clock.instant()))
        .isZero();
  }

  private MockHttpSession steppedUp() {
    MockHttpSession session = new MockHttpSession();
    session.setAttribute(
        OperatorStepUpState.STEP_UP_UNTIL_ATTRIBUTE, clock.instant().plusSeconds(300));
    return session;
  }

  private static void assertRejected(ThrowingCallable call, ErrorCode expected) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(expected));
  }

  @Test
  void 삭제가_먼저_착수하면_보류와_해제는_거절되고_삭제가_끝난다() {
    long id = registration(applicant(), 40, "reg/overlap.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    long operatorId = operatorId();
    doAnswer(
            call -> {
              assertRejected(
                  () ->
                      opsService.hold(
                          operatorId, retentionId, new HoldRequest("분쟁", 30, 0L), steppedUp()),
                  ErrorCode.INVALID_TRANSITION);
              assertRejected(
                  () ->
                      opsService.release(
                          operatorId, retentionId, new ReleaseRequest(null, 0L), steppedUp()),
                  ErrorCode.INVALID_TRANSITION);
              return call.callRealMethod();
            })
        .when(storage)
        .delete(anyString());

    assertThat(service(true).sweep().deleted()).isEqualTo(1);
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("DELETED");
    assertThat(events(retentionId, "HELD")).isZero();
  }

  @Test
  void 보류가_먼저_시작되면_끝나기_전에도_삭제는_착수하지_않는다() {
    long id = registration(applicant(), 40, "reg/hold-first.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    long operatorId = operatorId();
    transaction.executeWithoutResult(
        status -> {
          opsService.hold(operatorId, retentionId, new HoldRequest("분쟁", 30, 0L), steppedUp());
          assertThat(processElsewhere(retentionId))
              .isEqualTo(StoredFileRetentionService.Outcome.SKIPPED);
        });
    assertThat(service(true).process(retentionId, clock.instant()))
        .isEqualTo(StoredFileRetentionService.Outcome.SKIPPED);
    assertThat(objectStorage.find("reg/hold-first.pdf")).isPresent();
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("PENDING");
  }

  @Test
  void 해제가_끝나기_전의_정기_삭제는_기다렸다가_해제가_끝난_뒤에만_지운다() throws Exception {
    long id = registration(applicant(), 40, "reg/release-sweep.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    long operatorId = operatorId();
    long version =
        opsService
            .hold(operatorId, retentionId, new HoldRequest("분쟁", 30, null), steppedUp())
            .holdVersion();
    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<StoredFileRetentionService.SweepResult> sweep =
          transaction.execute(
              status -> {
                opsService.release(
                    operatorId, retentionId, new ReleaseRequest("끝", version), steppedUp());
                Set<Integer> backends = ConcurrentHashMap.newKeySet();
                var running = pool.submit(() -> tracked(backends).sweep());
                int waiting =
                    LockWaits.awaitWaiter(
                        jdbcTemplate, running, Lock.row("stored_file_retention", retentionId));
                assertThat(backends).contains(waiting);
                assertThat(objectStorage.find("reg/release-sweep.pdf")).isPresent();
                return running;
              });
      assertThat(sweep.get(60, TimeUnit.SECONDS).deleted()).isEqualTo(1);
    }
    assertThat(objectStorage.find("reg/release-sweep.pdf")).isEmpty();
  }

  @Test
  void 해제가_끝나기_전의_삭제는_착수하지_않고_해제가_끝난_뒤에만_지운다() {
    long id = registration(applicant(), 40, "reg/release-first.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    long operatorId = operatorId();
    long version =
        opsService
            .hold(operatorId, retentionId, new HoldRequest("분쟁", 30, null), steppedUp())
            .holdVersion();
    transaction.executeWithoutResult(
        status -> {
          opsService.release(
              operatorId, retentionId, new ReleaseRequest("끝", version), steppedUp());
          assertThat(processElsewhere(retentionId))
              .isEqualTo(StoredFileRetentionService.Outcome.SKIPPED);
          assertThat(objectStorage.find("reg/release-first.pdf")).isPresent();
        });
    assertThat(service(true).process(retentionId, clock.instant()))
        .isEqualTo(StoredFileRetentionService.Outcome.DELETED);
    assertThat(objectStorage.find("reg/release-first.pdf")).isEmpty();
  }

  private StoredFileRetentionService.Outcome processElsewhere(long retentionId) {
    try (var pool = Executors.newSingleThreadExecutor()) {
      var impatient =
          startingEachTransactionWith(() -> jdbcTemplate.execute("SET LOCAL lock_timeout = '5s'"));
      return pool.submit(() -> impatient.process(retentionId, clock.instant()))
          .get(60, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void 사무소_보류가_먼저_시작되면_삭제는_기다렸다가_건너뛴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long batchId = importBatch(owner, "imp/hold-scope.csv", 40, "COMPLETED");
    service(false).sweep();
    long retentionId = retentionId("IMPORT_SOURCE_FILE", batchId);
    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<StoredFileRetentionService.Outcome> deletion =
          transaction.execute(
              status -> {
                HOLD_SCOPE.hold(jdbcTemplate);
                Set<Integer> backends = ConcurrentHashMap.newKeySet();
                var running =
                    pool.submit(() -> tracked(backends).process(retentionId, clock.instant()));
                int waiting = LockWaits.awaitWaiter(jdbcTemplate, running, HOLD_SCOPE);
                assertThat(backends).contains(waiting);
                officeHold(owner.office().getId());
                return running;
              });
      assertThat(deletion.get(60, TimeUnit.SECONDS))
          .isEqualTo(StoredFileRetentionService.Outcome.SKIPPED);
    }
    assertThat(objectStorage.find("imp/hold-scope.csv")).isPresent();
  }

  private void officeHold(long officeId) {
    jdbcTemplate.update(
        "INSERT INTO deletion_queue (target_type, target_id, office_id, reason, scheduled_at,"
            + " result, exclusion_reason, hold_approved_by_operator_id, hold_expires_at,"
            + " exclusion_reviewed_at) VALUES ('OFFICE_DATA', ?, ?, '분쟁', now(), 'EXCLUDED',"
            + " '분쟁', ?, now() + interval '30 days', now())",
        officeId,
        officeId,
        operatorId());
  }

  @Test
  void 예전_화면의_해제는_새_보류를_풀지_못해_원본이_지워지지_않는다() {
    long id = registration(applicant(), 40, "reg/stale.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    long operatorId = operatorId();
    long seen =
        opsService
            .hold(operatorId, retentionId, new HoldRequest("분쟁", 30, null), steppedUp())
            .holdVersion();
    opsService.hold(operatorId, retentionId, new HoldRequest("소송", 30, seen), steppedUp());

    assertRejected(
        () ->
            opsService.release(operatorId, retentionId, new ReleaseRequest("끝", seen), steppedUp()),
        ErrorCode.VERSION_CONFLICT);
    assertThat(service(true).sweep().deleted()).isZero();
    assertThat(objectStorage.find("reg/stale.pdf")).isPresent();
  }

  private long heldTarget(String key) {
    long id = registration(applicant(), 40, key);
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    opsService.hold(operatorId(), retentionId, new HoldRequest("분쟁", 30, null), steppedUp());
    return retentionId;
  }

  private String heldReason(long retentionId) {
    return jdbcTemplate.queryForObject(
        "SELECT hold_reason FROM stored_file_retention WHERE id = ?", String.class, retentionId);
  }

  private long auditRows() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM ops_audit_log WHERE action_type LIKE 'FILE_RETENTION_%'", Long.class);
  }

  private void assertRejectedAfterWaiting(
      Runnable whileHoldingLock, Runnable request, ErrorCode expected) throws Exception {
    assertRejectedAfterWaiting(HOLD_SCOPE, whileHoldingLock, request, expected);
  }

  private void assertRejectedWhileAccountIsLocked(
      long operatorId, Runnable whileHoldingLock, Runnable request, ErrorCode expected)
      throws Exception {
    assertRejectedAfterWaiting(
        Lock.row("operator_account", operatorId), whileHoldingLock, request, expected);
  }

  private void assertRejectedAfterWaiting(
      Lock lock, Runnable whileHoldingLock, Runnable request, ErrorCode expected) throws Exception {
    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<?> waiting =
          transaction.execute(
              status -> {
                lock.hold(jdbcTemplate);
                AtomicInteger backend = new AtomicInteger();
                var running =
                    pool.submit(
                        () ->
                            transaction.executeWithoutResult(
                                joined -> {
                                  backend.set(backend());
                                  request.run();
                                }));
                assertThat(LockWaits.awaitWaiter(jdbcTemplate, running, lock))
                    .isEqualTo(backend.get());
                whileHoldingLock.run();
                return running;
              });
      assertThatThrownBy(() -> waiting.get(60, TimeUnit.SECONDS))
          .cause()
          .isInstanceOfSatisfying(
              BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(expected));
    }
  }

  @Test
  void 버전_없는_해제와_보류도_잠금을_기다리는_사이_바뀐_보류를_건드리지_않는다() throws Exception {
    long retentionId = heldTarget("reg/versionless.pdf");
    long operatorId = operatorId();
    Runnable extend =
        () ->
            opsService.hold(operatorId, retentionId, new HoldRequest("소송", 60, null), steppedUp());

    assertRejectedAfterWaiting(
        extend,
        () -> opsService.release(operatorId, retentionId, null, steppedUp()),
        ErrorCode.VERSION_CONFLICT);
    assertThat(heldReason(retentionId)).isEqualTo("소송");
    assertRejectedAfterWaiting(
        extend,
        () ->
            opsService.hold(operatorId, retentionId, new HoldRequest("덮어쓰기", 1, null), steppedUp()),
        ErrorCode.VERSION_CONFLICT);

    assertThat(heldReason(retentionId)).isEqualTo("소송");
    assertThat(events(retentionId, "HELD")).isEqualTo(3);
    assertThat(events(retentionId, "RELEASED")).isZero();
    assertThat(auditRows()).isEqualTo(3);
    assertThat(service(true).sweep().deleted()).isZero();
    assertThat(objectStorage.find("reg/versionless.pdf")).isPresent();
  }

  @Test
  void 잠금을_기다리는_사이_재인증이_만료되면_보류와_해제를_하지_않는다() throws Exception {
    long retentionId = heldTarget("reg/expired.pdf");
    long operatorId = operatorId();
    MockHttpSession session = steppedUp();
    Runnable expire =
        () ->
            session.setAttribute(
                OperatorStepUpState.STEP_UP_UNTIL_ATTRIBUTE, clock.instant().minusSeconds(1));

    assertRejectedAfterWaiting(
        expire,
        () -> opsService.release(operatorId, retentionId, null, session),
        ErrorCode.STEP_UP_REQUIRED);
    session.setAttribute(
        OperatorStepUpState.STEP_UP_UNTIL_ATTRIBUTE, clock.instant().plusSeconds(300));
    assertRejectedAfterWaiting(
        expire,
        () -> opsService.hold(operatorId, retentionId, new HoldRequest("덮어쓰기", 1, null), session),
        ErrorCode.STEP_UP_REQUIRED);

    assertThat(heldReason(retentionId)).isEqualTo("분쟁");
    assertThat(auditRows()).isEqualTo(1);
  }

  @Test
  void 잠금을_기다리는_사이_개인정보담당_권한을_잃으면_보류와_해제를_하지_않는다() throws Exception {
    long retentionId = heldTarget("reg/role-lost.pdf");
    long unassigned = operatorId();
    long suspended = operatorId();

    assertRejectedAfterWaiting(
        () ->
            jdbcTemplate.update(
                "DELETE FROM operator_role_assignment WHERE operator_account_id = ?", unassigned),
        () -> opsService.release(unassigned, retentionId, null, steppedUp()),
        ErrorCode.FORBIDDEN);
    assertRejectedWhileAccountIsLocked(
        suspended,
        () ->
            jdbcTemplate.update(
                "UPDATE operator_account SET status = 'DISABLED' WHERE id = ?", suspended),
        () -> opsService.release(suspended, retentionId, null, steppedUp()),
        ErrorCode.FORBIDDEN);

    assertThat(heldReason(retentionId)).isEqualTo("분쟁");
    assertThat(auditRows()).isEqualTo(1);
  }

  @Test
  void 권한_회수가_계정을_잠근_동안의_보류와_해제는_회수가_끝난_뒤_거절된다() throws Exception {
    long retentionId = heldTarget("reg/account-lock.pdf");
    long unassigned = operatorId();
    long suspended = operatorId();
    long expiring = operatorId();
    MockHttpSession session = steppedUp();

    assertRejectedWhileAccountIsLocked(
        unassigned,
        () ->
            jdbcTemplate.update(
                "DELETE FROM operator_role_assignment WHERE operator_account_id = ?", unassigned),
        () -> opsService.release(unassigned, retentionId, null, steppedUp()),
        ErrorCode.FORBIDDEN);
    assertRejectedWhileAccountIsLocked(
        suspended,
        () ->
            jdbcTemplate.update(
                "UPDATE operator_account SET status = 'DISABLED' WHERE id = ?", suspended),
        () ->
            opsService.hold(suspended, retentionId, new HoldRequest("덮어쓰기", 1, null), steppedUp()),
        ErrorCode.FORBIDDEN);
    assertRejectedWhileAccountIsLocked(
        expiring,
        () ->
            session.setAttribute(
                OperatorStepUpState.STEP_UP_UNTIL_ATTRIBUTE, clock.instant().minusSeconds(1)),
        () -> opsService.hold(expiring, retentionId, new HoldRequest("덮어쓰기", 1, null), session),
        ErrorCode.STEP_UP_REQUIRED);

    assertThat(heldReason(retentionId)).isEqualTo("분쟁");
    assertThat(auditRows()).isEqualTo(1);
  }

  private StoredFileRetentionService.Outcome deleteWhilePaused(
      long retentionId, ThrowingCallable whilePaused) throws Exception {
    CountDownLatch paused = new CountDownLatch(1);
    CountDownLatch resume = new CountDownLatch(1);
    doAnswer(
            call -> {
              paused.countDown();
              assertThat(resume.await(60, TimeUnit.SECONDS)).isTrue();
              return call.callRealMethod();
            })
        .when(storage)
        .delete(anyString());
    try (var pool = Executors.newSingleThreadExecutor()) {
      var deletion = pool.submit(() -> service(true).process(retentionId, clock.instant()));
      try {
        assertThat(paused.await(60, TimeUnit.SECONDS)).isTrue();
        whilePaused.call();
      } catch (Throwable e) {
        throw new AssertionError(e);
      } finally {
        resume.countDown();
      }
      return deletion.get(60, TimeUnit.SECONDS);
    }
  }

  @Test
  void 마지막_확인_뒤_멈춘_삭제가_살아_있으면_30분이_지나도_보류하지_않는다() throws Exception {
    long id = registration(applicant(), 40, "reg/paused.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    long operatorId = operatorId();

    deleteWhilePaused(
        retentionId,
        () -> {
          interruptedDeletion(retentionId);
          assertThat(objectStorage.find("reg/paused.pdf")).isPresent();
          assertRejected(
              () ->
                  opsService.hold(
                      operatorId, retentionId, new HoldRequest("분쟁", 30, null), steppedUp()),
              ErrorCode.INVALID_TRANSITION);
          assertThat(service(true).process(retentionId, clock.instant()))
              .isEqualTo(StoredFileRetentionService.Outcome.SKIPPED);
        });

    assertThat(objectStorage.find("reg/paused.pdf")).isEmpty();
    assertThat(heldReason(retentionId)).isNull();
    assertThat(events(retentionId, "HELD")).isZero();
  }

  @Test
  void 보류가_만료돼_삭제가_진행_중이면_해제도_거절한다() throws Exception {
    long retentionId = heldTarget("reg/release-paused.pdf");
    long operatorId = operatorId();
    jdbcTemplate.update(
        "UPDATE stored_file_retention SET hold_until = now() - interval '1 minute' WHERE id = ?",
        retentionId);
    ThrowingCallable release = () -> opsService.release(operatorId, retentionId, null, steppedUp());

    deleteWhilePaused(
        retentionId,
        () -> {
          assertRejected(release, ErrorCode.INVALID_TRANSITION);
          interruptedDeletion(retentionId);
          assertRejected(release, ErrorCode.INVALID_TRANSITION);
        });

    assertThat(objectStorage.find("reg/release-paused.pdf")).isEmpty();
    assertThat(events(retentionId, "RELEASED")).isZero();
    assertThat(auditRows()).isEqualTo(1);
  }

  @Test
  void 보류와_해제의_파일_잠금은_업무_연결이_잡고_따로_연결하지_않는다() {
    long id = registration(applicant(), 40, "reg/same-connection.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    List<List<Boolean>> holders = new ArrayList<>();
    doAnswer(
            call -> {
              holders.add(
                  jdbcTemplate.queryForList(
                      "SELECT pid = pg_backend_pid() FROM pg_locks WHERE locktype = 'advisory' AND"
                          + " granted AND "
                          + LockWaits.ADVISORY_KEY,
                      Boolean.class,
                      "stored-file-deletion:" + retentionId));
              return call.callRealMethod();
            })
        .when(auditLog)
        .insert(anyLong(), anyString(), anyString(), anyLong(), anyString(), any());

    opsService.hold(operatorId(), retentionId, new HoldRequest("분쟁", 30, null), steppedUp());
    opsService.release(operatorId(), retentionId, null, steppedUp());

    assertThat(holders).containsExactly(List.of(true), List.of(true));
  }

  @Test
  void 삭제_전용_연결은_한_번에_하나만_연다() throws Exception {
    long first = registration(applicant(), 40, "reg/slot-first.pdf");
    long second = registration(applicant(), 40, "reg/slot-second.pdf");
    service(false).sweep();
    long firstId = retentionId("REGISTRATION_EVIDENCE", first);
    long secondId = retentionId("REGISTRATION_EVIDENCE", second);

    assertThat(
            deleteWhilePaused(
                firstId,
                () ->
                    assertThat(service(true).process(secondId, clock.instant()))
                        .isEqualTo(StoredFileRetentionService.Outcome.SKIPPED)))
        .isEqualTo(StoredFileRetentionService.Outcome.DELETED);

    assertThat(objectStorage.find("reg/slot-second.pdf")).isPresent();
    assertThat(service(true).process(secondId, clock.instant()))
        .isEqualTo(StoredFileRetentionService.Outcome.DELETED);
  }

  private static final String FULL_ROLE = "stored_file_lease_full";
  private static final String LEASE_ALERT = "[파일보관] 삭제 연결 확보 실패";

  private final AtomicInteger leaseAttempts = new AtomicInteger();

  private void whileConnectionsAreFull(Consumer<StoredFileRetentionService> work) {
    jdbcTemplate.execute("CREATE ROLE " + FULL_ROLE + " LOGIN PASSWORD 'full' CONNECTION LIMIT 0");
    try {
      JdbcConnectionDetails full =
          new JdbcConnectionDetails() {
            @Override
            public String getUsername() {
              return FULL_ROLE;
            }

            @Override
            public String getPassword() {
              return "full";
            }

            @Override
            public String getJdbcUrl() {
              leaseAttempts.incrementAndGet();
              return connectionDetails.getJdbcUrl();
            }
          };
      work.accept(
          new StoredFileRetentionService(
              new StoredFileRetentionRepository(jdbc, full),
              storage,
              transaction,
              jdbc,
              mailSender,
              clock,
              true,
              ""));
    } finally {
      jdbcTemplate.execute("DROP ROLE " + FULL_ROLE);
    }
  }

  private long leaseAlerts(String status) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM incident_log WHERE title = ? AND status = ?",
        Long.class,
        LEASE_ALERT,
        status);
  }

  @Test
  void 접속_한도가_차서_삭제_연결을_얻지_못하면_시도로_세지_않고_다음_회차에_지운다() {
    registration(applicant(), 40, "reg/full-a.pdf");
    registration(applicant(), 40, "reg/full-b.pdf");

    whileConnectionsAreFull(
        full -> {
          var result = full.sweep();
          assertThat(result.due()).isEqualTo(2);
          assertThat(result.failed()).isZero();
        });

    assertThat(leaseAttempts).hasValue(1);

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT attempt_count FROM stored_file_retention WHERE last_attempt_at IS NULL AND"
                    + " claimed_at IS NULL AND last_error_code IS NULL",
                Integer.class))
        .containsExactly(0, 0);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM stored_file_retention_event WHERE event_type = 'FAILED'",
                Long.class))
        .isZero();
    verify(storage, never()).delete(anyString());

    assertThat(service(true).sweep().deleted()).isEqualTo(2);
  }

  @Test
  void 삭제_연결을_세_회차_내리_얻지_못하면_장애로_알리고_얻으면_닫는다() {
    registration(applicant(), 40, "reg/full-alert.pdf");

    whileConnectionsAreFull(
        full -> {
          full.sweep();
          full.sweep();
          assertThat(leaseAlerts("DETECTED")).isZero();
          full.sweep();
          full.sweep();
          assertThat(leaseAlerts("DETECTED")).isEqualTo(1);
        });

    assertThat(service(true).sweep().deleted()).isEqualTo(1);
    assertThat(leaseAlerts("DETECTED")).isZero();
    assertThat(leaseAlerts("RECOVERED")).isEqualTo(1);

    registration(applicant(), 40, "reg/full-again.pdf");
    whileConnectionsAreFull(StoredFileRetentionService::sweep);
    assertThat(leaseAlerts("DETECTED")).isZero();
  }

  private void openLeaseAlert() {
    whileConnectionsAreFull(
        full -> {
          for (int i = 0; i < StoredFileRetentionService.LEASE_MISS_ALERT_AFTER; i++) {
            full.sweep();
          }
        });
    assertThat(leaseAlerts("DETECTED")).isEqualTo(1);
  }

  @Test
  void 지울_파일이_모두_보류돼_연결을_시도하지_않은_회차는_삭제_연결_장애를_닫지_않는다() {
    long target = registration(applicant(), 40, "reg/full-held.pdf");
    openLeaseAlert();
    long id = retentionId("REGISTRATION_EVIDENCE", target);
    opsService.hold(operatorId(), id, new HoldRequest("분쟁", 30, null), steppedUp());

    assertThat(service(true).sweep().due()).isZero();

    assertThat(leaseAlerts("DETECTED")).isEqualTo(1);
    jdbcTemplate.update(
        "UPDATE stored_file_retention SET hold_until = now() - interval '1 minute' WHERE id = ?",
        id);
    assertThat(service(true).sweep().deleted()).isEqualTo(1);
    assertThat(leaseAlerts("DETECTED")).isZero();
  }

  @Test
  void 자동_삭제가_꺼졌거나_다른_삭제가_자리를_쓰는_회차는_삭제_연결_장애를_닫지_않는다() {
    registration(applicant(), 40, "reg/full-busy.pdf");
    openLeaseAlert();

    assertThat(service(false).sweep().dryRun()).isEqualTo(1);
    assertThat(leaseAlerts("DETECTED")).isEqualTo(1);

    try (var busy = StoredFileDeletionLease.tryOpen(connectionDetails, 0L).lease()) {
      assertThat(busy).isNotNull();
      assertThat(service(true).sweep().deleted()).isZero();
    }
    assertThat(leaseAlerts("DETECTED")).isEqualTo(1);
  }

  @Test
  void 연결은_됐지만_다른_연결이_그_파일을_지우는_중인_회차는_삭제_연결_장애를_닫는다() {
    long target = registration(applicant(), 40, "reg/full-locked.pdf");
    openLeaseAlert();
    long id = retentionId("REGISTRATION_EVIDENCE", target);

    transaction.executeWithoutResult(
        status -> {
          Lock.advisory(StoredFileDeletionLease.FILE_KEY + id).hold(jdbcTemplate);
          assertThat(sweepElsewhere().deleted()).isZero();
        });

    assertThat(leaseAlerts("DETECTED")).isZero();
    assertThat(leaseAlerts("RECOVERED")).isEqualTo(1);
  }

  private StoredFileRetentionService.SweepResult sweepElsewhere() {
    return CompletableFuture.supplyAsync(() -> service(true).sweep()).join();
  }

  @Test
  void 착수한_뒤_오래_멈췄다가_깨어난_삭제는_저장소에_요청을_보내지_않는다() {
    long id = registration(applicant(), 40, "reg/late.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    AtomicReference<Duration> paused = new AtomicReference<>(Duration.ZERO);
    Clock shifted =
        new Clock() {
          @Override
          public ZoneId getZone() {
            return clock.getZone();
          }

          @Override
          public Clock withZone(ZoneId zone) {
            return clock.withZone(zone);
          }

          @Override
          public Instant instant() {
            return clock.instant().plus(paused.get());
          }
        };
    TransactionTemplate pausing =
        new TransactionTemplate(transaction.getTransactionManager()) {
          @Override
          public <T> T execute(TransactionCallback<T> action) {
            T result = super.execute(action);
            paused.set(Duration.ofMinutes(16));
            return result;
          }
        };

    assertThat(
            new StoredFileRetentionService(
                    repository, storage, pausing, jdbc, mailSender, shifted, true, "")
                .process(retentionId, clock.instant()))
        .isEqualTo(StoredFileRetentionService.Outcome.FAILED);

    verify(storage, never()).delete(anyString());
    assertThat(objectStorage.find("reg/late.pdf")).isPresent();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM stored_file_retention WHERE id = ? AND claimed_at IS"
                    + " NULL",
                String.class,
                retentionId))
        .isEqualTo("DELETE_TIME_BUDGET_EXCEEDED");
  }

  @Test
  void 멈춘_삭제가_살아_있으면_사무소_파기_보류도_30분이_지났다고_받지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long batchId = importBatch(owner, "imp/paused.csv", 40, "COMPLETED");
    service(false).sweep();
    long retentionId = retentionId("IMPORT_SOURCE_FILE", batchId);
    assertThat(officeDeletionInFlight(officeId)).isFalse();

    deleteWhilePaused(
        retentionId,
        () -> {
          interruptedDeletion(retentionId);
          assertThat(officeDeletionInFlight(officeId)).isTrue();
        });

    assertThat(officeDeletionInFlight(officeId)).isFalse();
  }

  private long approvedOffice(long registrationId) {
    long officeId = newStaff(OfficeMembershipRole.OWNER).office().getId();
    jdbcTemplate.update(
        "UPDATE office_registration SET status = 'APPROVED', rejection_reason = NULL,"
            + " resulting_office_id = ? WHERE id = ?",
        officeId,
        registrationId);
    return officeId;
  }

  @Test
  void 멈춘_삭제가_살아_있으면_30분이_지나도_사무소_인증을_회수하지_않는다() throws Exception {
    long id = registration(applicant(), 40, "reg/revoke-paused.pdf");
    long officeId = approvedOffice(id);
    long operatorId = operatorId();
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);

    deleteWhilePaused(
        retentionId,
        () -> {
          interruptedDeletion(retentionId);
          assertRejected(
              () ->
                  reviewService.revokeOffice(
                      operatorId, officeId, new OpsOfficeRevokeRequest("허위 서류")),
              ErrorCode.INVALID_TRANSITION);
        });

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_registration WHERE id = ?", String.class, id))
        .isEqualTo("APPROVED");
  }

  private boolean officeDeletionInFlight(long officeId) {
    return transaction.execute(status -> deletionHolds.fileDeletionInFlight(officeId));
  }

  @Test
  void 삭제_작업의_잠금_연결이_끊기면_남은_원본은_지우지_않고_확인_필요로_남긴다() {
    long id = registration(applicant(), 40, "reg/cut-a.pdf", "reg/cut-b.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    doAnswer(
            call -> {
              jdbcTemplate.queryForList(
                  "SELECT pg_terminate_backend(pid)::text FROM pg_locks WHERE locktype = 'advisory'"
                      + " AND granted AND "
                      + LockWaits.ADVISORY_KEY,
                  String.class,
                  "stored-file-deletion:" + retentionId);
              return call.callRealMethod();
            })
        .when(storage)
        .delete(anyString());

    assertThat(service(true).process(retentionId, clock.instant()))
        .isEqualTo(StoredFileRetentionService.Outcome.FAILED);

    assertThat(objectStorage.find("reg/cut-a.pdf")).isEmpty();
    assertThat(objectStorage.find("reg/cut-b.pdf")).isPresent();
    assertRejected(
        () ->
            opsService.hold(
                operatorId(), retentionId, new HoldRequest("분쟁", 30, null), steppedUp()),
        ErrorCode.INVALID_TRANSITION);
    assertThat(heldReason(retentionId)).isNull();
  }

  @Test
  void 공유_파일_때문에_일부만_지운_대상은_원본이_모두_있지_않으면_보류하지_않는다() {
    long first = registration(applicant(), 40, "reg/part-own.pdf", "reg/part-shared.pdf");
    registration(applicant(), 5, "reg/part-shared.pdf");
    assertThat(service(true).sweep().failed()).isEqualTo(1);
    long retentionId = retentionId("REGISTRATION_EVIDENCE", first);
    long operatorId = operatorId();
    ThrowingCallable hold =
        () ->
            opsService.hold(operatorId, retentionId, new HoldRequest("분쟁", 30, null), steppedUp());

    assertRejected(hold, ErrorCode.INVALID_TRANSITION);
    objectStorage.put("reg/part-own.pdf", new byte[] {1}, "application/pdf");
    storage.delete("reg/part-shared.pdf");
    assertRejected(hold, ErrorCode.INVALID_TRANSITION);

    assertThat(heldReason(retentionId)).isNull();
    assertThat(events(retentionId, "HELD")).isZero();
  }

  @Test
  void 삭제에_실패했어도_원본이_모두_있으면_보류하고_다음_보류도_다시_확인한다() throws Throwable {
    long id = registration(applicant(), 40, "reg/tried.pdf");
    doThrow(new IllegalStateException("S3_DOWN")).when(storage).delete(anyString());
    assertThat(service(true).sweep().failed()).isEqualTo(1);
    org.mockito.Mockito.reset(storage);
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    long operatorId = operatorId();
    interruptedDeletion(retentionId);
    ThrowingCallable hold =
        () ->
            opsService.hold(operatorId, retentionId, new HoldRequest("분쟁", 30, null), steppedUp());

    hold.call();
    assertThat(heldReason(retentionId)).isEqualTo("분쟁");
    storage.delete("reg/tried.pdf");
    assertRejected(hold, ErrorCode.INVALID_TRANSITION);

    assertThat(events(retentionId, "HELD")).isEqualTo(1);
  }

  private void interruptedDeletion(long retentionId) {
    jdbcTemplate.update(
        "UPDATE stored_file_retention SET claimed_at = now() - interval '31 minutes' WHERE id = ?",
        retentionId);
  }

  @Test
  void 삭제_착수_기록이_남고_원본이_사라졌거나_확인되지_않으면_보류하지_않는다() {
    long id = registration(applicant(), 40, "reg/half-a.pdf", "reg/half-b.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    long operatorId = operatorId();
    interruptedDeletion(retentionId);
    ThrowingCallable hold =
        () ->
            opsService.hold(operatorId, retentionId, new HoldRequest("분쟁", 30, null), steppedUp());

    doThrow(new IllegalStateException("S3_DOWN")).when(storage).exists(anyString());
    assertRejected(hold, ErrorCode.SERVICE_UNAVAILABLE);
    org.mockito.Mockito.reset(storage);
    storage.delete("reg/half-b.pdf");
    assertRejected(hold, ErrorCode.INVALID_TRANSITION);

    assertThat(heldReason(retentionId)).isNull();
    assertThat(auditRows()).isZero();
    assertThat(events(retentionId, "HELD")).isZero();
    assertThat(service(true).sweep().deleted()).isEqualTo(1);
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("DELETED");
  }

  @Test
  void 삭제_착수_기록이_남았어도_원본이_모두_있으면_보류하고_착수_기록을_지운다() {
    long id = registration(applicant(), 40, "reg/intact.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    interruptedDeletion(retentionId);

    opsService.hold(operatorId(), retentionId, new HoldRequest("분쟁", 30, null), steppedUp());

    assertThat(heldReason(retentionId)).isEqualTo("분쟁");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT claimed_at IS NULL FROM stored_file_retention WHERE id = ?",
                Boolean.class,
                retentionId))
        .isTrue();
    assertThat(service(true).sweep().deleted()).isZero();
    assertThat(objectStorage.find("reg/intact.pdf")).isPresent();
  }

  @Test
  void 원본을_확인한_뒤_삭제가_다시_착수되면_보류하지_않는다() {
    long id = registration(applicant(), 40, "reg/reclaimed.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    interruptedDeletion(retentionId);
    doAnswer(
            call -> {
              Object found = call.callRealMethod();
              jdbcTemplate.update(
                  "UPDATE stored_file_retention SET claimed_at = clock_timestamp() WHERE id = ?",
                  retentionId);
              return found;
            })
        .when(storage)
        .exists(anyString());

    assertRejected(
        () ->
            opsService.hold(
                operatorId(), retentionId, new HoldRequest("분쟁", 30, null), steppedUp()),
        ErrorCode.INVALID_TRANSITION);
    assertThat(heldReason(retentionId)).isNull();
  }

  @Test
  void 감사_기록을_저장하지_못하면_보류와_해제도_전부_되돌린다() {
    long retentionId = heldTarget("reg/audit-fail.pdf");
    long operatorId = operatorId();
    doThrow(new IllegalStateException("AUDIT_DOWN"))
        .when(auditLog)
        .insert(anyLong(), anyString(), anyString(), anyLong(), anyString(), any());

    assertThatThrownBy(() -> opsService.release(operatorId, retentionId, null, steppedUp()))
        .hasMessage("AUDIT_DOWN");
    assertThatThrownBy(
            () ->
                opsService.hold(
                    operatorId, retentionId, new HoldRequest("덮어쓰기", 1, null), steppedUp()))
        .hasMessage("AUDIT_DOWN");

    assertThat(heldReason(retentionId)).isEqualTo("분쟁");
    assertThat(events(retentionId, "HELD")).isEqualTo(1);
    assertThat(events(retentionId, "RELEASED")).isZero();
    assertThat(auditRows()).isEqualTo(1);
  }

  @Test
  void 착수_표시는_착수한_실행만_이어받을_수_있고_다른_실행에는_보이지_않는다() {
    long id = registration(applicant(), 40, "reg/token.pdf");
    service(false).sweep();
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    var item = repository.lockDue(retentionId, clock.instant()).orElseThrow();

    var token = repository.claim(item, clock.instant());

    assertThat(repository.lockClaimed(retentionId, token)).isPresent();
    assertThat(repository.lockClaimed(retentionId, new java.sql.Timestamp(token.getTime() - 1)))
        .isEmpty();
    assertThat(repository.lockDue(retentionId, clock.instant())).isEmpty();
    assertThat(repository.findDueIds(clock.instant(), 10)).doesNotContain(retentionId);
    assertThat(repository.claimStillValid(retentionId, token)).isTrue();

    jdbcTemplate.update(
        "UPDATE stored_file_retention SET claimed_at = claimed_at - interval '25 minutes' WHERE id"
            + " = ?",
        retentionId);
    var oldToken =
        jdbcTemplate.queryForObject(
            "SELECT claimed_at FROM stored_file_retention WHERE id = ?",
            java.sql.Timestamp.class,
            retentionId);
    assertThat(repository.claimStillValid(retentionId, oldToken)).isFalse();
  }

  @Test
  void 삭제가_실패하면_남기고_재시도하며_알림을_열었다가_복구로_닫는다() {
    long id = registration(applicant(), 40, "reg/fail.pdf");
    doThrow(new IllegalStateException("S3_DOWN")).when(storage).delete(anyString());

    var first = service(true).sweep();

    assertThat(first.failed()).isEqualTo(1);
    assertThat(objectStorage.find("reg/fail.pdf")).isPresent();
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("PENDING");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT attempt_count FROM stored_file_retention WHERE target_id = ?",
                Integer.class,
                id))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM incident_log WHERE title = ? AND status = 'DETECTED'",
                Long.class,
                StoredFileRetentionService.FAILURE_TITLE))
        .isEqualTo(1);

    org.mockito.Mockito.reset(storage);
    assertThat(service(true).sweep().deleted()).isZero();
    jdbcTemplate.update(
        "UPDATE stored_file_retention SET claimed_at = claimed_at - interval '31 minutes'"
            + " WHERE target_id = ?",
        id);
    var second = service(true).sweep();

    assertThat(second.deleted()).isEqualTo(1);
    assertThat(objectStorage.find("reg/fail.pdf")).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM incident_log WHERE title = ? AND status = 'RECOVERED'",
                Long.class,
                StoredFileRetentionService.FAILURE_TITLE))
        .isEqualTo(1);
  }

  @Test
  void 사무소_파기_보류가_있으면_그_사무소의_이전_원본은_지우지_않는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long batchId = importBatch(owner, "imp/office-hold.csv", 40, "COMPLETED");
    officeHold(owner.office().getId());

    var result = service(true).sweep();

    assertThat(result.deleted()).isZero();
    assertThat(objectStorage.find("imp/office-hold.csv")).isPresent();
    assertThat(retentionStatus("IMPORT_SOURCE_FILE", batchId)).isEqualTo("PENDING");
  }

  @Test
  void 객체가_삭제_뒤에도_남아_있으면_삭제로_기록하지_않는다() {
    long id = registration(applicant(), 40, "reg/stuck.pdf");
    org.mockito.Mockito.doNothing().when(storage).delete(anyString());

    var result = service(true).sweep();

    assertThat(result.failed()).isEqualTo(1);
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("PENDING");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT last_error_code FROM stored_file_retention WHERE target_id = ?",
                String.class,
                id))
        .isEqualTo("OBJECT_STILL_EXISTS");
  }

  private void assertOneUnconfirmed(long id, String error) {
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("PENDING");
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT last_error_code, attempt_count, claimed_at IS NOT NULL AS claimed"
                    + " FROM stored_file_retention WHERE target_id = ?",
                id))
        .containsEntry("last_error_code", error)
        .containsEntry("attempt_count", 1)
        .containsEntry("claimed", true);
    long retentionId = retentionId("REGISTRATION_EVIDENCE", id);
    assertThat(events(retentionId, "FAILED")).isEqualTo(1);
    assertThat(events(retentionId, "DELETED")).isZero();
  }

  @Test
  void 한_파일을_지웠는지_확인하지_못해도_나머지는_지우고_실패로_남겼다가_다시_시도해_끝낸다() {
    long id = registration(applicant(), 40, "reg/a-deny.pdf", "reg/b-next.pdf", "reg/c-next.pdf");
    doThrow(new IllegalStateException("HEAD_DENIED")).when(storage).exists("reg/a-deny.pdf");

    var first = service(true).sweep();

    assertThat(first.deleted()).isZero();
    assertThat(first.failed()).isEqualTo(1);
    for (String key : List.of("reg/a-deny.pdf", "reg/b-next.pdf", "reg/c-next.pdf")) {
      assertThat(objectStorage.find(key)).as(key).isEmpty();
    }
    assertOneUnconfirmed(id, "HEAD_DENIED");

    org.mockito.Mockito.reset(storage);
    jdbcTemplate.update(
        "UPDATE stored_file_retention SET claimed_at = claimed_at - interval '31 minutes'"
            + " WHERE target_id = ?",
        id);
    assertThat(service(true).sweep().deleted()).isEqualTo(1);
    assertThat(retentionStatus("REGISTRATION_EVIDENCE", id)).isEqualTo("DELETED");
  }

  @Test
  void 한_파일의_삭제가_실패해도_나머지는_지우고_처음_실패를_남긴다() {
    long id = registration(applicant(), 40, "reg/a-fail.pdf", "reg/b-stuck.pdf", "reg/c-ok.pdf");
    doThrow(new IllegalStateException("S3_DOWN")).when(storage).delete("reg/a-fail.pdf");
    org.mockito.Mockito.doNothing().when(storage).delete("reg/b-stuck.pdf");

    assertThat(service(true).sweep().failed()).isEqualTo(1);

    assertThat(objectStorage.find("reg/a-fail.pdf")).isPresent();
    assertThat(objectStorage.find("reg/b-stuck.pdf")).isPresent();
    assertThat(objectStorage.find("reg/c-ok.pdf")).isEmpty();
    assertOneUnconfirmed(id, "S3_DOWN");
  }

  @Test
  void 끝난_이전_원본은_지우고_이후_원본이_필요한_처리는_업무_오류로_막는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long done = importBatch(owner, "imp/done.csv", 40, "COMPLETED");

    var result = service(true).sweep();

    assertThat(result.deleted()).isEqualTo(1);
    assertThat(objectStorage.find("imp/done.csv")).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT file_deleted_at IS NOT NULL FROM import_batch WHERE id = ?",
                Boolean.class,
                done))
        .isTrue();
    ImportBatch batch = batchRepository.findById(done).orElseThrow();
    assertThatThrownBy(() -> fileReader.readSelectedSheet(batch))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.IMPORT_FILE_DELETED));
  }

  @Test
  void 이전_원본_삭제가_저장소에서_실패해도_원본은_먼저_쓸_수_없게_표시하고_다시_시도한다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long batchId = importBatch(owner, "imp/hide.csv", 40, "COMPLETED");
    doThrow(new IllegalStateException("S3_DOWN")).when(storage).delete(anyString());

    var first = service(true).sweep();

    assertThat(first.failed()).isEqualTo(1);
    assertThat(objectStorage.find("imp/hide.csv")).isPresent();
    assertThat(retentionStatus("IMPORT_SOURCE_FILE", batchId)).isEqualTo("PENDING");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT file_deleted_at IS NOT NULL FROM import_batch WHERE id = ?",
                Boolean.class,
                batchId))
        .isTrue();

    org.mockito.Mockito.reset(storage);
    jdbcTemplate.update(
        "UPDATE stored_file_retention SET claimed_at = claimed_at - interval '31 minutes'"
            + " WHERE target_id = ?",
        batchId);
    var second = service(true).sweep();

    assertThat(second.deleted()).isEqualTo(1);
    assertThat(objectStorage.find("imp/hide.csv")).isEmpty();
    assertThat(retentionStatus("IMPORT_SOURCE_FILE", batchId)).isEqualTo("DELETED");
  }

  @Test
  void 처리_중이거나_지원_요청이_진행_중이거나_기간_안인_이전_원본은_지우지_않는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long executing = importBatch(owner, "imp/executing.csv", 40, "EXECUTING");
    long supported = importBatch(owner, "imp/supported.csv", 40, "COMPLETED");
    insertSupportRequest(owner.office().getId(), supported, "REQUESTED");
    long recent = importBatch(owner, "imp/recent.csv", 3, "COMPLETED");

    var result = service(true).sweep();

    assertThat(result.deleted()).isZero();
    assertThat(objectStorage.find("imp/executing.csv")).isPresent();
    assertThat(objectStorage.find("imp/supported.csv")).isPresent();
    assertThat(objectStorage.find("imp/recent.csv")).isPresent();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM stored_file_retention WHERE target_id IN (?, ?)",
                Long.class,
                executing,
                supported))
        .isZero();
    assertThat(retentionStatus("IMPORT_SOURCE_FILE", recent)).isEqualTo("PENDING");
  }

  private long operatorId() {
    return jdbcTemplate.queryForObject(
        "WITH account AS (INSERT INTO operator_account (kakao_provider_key, name, status,"
            + " totp_secret_encrypted) VALUES ('kakao-retention-' || gen_random_uuid(),"
            + " '시험운영자', 'ACTIVE', 'x') RETURNING id) INSERT INTO operator_role_assignment"
            + " (operator_account_id, role) SELECT id, 'PRIVACY' FROM account RETURNING"
            + " operator_account_id",
        Long.class);
  }
}
