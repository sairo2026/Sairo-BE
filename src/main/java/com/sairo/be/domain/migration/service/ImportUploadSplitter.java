package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository.Part;
import com.sairo.be.domain.migration.repository.ImportUploadRepository.Upload;
import com.sairo.be.domain.migration.service.ImportPieceWriter.Piece;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.domain.migration.service.parser.SpreadsheetTempFiles;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.LogMasking;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.global.support.PendingFiles.PendingFile;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Component
public class ImportUploadSplitter implements DisposableBean {

  static final Duration STALE = Duration.ofMinutes(3);
  private static final Duration BEAT = Duration.ofSeconds(5);
  private static final int MAX_ATTEMPTS = 3;
  private static final int FILE_NAME_MAX = 255;
  private static final Duration DELETE_TIMEOUT = Duration.ofSeconds(10);
  private static final String XLSX_TOO_LARGE = "XLSX_TOO_LARGE";

  private static final class Abandoned extends RuntimeException {
    private Abandoned() {
      super(null, null, false, false);
    }
  }

  private static final class Rejected extends RuntimeException {
    private final String code;

    private Rejected(String code) {
      super(null, null, false, false);
      this.code = code;
    }
  }

  private final class Progress {
    private final long uploadId;
    private final int token;
    private Instant last = clock.instant();

    private Progress(long uploadId, int token) {
      this.uploadId = uploadId;
      this.token = token;
    }

    private void tick() {
      Instant now = clock.instant();
      if (Duration.between(last, now).compareTo(BEAT) < 0) {
        return;
      }
      last = now;
      if (!uploads.beat(uploadId, token, now)) {
        throw new Abandoned();
      }
    }
  }

  private final ImportUploadRepository uploads;
  private final ImportSessionRepository sessions;
  private final ImportSessionService sessionService;
  private final ImportSessionPolicy sessionPolicy;
  private final ImportLargeUploadPolicy uploadPolicy;
  private final ImportSupportJdbcRepository members;
  private final ImportGuard guard;
  private final ImportWriteGate gate;
  private final OfficeMembershipLock officeLock;
  private final ImportUploadService uploadService;
  private final ObjectStorage objectStorage;
  private final PendingFileCleaner cleaner;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final StaffWorkQueue queue;

  public ImportUploadSplitter(
      ImportUploadRepository uploads,
      ImportSessionRepository sessions,
      ImportSessionService sessionService,
      ImportSessionPolicy sessionPolicy,
      ImportLargeUploadPolicy uploadPolicy,
      ImportSupportJdbcRepository members,
      ImportGuard guard,
      ImportWriteGate gate,
      OfficeMembershipLock officeLock,
      ImportUploadService uploadService,
      ObjectStorage objectStorage,
      PendingFiles pendingFiles,
      PlatformTransactionManager transactionManager,
      Clock clock,
      ImportJobExecutor importExecutor) {
    this.uploads = uploads;
    this.sessions = sessions;
    this.sessionService = sessionService;
    this.sessionPolicy = sessionPolicy;
    this.uploadPolicy = uploadPolicy;
    this.members = members;
    this.guard = guard;
    this.gate = gate;
    this.officeLock = officeLock;
    this.uploadService = uploadService;
    this.objectStorage = objectStorage;
    this.cleaner = new PendingFileCleaner(pendingFiles, objectStorage);
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
    this.queue = new StaffWorkQueue("import-split", importExecutor);
    SpreadsheetTempFiles.deleteLeftovers();
  }

  public void dispatch(long uploadId) {
    queue.submit(
        uploadId,
        () -> {
          split(uploadId);
          return false;
        });
  }

  public void deleteParts(long uploadId) {
    long started = System.nanoTime();
    deleteParts(uploadId, () -> System.nanoTime() - started > DELETE_TIMEOUT.toNanos());
  }

  void clearParts(long uploadId) {
    AfterCommit.run(
        () -> {
          try {
            deleteParts(uploadId);
          } catch (RuntimeException exception) {
            log.warn(
                "나눠 올린 조각을 지우지 못해 정리 작업에 맡깁니다. uploadId={} failureType={}",
                uploadId,
                exception.getClass().getSimpleName());
          }
        });
  }

  boolean deleteParts(long uploadId, BooleanSupplier expired) {
    List<Integer> deleted = new ArrayList<>();
    RuntimeException failure = null;
    boolean finished = true;
    for (Part part : uploads.leftoverParts(uploadId)) {
      if (expired.getAsBoolean()) {
        finished = false;
        break;
      }
      try {
        objectStorage.delete(part.objectKey(), DELETE_TIMEOUT);
        deleted.add(part.partNo());
      } catch (RuntimeException exception) {
        failure = exception;
      }
    }
    uploads.deletePartRows(uploadId, deleted);
    if (failure != null) {
      throw failure;
    }
    return finished;
  }

  void deleteUnregisteredParts(BooleanSupplier expired) {
    cleaner.deleteDue(PendingFiles.Kind.UPLOAD_PART, expired);
  }

  private void split(long uploadId) {
    Instant now = clock.instant();
    Optional<Integer> claimed = uploads.claim(uploadId, now, now.minus(STALE));
    if (claimed.isEmpty()) {
      return;
    }
    int token = claimed.get();
    Upload upload = uploads.findById(uploadId).orElseThrow();
    if (upload.runAttempts() > MAX_ATTEMPTS) {
      fail(upload, token, ImportUploadRepository.INTERNAL_ERROR);
      return;
    }
    String failure;
    try {
      splitClaimed(upload, token);
      failure = null;
    } catch (Abandoned abandoned) {
      log.info("취소되었거나 다른 작업이 이어받은 큰 파일 나누기를 멈춥니다. uploadId={}", uploadId);
      return;
    } catch (Rejected rejected) {
      failure = rejected.code;
    } catch (BusinessException exception) {
      failure =
          exceedsWorkbook(upload, exception) ? XLSX_TOO_LARGE : code(exception.getErrorCode());
    } catch (IOException | RuntimeException exception) {
      log.error(
          "큰 파일을 나누지 못했습니다. uploadId={} failureType={} sqlState={}",
          uploadId,
          exception.getClass().getSimpleName(),
          LogMasking.sqlState(exception));
      failure = ImportUploadRepository.INTERNAL_ERROR;
    }
    if (failure == null) {
      complete(upload, token);
    } else {
      fail(upload, token, failure);
    }
  }

  private void complete(Upload upload, int token) {
    if (uploads.complete(upload.id(), token, clock.instant())) {
      deleteParts(upload.id());
      return;
    }
    if (uploads.fail(upload.id(), token, ImportUploadRepository.INTERNAL_ERROR, clock.instant())) {
      log.error("등록한 파일 수나 줄 수가 잰 값과 달라 완료하지 않았습니다. uploadId={}", upload.id());
    }
  }

  private void fail(Upload upload, int token, String failure) {
    if (uploads.fail(upload.id(), token, failure, clock.instant())
        && !ImportUploadRepository.keepsParts(failure)) {
      deleteParts(upload.id());
    }
  }

  private void splitClaimed(Upload upload, int token) throws IOException {
    StaffPrincipal principal =
        members
            .findMemberPrincipal(upload.membershipId(), upload.officeId())
            .orElseThrow(() -> new Rejected("PERMISSION_REVOKED"));
    requireAllowed(principal, upload);
    Progress progress = new Progress(upload.id(), token);
    Path file = SpreadsheetTempFiles.create(".part");
    file.toFile().deleteOnExit();
    try {
      SpreadsheetTempFiles.requireFree(file, upload.fileSize());
      assemble(upload, file, progress);
      String sheet =
          upload.totalFiles() == null
              ? measure(principal, upload, token, file, progress)
              : upload.selectedSheet();
      SpreadsheetParser.stream(
          file,
          upload.fileName(),
          new ImportPieceWriter(
              sheet,
              uploadPolicy.maxRows(),
              piece -> {
                if (piece.number() > upload.createdFiles()) {
                  store(principal, upload, token, piece);
                }
                progress.tick();
              }),
          progress::tick);
    } finally {
      SpreadsheetTempFiles.delete(file);
    }
  }

  private void assemble(Upload upload, Path file, Progress progress) throws IOException {
    MessageDigest digest = sha256();
    try (OutputStream output = Files.newOutputStream(file)) {
      for (Part part : uploads.parts(upload.id())) {
        byte[] content =
            objectStorage
                .find(part.objectKey())
                .orElseThrow(() -> new IllegalStateException("받은 조각을 찾을 수 없습니다."));
        digest.update(content);
        output.write(content);
        progress.tick();
      }
    }
    if (!HexFormat.of().formatHex(digest.digest()).equals(upload.fileSha256())) {
      throw new Rejected("CONTENT_MISMATCH");
    }
  }

  private String measure(
      StaffPrincipal principal, Upload upload, int token, Path file, Progress progress) {
    ImportPieceWriter counter =
        new ImportPieceWriter(
            upload.selectedSheet(), uploadPolicy.maxRows(), piece -> progress.tick());
    SpreadsheetParser.stream(file, upload.fileName(), counter, progress::tick);
    List<String> filled = counter.filledSheets();
    if (filled.isEmpty()) {
      throw new Rejected("NO_ROWS");
    }
    String sheet = upload.selectedSheet();
    if (sheet == null ? filled.size() > 1 : !filled.contains(sheet)) {
      saveMeasurement(
          principal, upload, () -> uploads.saveSheets(upload.id(), token, filled, clock.instant()));
      throw new Rejected(ImportUploadRepository.SHEET_REQUIRED);
    }
    String chosen = sheet == null ? filled.get(0) : sheet;
    if (sessions.countFiles(upload.sessionId()) + counter.pieces() > sessionPolicy.maxFiles()) {
      throw new Rejected(
          sessionPolicy.maxFiles() > ImportSessionPolicy.DEFAULT_MAX_FILES
              ? "SESSION_FULL"
              : "TOO_LARGE");
    }
    saveMeasurement(
        principal,
        upload,
        () ->
            uploads.saveTotals(
                upload.id(), token, chosen, counter.rows(), counter.pieces(), clock.instant()));
    return chosen;
  }

  private void requireAllowed(StaffPrincipal principal, Upload upload) {
    gate.require(principal, null);
    guard.requireTypeAllowed(principal, upload.targetType());
  }

  private void saveMeasurement(StaffPrincipal principal, Upload upload, BooleanSupplier save) {
    transaction.executeWithoutResult(
        status -> {
          officeLock.lockShared(upload.officeId());
          requireAllowed(principal, upload);
          if (!save.getAsBoolean()) {
            throw new Abandoned();
          }
        });
  }

  private void store(StaffPrincipal principal, Upload upload, int token, Piece piece) {
    requireAllowed(principal, upload);
    byte[] content = piece.bytes();
    var prepared =
        uploadService.inspectBatch(
            upload.targetType(),
            content,
            pieceName(upload.fileName(), piece),
            upload.newObjectKey());
    AtomicBoolean committing = new AtomicBoolean();
    try {
      cleaner.storeUploadPart(
          upload.id(),
          prepared.key(),
          content,
          transaction,
          () -> {
            officeLock.lockShared(upload.officeId());
            requireAllowed(principal, upload);
            if (!uploads.advance(
                upload.id(), token, piece.number(), piece.rowCount(), clock.instant())) {
              throw new Abandoned();
            }
            sessionService.requireRoom(principal, upload.sessionId());
            uploadService.registerBatch(
                principal, upload.targetType(), upload.sessionId(), prepared);
            committing.set(true);
            return true;
          });
    } catch (RuntimeException failure) {
      if (committing.get()) {
        cleaner.deleteAfterCommit(
            List.of(new PendingFile(PendingFiles.Kind.UPLOAD_PART, upload.id(), prepared.key())));
      }
      throw failure;
    }
  }

  static String pieceName(String fileName, Piece piece) {
    int dot = fileName.lastIndexOf('.');
    boolean workbook = isWorkbook(fileName);
    String suffix =
        (workbook ? " " + piece.sheetName() : "")
            + " "
            + piece.firstRow()
            + "-"
            + piece.lastRow()
            + "행.csv";
    String base = dot < 0 ? fileName : fileName.substring(0, dot);
    int room = Math.max(1, FILE_NAME_MAX - suffix.length());
    return base.substring(0, Math.min(base.length(), room)) + suffix;
  }

  private static boolean exceedsWorkbook(Upload upload, BusinessException exception) {
    return exception.getErrorCode() == ErrorCode.IMPORT_LIMIT_EXCEEDED
        && isWorkbook(upload.fileName())
        && exception.getFieldErrors().stream()
            .anyMatch(item -> SpreadsheetParser.CONTENT_FIELD.equals(item.field()));
  }

  private static boolean isWorkbook(String fileName) {
    return fileName.toLowerCase(Locale.ROOT).endsWith(".xlsx");
  }

  private static String code(ErrorCode code) {
    return switch (code) {
      case FORBIDDEN, RESOURCE_NOT_FOUND -> "PERMISSION_REVOKED";
      case OFFICE_WRITE_RESTRICTED, SUBPROCESSING_CONSENT_REQUIRED -> code.name();
      case ENCRYPTED_FILE_REJECTED -> "ENCRYPTED_FILE";
      case UNSUPPORTED_FILE_TYPE -> "UNSUPPORTED_FILE";
      case IMPORT_LIMIT_EXCEEDED -> "TOO_LARGE";
      default -> ImportUploadRepository.INTERNAL_ERROR;
    };
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void destroy() {
    queue.shutdown();
  }
}
