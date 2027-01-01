package com.sairo.be.domain.legal.service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 파기 큐 대상별 저장소 대상 산정과 실행이다(OPS-13). 회원 탈퇴(MEMBER)와 보관 기한 만료 데이터군({@link RetentionDeletionTargets})의
 * 처리기가 있다. 회원 행은 지우지 않고 식별 값을 비우거나 대체해 업무 기록의 참조를 유지하며 소속 행의 자격 번호도 함께 비운다. 파일은 ObjectStorage 포트로만
 * 지운다.
 */
@Profile("!migrate")
@Service
public class DeletionTargetService {

  public static final String RESULT_SUCCESS = "SUCCESS";
  public static final String RESULT_FAILED = "FAILED";
  public static final String RESULT_PENDING = "PENDING";

  public record Target(String targetType, long targetId) {}

  public record Plan(
      boolean supported,
      List<Target> storageTargets,
      List<Target> searchIndexTargets,
      List<String> fileTargets,
      List<String> temporaryExportTargets,
      List<String> holdReasons,
      long storageRowCount) {

    public Plan(
        boolean supported,
        List<Target> storageTargets,
        List<Target> searchIndexTargets,
        List<String> fileTargets,
        List<String> temporaryExportTargets,
        List<String> holdReasons) {
      this(
          supported,
          storageTargets,
          searchIndexTargets,
          fileTargets,
          temporaryExportTargets,
          holdReasons,
          storageTargets.size());
    }

    /** 운영 저장소 대상은 묶음 한 건으로 보이더라도 건수는 실제 행 수로 센다. */
    public long targetCount() {
      return storageRowCount + fileTargets.size() + temporaryExportTargets.size();
    }
  }

  public record Outcome(
      String storageResult,
      String searchIndexResult,
      String fileResult,
      String temporaryExportResult) {}

  private static final String PURGED_MEMBER_NAME = "탈퇴한 구성원";

  private final JdbcClient jdbcClient;
  private final DeletionObjectCleanup cleanup;
  private final RetentionDeletionTargets retentionTargets;
  private final OfficeDataPurger officeDataPurger;
  private final Clock clock;

  public DeletionTargetService(
      JdbcClient jdbcClient,
      DeletionObjectCleanup cleanup,
      RetentionDeletionTargets retentionTargets,
      OfficeDataPurger officeDataPurger,
      Clock clock) {
    this.jdbcClient = jdbcClient;
    this.cleanup = cleanup;
    this.retentionTargets = retentionTargets;
    this.officeDataPurger = officeDataPurger;
    this.clock = clock;
  }

  public Plan plan(String targetType, long targetId, Instant now) {
    if (officeDataPurger.supports(targetType)) {
      long due = officeDataPurger.dueCount(targetId);
      return new Plan(
          true,
          due == 0 ? List.of() : List.of(new Target(targetType, targetId)),
          List.of(),
          officeDataPurger.previewFiles(targetId, now),
          List.of(),
          officeDataPurger.holdReasons(targetId, now),
          due);
    }
    if (retentionTargets.supports(targetType)) {
      long due = retentionTargets.dueCount(targetType, targetId, now);
      return new Plan(
          true,
          due == 0 ? List.of() : List.of(new Target(targetType, targetId)),
          List.of(),
          cleanup.pending(targetType, targetId),
          List.of(),
          List.of(),
          due);
    }
    if (!DeletionQueueService.MEMBER_TARGET.equals(targetType)) {
      return new Plan(
          false,
          List.of(new Target(targetType, targetId)),
          List.of(),
          List.of(),
          List.of(),
          List.of());
    }
    List<Target> storage = new ArrayList<>();
    boolean pending =
        jdbcClient
                .sql(
                    "SELECT count(*) FROM app_user u WHERE u.id = :id AND (u.email IS NOT NULL OR"
                        + " u.phone IS NOT NULL OR u.kakao_reference_email IS NOT NULL OR"
                        + " u.kakao_provider_key NOT LIKE 'deleted-%' OR u.name <> :purged"
                        + " OR EXISTS (SELECT 1 FROM app_user_notification_preference p WHERE"
                        + " p.user_id = u.id) OR EXISTS (SELECT 1 FROM office_membership m WHERE m.user_id = u.id AND m.qualification_number"
                        + " IS NOT NULL))")
                .param("id", targetId)
                .param("purged", PURGED_MEMBER_NAME)
                .query(Long.class)
                .single()
            > 0;
    if (pending) {
      storage.add(new Target(DeletionQueueService.MEMBER_TARGET, targetId));
    }
    List<String> exports =
        Stream.concat(
                memberExportKeys(targetId).stream(),
                cleanup.pending(DeletionQueueService.MEMBER_TARGET, targetId).stream())
            .distinct()
            .toList();
    List<String> holds = new ArrayList<>();
    if (activeGrants("return_grant", "revoked_at", targetId, now) > 0) {
      holds.add("반환권한 유효 기간 중");
    }
    if (activeGrants("archive_grant", "terminated_at", targetId, now) > 0) {
      holds.add("보관권한 유효 기간 중");
    }
    if (!withdrawn(targetId)) {
      holds.add("탈퇴하지 않은 회원");
    }
    return new Plan(true, storage, List.of(), List.of(), exports, holds);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Outcome purge(String targetType, long targetId, Plan plan) {
    if (officeDataPurger.supports(targetType)) {
      officeDataPurger.execute(targetId, clock.instant());
    } else if (retentionTargets.supports(targetType)) {
      retentionTargets.execute(targetType, targetId, clock.instant());
    } else {
      stageMemberPurge(targetId, plan);
    }
    return purged(
        targetType, hasPendingFiles(targetType, targetId) ? RESULT_PENDING : RESULT_SUCCESS);
  }

  public Outcome deleteFiles(String targetType, long targetId) {
    return purged(
        targetType, cleanup.deletePending(targetType, targetId) ? RESULT_SUCCESS : RESULT_FAILED);
  }

  private static Outcome purged(String targetType, String files) {
    return DeletionQueueService.MEMBER_TARGET.equals(targetType)
        ? new Outcome(RESULT_SUCCESS, RESULT_SUCCESS, RESULT_SUCCESS, files)
        : new Outcome(RESULT_SUCCESS, RESULT_SUCCESS, files, RESULT_SUCCESS);
  }

  private void stageMemberPurge(long targetId, Plan plan) {
    if (!withdrawn(targetId)) {
      throw new IllegalStateException("탈퇴한 회원만 식별 정보를 파기할 수 있습니다.");
    }
    if (!plan.storageTargets().isEmpty()) {
      int updated =
          jdbcClient
              .sql(
                  "UPDATE app_user SET email = NULL, password_hash = NULL, email_verified_at ="
                      + " NULL, kakao_reference_email = NULL, phone = NULL, phone_verified_at ="
                      + " NULL, kakao_provider_key = 'deleted-' || id, name = :purged,"
                      + " email_linked_at = NULL, kakao_linked_at = NULL,"
                      + " failed_login_locked_until = NULL WHERE id = :id AND account_status ="
                      + " 'WITHDRAWN'")
              .param("id", targetId)
              .param("purged", PURGED_MEMBER_NAME)
              .update();
      if (updated != 1) {
        throw new IllegalStateException("회원 상태가 파기 중 변경됐습니다.");
      }
      jdbcClient
          .sql("DELETE FROM app_user_notification_preference WHERE user_id = :id")
          .param("id", targetId)
          .update();
      jdbcClient
          .sql(
              "UPDATE office_membership SET qualification_number = NULL WHERE user_id = :id AND"
                  + " qualification_number IS NOT NULL")
          .param("id", targetId)
          .update();
    }
    for (String key : plan.temporaryExportTargets()) {
      int detached =
          jdbcClient
              .sql(
                  """
                  UPDATE export_job SET file_object_key = NULL WHERE file_object_key = :key
                    AND created_by_membership_id IN (SELECT id FROM office_membership WHERE user_id = :user)
                  """)
              .param("key", key)
              .param("user", targetId)
              .update();
      if (detached > 0) {
        cleanup.enqueue(DeletionQueueService.MEMBER_TARGET, targetId, key);
      }
    }
  }

  public boolean hasPendingFiles(String targetType, long targetId) {
    return !cleanup.pending(targetType, targetId).isEmpty();
  }

  private List<String> memberExportKeys(long userId) {
    return jdbcClient
        .sql(
            "SELECT e.file_object_key FROM export_job e JOIN office_membership m ON m.id ="
                + " e.created_by_membership_id WHERE m.user_id = :id AND e.file_object_key IS NOT"
                + " NULL ORDER BY e.id")
        .param("id", userId)
        .query(String.class)
        .list();
  }

  private long activeGrants(String table, String endColumn, long userId, Instant now) {
    return jdbcClient
        .sql(
            "SELECT count(*) FROM "
                + table
                + " WHERE granted_to_user_id = :id AND "
                + endColumn
                + " IS NULL AND (expires_at IS NULL OR expires_at > :now)")
        .param("id", userId)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  private boolean withdrawn(long userId) {
    return jdbcClient
            .sql("SELECT count(*) FROM app_user WHERE id = :id AND account_status = 'WITHDRAWN'")
            .param("id", userId)
            .query(Long.class)
            .single()
        > 0;
  }
}
