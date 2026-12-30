package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.request.GoogleSheetImportRequest;
import com.sairo.be.domain.migration.dto.response.GoogleSheetImportResponse;
import com.sairo.be.domain.migration.dto.response.ImportBatchStatusResponse;
import com.sairo.be.domain.migration.service.GoogleDriveClient.Sheet;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class GoogleSheetImportService {

  static final int MAX_RUNNING = 4;
  static final Duration SAVE_RESERVE = Duration.ofSeconds(15);

  private static final Pattern FILE_ID = Pattern.compile("[A-Za-z0-9_-]{10,200}");
  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._~+/=-]{20,4096}");
  private static final Pattern UNSAFE_NAME = Pattern.compile("[/\\\\\\p{Cntrl}]+");

  private final GoogleSheetsPolicy policy;
  private final GoogleDriveClient drive;
  private final ImportUploadService uploads;
  private final Semaphore slots = new Semaphore(MAX_RUNNING);
  private final GoogleSheetLane lane;
  private final Duration total;

  public GoogleSheetImportService(
      GoogleSheetsPolicy policy,
      GoogleDriveClient drive,
      ImportUploadService uploads,
      GoogleSheetLane lane,
      @Value("${sairo.google-sheets.deadline-millis:40000}") long deadlineMillis) {
    this.policy = policy;
    this.drive = drive;
    this.uploads = uploads;
    this.lane = lane;
    this.total = Duration.ofMillis(deadlineMillis);
    if (total.compareTo(SAVE_RESERVE) <= 0) {
      throw new IllegalStateException("구글 시트 제한 시간은 저장 시간보다 길어야 합니다.");
    }
  }

  public GoogleSheetImportResponse receive(
      StaffPrincipal principal, GoogleSheetImportRequest request, String idempotencyKey) {
    policy.requireEnabled();
    long deadline = System.nanoTime() + total.toNanos();
    String fileId = required("fileId", request.fileId(), FILE_ID);
    String token = required("accessToken", request.accessToken(), TOKEN);
    ObjectNode fingerprint =
        JsonNodeFactory.instance
            .objectNode()
            .put("targetType", request.targetType())
            .put("googleFileId", fileId);
    if (request.sessionId() != null) {
      fingerprint.put("sessionId", request.sessionId());
    }
    try (GoogleSheetLane.Hold hold = lane.acquire(principal.membershipId())) {
      Optional<ImportBatchStatusResponse> earlier =
          uploads.beforeGoogleSheet(
              principal, request.targetType(), request.sessionId(), idempotencyKey, fingerprint);
      if (earlier.isPresent()) {
        return new GoogleSheetImportResponse(earlier.get(), false);
      }
      if (!slots.tryAcquire()) {
        throw new BusinessException(ErrorCode.RATE_LIMITED);
      }
      try {
        return transfer(
            principal, request, fileId, token, idempotencyKey, fingerprint, deadline, hold);
      } finally {
        slots.release();
      }
    }
  }

  private GoogleSheetImportResponse transfer(
      StaffPrincipal principal,
      GoogleSheetImportRequest request,
      String fileId,
      String token,
      String idempotencyKey,
      ObjectNode fingerprint,
      long deadline,
      GoogleSheetLane.Hold hold) {
    ImportBatchStatusResponse batch;
    try {
      Sheet sheet = drive.read(fileId, token, deadline - SAVE_RESERVE.toNanos());
      hold.requireHeld();
      batch =
          uploads.receiveGoogleSheet(
              principal,
              sheet.content(),
              fileName(sheet.name()),
              request.targetType(),
              request.sessionId(),
              idempotencyKey,
              fingerprint,
              hold::requireHeld);
    } catch (RuntimeException e) {
      boolean keepForRetry =
          e instanceof BusinessException known
              && known.getErrorCode() == ErrorCode.GOOGLE_SHEET_UNAVAILABLE
              && !(known instanceof GoogleDriveClient.QuotaRejected);
      if (!keepForRetry && hold.renewForRevocation()) {
        drive.revoke(token);
      }
      throw e;
    }
    return new GoogleSheetImportResponse(batch, hold.renewForRevocation() && drive.revoke(token));
  }

  static String fileName(String sheetName) {
    String name = UNSAFE_NAME.matcher(sheetName).replaceAll(" ").strip();
    return ImportUploadService.cleanFileName((name.isEmpty() ? "구글 시트" : name) + ".xlsx");
  }

  private static String required(String field, String value, Pattern format) {
    if (value == null || value.isBlank()) {
      throw ImportRequestParser.invalid(field, FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    if (!format.matcher(value).matches()) {
      throw ImportRequestParser.invalid(field, FieldErrorCode.INVALID_FORMAT, "형식이 올바르지 않습니다.");
    }
    return value;
  }
}
