package com.sairo.be.domain.migration.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "import_batch")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ImportBatch {

  public static final String UNSPECIFIED_SOURCE_SYSTEM = "UNSPECIFIED";
  public static final Duration CANCEL_WINDOW = Duration.ofHours(24);

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "office_id", nullable = false, updatable = false)
  private Long officeId;

  @Column(name = "uploaded_by_membership_id", nullable = false, updatable = false)
  private Long uploadedByMembershipId;

  @Column(name = "source_system", nullable = false, length = 100)
  private String sourceSystem;

  @Enumerated(EnumType.STRING)
  @Column(name = "target_type", nullable = false, updatable = false, length = 10)
  private ImportTargetType targetType;

  @Column(name = "file_object_key", nullable = false, updatable = false, length = 500)
  private String fileObjectKey;

  @Column(name = "file_name", nullable = false, updatable = false, length = 255)
  private String fileName;

  @Column(name = "file_deleted_at", insertable = false, updatable = false)
  private Instant fileDeletedAt;

  @Column(name = "selected_sheet_name", length = 100)
  private String selectedSheetName;

  @Column(name = "row_count")
  private Integer rowCount;

  @Column(name = "succeeded_count")
  private Integer succeededCount;

  @Column(name = "failed_count")
  private Integer failedCount;

  @Column(name = "skipped_duplicate_count")
  private Integer skippedDuplicateCount;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 12)
  private ImportBatchStatus status;

  @Column(name = "executed_at")
  private Instant executedAt;

  @Column(name = "cancellable_until")
  private Instant cancellableUntil;

  @Column(name = "cancelled_at", insertable = false, updatable = false)
  private Instant cancelledAt;

  @Column(name = "cancelled_count", insertable = false, updatable = false)
  private Integer cancelledCount;

  @Column(name = "failure_reason", columnDefinition = "text")
  private String failureReason;

  @Column(name = "run_heartbeat_at")
  private Instant runHeartbeatAt;

  @Column(name = "run_membership_id")
  private Long runMembershipId;

  @Column(name = "run_managing_membership_id")
  private Long runManagingMembershipId;

  @Column(name = "run_mapping_version_id")
  private Long runMappingVersionId;

  @Column(name = "run_attempts")
  private Integer runAttempts;

  @Column(name = "assignee_membership_id")
  private Long assigneeMembershipId;

  @Column(name = "session_id")
  private Long sessionId;

  @Column(name = "corrected_version", insertable = false, updatable = false)
  private Long correctedVersion;

  @Column(name = "correction_base_version", insertable = false, updatable = false)
  private Long correctionBaseVersion;

  @Column(name = "created_at", nullable = false, updatable = false)
  private Instant createdAt;

  @Column(name = "updated_at", nullable = false)
  private Instant updatedAt;

  @Version
  @Column(nullable = false)
  private Long version = 1L;

  public static ImportBatch upload(
      Long officeId,
      Long uploadedByMembershipId,
      ImportTargetType targetType,
      String fileObjectKey,
      String fileName,
      String selectedSheetName) {
    ImportBatch batch = new ImportBatch();
    batch.officeId = officeId;
    batch.uploadedByMembershipId = uploadedByMembershipId;
    batch.sourceSystem = UNSPECIFIED_SOURCE_SYSTEM;
    batch.targetType = targetType;
    batch.fileObjectKey = fileObjectKey;
    batch.fileName = fileName;
    batch.selectedSheetName = selectedSheetName;
    batch.status = ImportBatchStatus.UPLOADED;
    return batch;
  }

  public void joinSession(Long sessionId) {
    this.sessionId = sessionId;
  }

  public void leaveSession() {
    this.sessionId = null;
  }

  public void selectSheet(String sheetName) {
    this.selectedSheetName = sheetName;
    this.rowCount = null;
    this.status = ImportBatchStatus.UPLOADED;
  }

  public void confirmMapping(String sourceSystem, int rowCount) {
    this.sourceSystem = sourceSystem;
    this.rowCount = rowCount;
    this.status = ImportBatchStatus.MAPPING;
    // 열 대응만 바꿔도 진행 중인 이전 버전 미리보기와 If-Match를 무효로 한다.
    this.updatedAt = Instant.now();
  }

  public void assignTo(Long membershipId) {
    this.assigneeMembershipId = membershipId;
  }

  public void startExecution(
      Long membershipId, Long managingMembershipId, Long mappingVersionId, Instant now) {
    this.runMembershipId = membershipId;
    this.runManagingMembershipId = managingMembershipId;
    this.runMappingVersionId = mappingVersionId;
    this.runAttempts = 1;
    this.runHeartbeatAt = now;
    this.status = ImportBatchStatus.EXECUTING;
    this.cancellableUntil = null;
    this.failureReason = null;
  }

  public void resumeExecution(Instant now) {
    this.runAttempts = runAttempts == null ? 1 : runAttempts + 1;
    this.runHeartbeatAt = now;
  }

  public void finishExecution(
      int succeeded, int failed, int skippedDuplicate, Instant now, boolean createdAny) {
    finishExecution(succeeded, failed, skippedDuplicate, 0, now, createdAny);
  }

  public void finishExecution(
      int succeeded,
      int failed,
      int skippedDuplicate,
      int savedWithoutCustomer,
      Instant now,
      boolean createdAny) {
    this.succeededCount = succeeded;
    this.failedCount = failed;
    this.skippedDuplicateCount = skippedDuplicate;
    this.executedAt = now;
    int rejected = failed - savedWithoutCustomer;
    boolean allFailed = succeeded == 0 && savedWithoutCustomer == 0 && failed > 0;
    this.status = allFailed ? ImportBatchStatus.FAILED : ImportBatchStatus.COMPLETED;
    this.cancellableUntil = createdAny ? now.plus(CANCEL_WINDOW) : null;
    clearRun();
    List<String> reasons = new ArrayList<>();
    if (rejected > 0) {
      reasons.add(rejected + "건이 처리에 실패했습니다.");
    }
    if (savedWithoutCustomer > 0) {
      reasons.add(savedWithoutCustomer + "건은 저장했지만 고객 연결이 필요합니다.");
    }
    this.failureReason = reasons.isEmpty() ? null : String.join(" ", reasons);
  }

  public void failExecution(
      int succeeded,
      int failed,
      int skippedDuplicate,
      Instant now,
      boolean createdAny,
      String reason) {
    this.succeededCount = succeeded;
    this.failedCount = failed;
    this.skippedDuplicateCount = skippedDuplicate;
    this.executedAt = now;
    this.status = ImportBatchStatus.FAILED;
    this.cancellableUntil = createdAny ? now.plus(CANCEL_WINDOW) : null;
    this.failureReason = reason;
    clearRun();
  }

  private void clearRun() {
    this.runHeartbeatAt = null;
    this.runMembershipId = null;
    this.runManagingMembershipId = null;
    this.runMappingVersionId = null;
    this.runAttempts = null;
  }

  public boolean onlyCorrectedSince(long seenVersion) {
    return version.equals(correctedVersion)
        && correctionBaseVersion <= seenVersion
        && seenVersion < version;
  }

  public boolean isCancelWindowOpen(Instant now) {
    return cancellableUntil != null && !now.isAfter(cancellableUntil);
  }

  @PrePersist
  void onCreate() {
    Instant now = Instant.now();
    createdAt = now;
    updatedAt = now;
  }

  @PreUpdate
  void onUpdate() {
    updatedAt = Instant.now();
  }
}
