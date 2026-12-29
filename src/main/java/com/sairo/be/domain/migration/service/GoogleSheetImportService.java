package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.request.GoogleSheetImportRequest;
import com.sairo.be.domain.migration.dto.response.GoogleSheetImportResponse;
import com.sairo.be.domain.migration.dto.response.ImportBatchStatusResponse;
import com.sairo.be.domain.migration.service.GoogleDriveClient.Sheet;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class GoogleSheetImportService {

  static final int MAX_RUNNING = 4;

  private static final Pattern FILE_ID = Pattern.compile("[A-Za-z0-9_-]{10,200}");
  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._~+/=-]{20,4096}");
  private static final Pattern UNSAFE_NAME = Pattern.compile("[/\\\\\\p{Cntrl}]+");

  private final GoogleSheetsPolicy policy;
  private final GoogleDriveClient drive;
  private final ImportUploadService uploads;
  private final Semaphore slots = new Semaphore(MAX_RUNNING);
  private final Set<Long> running = ConcurrentHashMap.newKeySet();

  public GoogleSheetImportService(
      GoogleSheetsPolicy policy, GoogleDriveClient drive, ImportUploadService uploads) {
    this.policy = policy;
    this.drive = drive;
    this.uploads = uploads;
  }

  public GoogleSheetImportResponse receive(
      StaffPrincipal principal, GoogleSheetImportRequest request, String idempotencyKey) {
    policy.requireEnabled();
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
    Optional<ImportBatchStatusResponse> earlier =
        uploads.beforeGoogleSheet(
            principal, request.targetType(), request.sessionId(), idempotencyKey, fingerprint);
    if (earlier.isPresent()) {
      return new GoogleSheetImportResponse(earlier.get(), drive.revoke(token));
    }
    if (!running.add(principal.membershipId())) {
      throw new BusinessException(ErrorCode.RATE_LIMITED);
    }
    try {
      if (!slots.tryAcquire()) {
        throw new BusinessException(ErrorCode.RATE_LIMITED);
      }
      try {
        return transfer(principal, request, fileId, token, idempotencyKey, fingerprint);
      } finally {
        slots.release();
      }
    } finally {
      running.remove(principal.membershipId());
    }
  }

  private GoogleSheetImportResponse transfer(
      StaffPrincipal principal,
      GoogleSheetImportRequest request,
      String fileId,
      String token,
      String idempotencyKey,
      ObjectNode fingerprint) {
    ImportBatchStatusResponse batch;
    try {
      Sheet sheet = drive.read(fileId, token);
      batch =
          uploads.receiveGoogleSheet(
              principal,
              sheet.content(),
              fileName(sheet.name()),
              request.targetType(),
              request.sessionId(),
              idempotencyKey,
              fingerprint);
    } catch (RuntimeException e) {
      if (!(e instanceof BusinessException known)
          || known.getErrorCode() != ErrorCode.GOOGLE_SHEET_UNAVAILABLE) {
        drive.revoke(token);
      }
      throw e;
    }
    return new GoogleSheetImportResponse(batch, drive.revoke(token));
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
