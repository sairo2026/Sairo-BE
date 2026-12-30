package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository.Part;
import com.sairo.be.domain.migration.repository.ImportUploadRepository.Upload;
import com.sairo.be.domain.migration.service.ImportPieceWriter.Piece;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.LogMasking;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
  private static final String TEMP_PREFIX = "sairo-import-";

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
  private final ImportSupportJdbcRepository members;
  private final ImportGuard guard;
  private final ImportWriteGate gate;
  private final ImportUploadService uploadService;
  private final ObjectStorage objectStorage;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final ImportJobExecutor importExecutor;
  private final ExecutorService worker;

  public ImportUploadSplitter(
      ImportUploadRepository uploads,
      ImportSessionRepository sessions,
      ImportSupportJdbcRepository members,
      ImportGuard guard,
      ImportWriteGate gate,
      ImportUploadService uploadService,
      ObjectStorage objectStorage,
      PlatformTransactionManager transactionManager,
      Clock clock,
      ImportJobExecutor importExecutor) {
    this.uploads = uploads;
    this.sessions = sessions;
    this.members = members;
    this.guard = guard;
    this.gate = gate;
    this.uploadService = uploadService;
    this.objectStorage = objectStorage;
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
    this.importExecutor = importExecutor;
    this.worker =
        Executors.newSingleThreadExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "import-split");
              thread.setDaemon(true);
              return thread;
            });
  }

  public void dispatch(long uploadId) {
    Runnable guarded =
        () -> {
          try {
            split(uploadId);
          } catch (RuntimeException exception) {
            log.error(
                "큰 파일 나누기가 중단됐습니다. 잠시 뒤 이어서 처리합니다. uploadId={} failureType={} sqlState={}",
                uploadId,
                exception.getClass().getSimpleName(),
                LogMasking.sqlState(exception));
          }
        };
    if (importExecutor instanceof SynchronousImportJobExecutor) {
      importExecutor.submit(guarded);
    } else {
      worker.execute(guarded);
    }
  }

  public void deleteParts(long uploadId) {
    deleteParts(uploadId, () -> false);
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
    try {
      for (Part part : uploads.leftoverParts(uploadId)) {
        if (expired.getAsBoolean()) {
          return false;
        }
        objectStorage.delete(part.objectKey(), DELETE_TIMEOUT);
        deleted.add(part.partNo());
      }
      return true;
    } finally {
      uploads.deletePartRows(uploadId, deleted);
    }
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
      finish(upload, token, ImportUploadRepository.INTERNAL_ERROR);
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
      failure = code(exception.getErrorCode());
    } catch (IOException | RuntimeException exception) {
      log.error(
          "큰 파일을 나누지 못했습니다. uploadId={} failureType={} sqlState={}",
          uploadId,
          exception.getClass().getSimpleName(),
          LogMasking.sqlState(exception));
      failure = ImportUploadRepository.INTERNAL_ERROR;
    }
    finish(upload, token, failure);
  }

  private void finish(Upload upload, int token, String failure) {
    if (uploads.finish(upload.id(), token, failure, clock.instant())
        && !ImportUploadRepository.INTERNAL_ERROR.equals(failure)) {
      deleteParts(upload.id());
    }
  }

  private void splitClaimed(Upload upload, int token) throws IOException {
    StaffPrincipal principal =
        members
            .findMemberPrincipal(upload.membershipId(), upload.officeId())
            .orElseThrow(() -> new Rejected("PERMISSION_REVOKED"));
    Progress progress = new Progress(upload.id(), token);
    Path file = Files.createTempFile(TEMP_PREFIX, ".part");
    try {
      assemble(upload, file, progress);
      int total = upload.totalFiles() == null ? measure(upload, token, file, progress) : -1;
      if (total == 0) {
        throw new Rejected("NO_ROWS");
      }
      SpreadsheetParser.stream(
          file,
          upload.fileName(),
          new ImportPieceWriter(
              piece -> {
                if (piece.number() > upload.createdFiles()) {
                  store(principal, upload, token, piece);
                }
                progress.tick();
              }));
    } finally {
      Files.deleteIfExists(file);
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

  private int measure(Upload upload, int token, Path file, Progress progress) {
    ImportPieceWriter counter = new ImportPieceWriter(piece -> progress.tick());
    SpreadsheetParser.stream(file, upload.fileName(), counter);
    if (sessions.countFiles(upload.sessionId()) + counter.pieces()
        > ImportSessionService.MAX_FILES) {
      throw new Rejected("TOO_LARGE");
    }
    if (!uploads.saveTotals(
        upload.id(), token, counter.rows(), counter.pieces(), clock.instant())) {
      throw new Abandoned();
    }
    return counter.pieces();
  }

  private void store(StaffPrincipal principal, Upload upload, int token, Piece piece) {
    transaction.executeWithoutResult(
        status -> {
          if (!uploads.advance(
              upload.id(), token, piece.number(), piece.rowCount(), clock.instant())) {
            throw new Abandoned();
          }
          gate.require(principal, null);
          guard.requireTypeAllowed(principal, upload.targetType());
          uploadService.createBatch(
              principal,
              upload.targetType(),
              piece.bytes(),
              pieceName(upload.fileName(), piece),
              upload.sessionId());
        });
  }

  static String pieceName(String fileName, Piece piece) {
    int dot = fileName.lastIndexOf('.');
    boolean workbook = fileName.toLowerCase(Locale.ROOT).endsWith(".xlsx");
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
    worker.shutdown();
  }
}
