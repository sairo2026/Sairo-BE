package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.request.ImportUploadCreateRequest;
import com.sairo.be.domain.migration.dto.response.ImportUploadResponse;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.mapper.ImportUploadMapper;
import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository.NewUpload;
import com.sairo.be.domain.migration.repository.ImportUploadRepository.Part;
import com.sairo.be.domain.migration.repository.ImportUploadRepository.Upload;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.AfterCommit;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class ImportLargeUploadService {

  static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
  private static final int SESSION_NAME_MAX = 100;
  private static final int SHEET_NAME_MAX = 255;
  private static final int RETRY_SECONDS = 2;
  private static final RateLimitRule PARTS =
      RateLimitRule.of("import-upload-part", 240, Duration.ofMinutes(1));

  private final ImportLargeUploadPolicy policy;
  private final ImportGuard guard;
  private final ImportUploadRepository uploads;
  private final ImportSessionRepository sessions;
  private final ImportSessionService sessionService;
  private final ImportUploadSplitter splitter;
  private final ImportWriteGate gate;
  private final PendingFileCleaner cleaner;
  private final AdvisoryLock advisoryLock;
  private final IdempotentRequests idempotentRequests;
  private final RequestRateLimiter limits;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final ImportNewFields newFields;
  private final Semaphore receiving;
  private final int waitSeconds;

  public ImportLargeUploadService(
      ImportLargeUploadPolicy policy,
      ImportGuard guard,
      ImportUploadRepository uploads,
      ImportSessionRepository sessions,
      ImportSessionService sessionService,
      ImportUploadSplitter splitter,
      ImportWriteGate gate,
      ObjectStorage objectStorage,
      PendingFiles pendingFiles,
      AdvisoryLock advisoryLock,
      IdempotentRequests idempotentRequests,
      RequestRateLimiter limits,
      TransactionTemplate transaction,
      Clock clock,
      ImportNewFields newFields,
      @Value("${sairo.part-upload-receive-slots:8}") int receiveSlots,
      @Value("${sairo.import.part-upload-wait-seconds:20}") int waitSeconds) {
    this.receiving = new Semaphore(receiveSlots, true);
    this.waitSeconds = waitSeconds;
    this.newFields = newFields;
    this.policy = policy;
    this.guard = guard;
    this.uploads = uploads;
    this.sessions = sessions;
    this.sessionService = sessionService;
    this.splitter = splitter;
    this.gate = gate;
    this.cleaner = new PendingFileCleaner(pendingFiles, objectStorage);
    this.advisoryLock = advisoryLock;
    this.idempotentRequests = idempotentRequests;
    this.limits = limits;
    this.transaction = transaction;
    this.clock = clock;
  }

  @Transactional
  public ImportUploadResponse create(
      StaffPrincipal principal, ImportUploadCreateRequest request, String key) {
    guard.requirePermission(principal, null);
    if (!policy.enabled()) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    gate.requireOfficeWritable(principal.officeId());
    ImportTargetType type = ImportUploadService.parseTargetType(request.targetType());
    newFields.requireAllowed(type);
    guard.requireTypeAllowed(principal, type);
    String fileName = fileName(request.fileName());
    if (request.size() == null || request.size() <= 0) {
      throw ImportRequestParser.invalid(
          "size", FieldErrorCode.OUT_OF_RANGE, "파일 크기는 1바이트 이상이어야 합니다.");
    }
    long size = request.size();
    String extension = fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    if (size > policy.maxBytes(extension)) {
      throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
    }
    String sha256 = request.sha256();
    if (sha256 == null || !SHA256.matcher(sha256).matches()) {
      throw ImportRequestParser.invalid(
          "sha256", FieldErrorCode.INVALID_FORMAT, "소문자 64자리 16진수여야 합니다.");
    }
    String sheetName = sheetName(request.sheetName());
    ObjectNode body =
        JsonNodeFactory.instance
            .objectNode()
            .put("fileName", fileName)
            .put("size", size)
            .put("sha256", sha256)
            .put("targetType", type.name())
            .put("sessionId", request.sessionId());
    if (sheetName != null) {
      body.put("sheetName", sheetName);
    }
    boolean confirmed = Boolean.TRUE.equals(request.confirmDuplicate());
    if (confirmed) {
      body.put("confirmDuplicate", true);
    }
    ImportSessionService.Receipt receipt =
        idempotentRequests.execute(
            principal,
            "import-upload-create",
            key,
            body,
            ImportSessionService.Receipt.class,
            () ->
                new ImportSessionService.Receipt(
                    open(
                        principal,
                        request.sessionId(),
                        type,
                        fileName,
                        size,
                        sha256,
                        sheetName,
                        confirmed)));
    return view(own(principal, receipt.id(), false));
  }

  private long open(
      StaffPrincipal principal,
      Long requestedSessionId,
      ImportTargetType type,
      String fileName,
      long size,
      String sha256,
      String sheetName,
      boolean confirmed) {
    lockSlots(principal);
    Optional<Upload> resumable =
        uploads.findResumable(
            principal.officeId(),
            principal.membershipId(),
            type,
            size,
            sha256,
            requestedSessionId,
            sheetName);
    if (resumable.isPresent()) {
      return resumable.get().id();
    }
    if (!confirmed) {
      requireNotUploaded(principal, requestedSessionId, type, size, sha256, sheetName);
    }
    requireSlot(principal);
    long sessionId;
    if (requestedSessionId == null) {
      sessionId =
          sessions.insertForUpload(
              principal.officeId(),
              principal.membershipId(),
              fileName.substring(0, Math.min(fileName.length(), SESSION_NAME_MAX)),
              clock.instant());
    } else {
      sessionId = requestedSessionId;
      sessionService.requireRoom(principal, sessionId);
    }
    int partBytes = ImportLargeUploadPolicy.PART_BYTES;
    return uploads.insert(
        new NewUpload(
            principal.officeId(),
            principal.membershipId(),
            sessionId,
            type,
            fileName,
            size,
            sha256,
            partBytes,
            (int) ((size + partBytes - 1) / partBytes),
            sheetName),
        clock.instant());
  }

  private void requireNotUploaded(
      StaffPrincipal principal,
      Long sessionId,
      ImportTargetType type,
      long size,
      String sha256,
      String sheetName) {
    uploads
        .findDuplicate(
            principal.officeId(),
            principal.membershipId(),
            type,
            size,
            sha256,
            sessionId,
            sheetName)
        .ifPresent(
            existing -> {
              throw BusinessException.withDetails(
                  ErrorCode.IMPORT_UPLOAD_ALREADY_EXISTS,
                  Map.of("existingUploadId", existing.id(), "existingStatus", existing.status()));
            });
  }

  private void lockSlots(StaffPrincipal principal) {
    advisoryLock.lockForTransaction("import-upload:" + principal.officeId());
  }

  private void requireSlot(StaffPrincipal principal) {
    if (uploads.countActive(principal.officeId())
        >= ImportLargeUploadPolicy.MAX_ACTIVE_PER_OFFICE) {
      throw new BusinessException(ErrorCode.RATE_LIMITED);
    }
  }

  public void part(
      StaffPrincipal principal, long uploadId, int index, InputStream input, long length) {
    gate.require(principal, null);
    limits.hit(PARTS, String.valueOf(principal.officeId()));
    Upload upload = own(principal, uploadId, false);
    requireUploadType(principal, upload);
    if (!upload.uploading()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (index < 0 || index >= upload.partCount()) {
      throw ImportRequestParser.invalid("index", FieldErrorCode.OUT_OF_RANGE, "조각 번호가 범위를 벗어났습니다.");
    }
    waitForSlot();
    try {
      store(principal, upload, index, input, length);
    } finally {
      receiving.release();
    }
  }

  private void waitForSlot() {
    boolean acquired;
    try {
      acquired = receiving.tryAcquire(waitSeconds, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BusinessException.rateLimited(RETRY_SECONDS);
    }
    if (!acquired) {
      throw BusinessException.rateLimited(RETRY_SECONDS);
    }
  }

  private void store(
      StaffPrincipal principal, Upload upload, int index, InputStream input, long length) {
    long uploadId = upload.id();
    byte[] content = read(input, length, upload.sizeOf(index));
    // 요청 본문을 받는 동안 소속·동의·구독이 바뀔 수 있다. 외부 저장 전과 최종 등록 시 모두 확인한다.
    gate.require(principal, null);
    requireUploadType(principal, upload);
    String sha256 = HmacSupport.sha256Hex(content);
    if (alreadyReceived(upload, index, sha256)) {
      return;
    }
    String key = upload.newObjectKey();
    cleaner.storeUploadPart(
        uploadId,
        key,
        content,
        transaction,
        () -> {
          gate.require(principal, null);
          Upload locked = own(principal, uploadId, true);
          requireUploadType(principal, locked);
          if (!locked.uploading()) {
            throw new BusinessException(ErrorCode.INVALID_TRANSITION);
          }
          if (alreadyReceived(locked, index, sha256)) {
            return false;
          }
          uploads.insertPart(uploadId, new Part(index, key, sha256), clock.instant());
          return true;
        });
  }

  // 권한의 공유 잠금을 상태와 시트 이름을 모두 읽을 때까지 유지한다.
  @Transactional
  public ImportUploadResponse get(StaffPrincipal principal, long uploadId) {
    guard.requirePermission(principal, null);
    Upload upload = own(principal, uploadId, false);
    guard.requireTypeAllowed(principal, upload.targetType());
    return view(upload);
  }

  @Transactional
  public ImportUploadResponse complete(
      StaffPrincipal principal, long uploadId, String requestedSheet) {
    guard.requirePermission(principal, null);
    gate.requireOfficeWritable(principal.officeId());
    String sheetName = sheetName(requestedSheet);
    lockSlots(principal);
    Upload upload = own(principal, uploadId, true);
    requireUploadType(principal, upload);
    if ("SPLITTING".equals(upload.status()) || "COMPLETED".equals(upload.status())) {
      if (sheetName != null && !sheetName.equals(upload.selectedSheet())) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      return view(upload);
    }
    if (!upload.uploading() && !upload.retryable()
        || uploads.parts(uploadId).size() != upload.partCount()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (sheetName == null && upload.sheetRequired()) {
      throw ImportRequestParser.invalid("sheetName", FieldErrorCode.REQUIRED, "가져올 시트를 골라 주세요.");
    }
    if (sheetName != null
        && !sheetName.equals(upload.selectedSheet())
        && !uploads.selectSheet(uploadId, sheetName)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!upload.uploading()) {
      requireSlot(principal);
    }
    uploads.startSplitting(uploadId, clock.instant());
    AfterCommit.run(() -> splitter.dispatch(uploadId));
    return view(own(principal, uploadId, false));
  }

  public void cancel(StaffPrincipal principal, long uploadId) {
    transaction.executeWithoutResult(
        status -> {
          guard.requirePermission(principal, null);
          Upload upload = own(principal, uploadId, true);
          guard.requireTypeAllowed(principal, upload.targetType());
          if ("COMPLETED".equals(upload.status())
              || policy.enabled() && "SPLITTING".equals(upload.status())) {
            throw new BusinessException(ErrorCode.INVALID_TRANSITION);
          }
          uploads.cancel(uploadId, clock.instant());
        });
    splitter.clearParts(uploadId);
  }

  private static String sheetName(String input) {
    if (input == null || input.isEmpty()) {
      return null;
    }
    if (input.length() > SHEET_NAME_MAX) {
      throw ImportRequestParser.invalid(
          "sheetName", FieldErrorCode.OUT_OF_RANGE, SHEET_NAME_MAX + "자 이하여야 합니다.");
    }
    return input;
  }

  private boolean alreadyReceived(Upload upload, int index, String sha256) {
    return alreadyReceived(uploads.parts(upload.id()), index, sha256);
  }

  static boolean alreadyReceived(List<Part> parts, int index, String sha256) {
    Optional<Part> received = parts.stream().filter(part -> part.partNo() == index).findFirst();
    if (received.isPresent() && !received.get().sha256().equals(sha256)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return received.isPresent();
  }

  private void requireUploadType(StaffPrincipal principal, Upload upload) {
    if (!policy.enabled()) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    newFields.requireAllowed(upload.targetType());
    guard.requireTypeAllowed(principal, upload.targetType());
  }

  private Upload own(StaffPrincipal principal, long uploadId, boolean lock) {
    return uploads
        .find(principal.officeId(), principal.membershipId(), uploadId, lock)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private ImportUploadResponse view(Upload upload) {
    List<Integer> received = uploads.parts(upload.id()).stream().map(Part::partNo).toList();
    return ImportUploadMapper.toResponse(upload, received, ImportLargeUploadPolicy.IDLE_LIMIT);
  }

  static byte[] read(InputStream input, long length, int expected) {
    byte[] content;
    try {
      content = length > expected ? new byte[0] : input.readNBytes(expected + 1);
    } catch (IOException e) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    if (content.length != expected) {
      throw ImportRequestParser.invalid(
          "body", FieldErrorCode.OUT_OF_RANGE, "조각 크기가 " + expected + "바이트여야 합니다.");
    }
    return content;
  }

  private String fileName(String input) {
    if (input == null || input.isBlank()) {
      throw ImportRequestParser.invalid("fileName", FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    String name = ImportUploadService.cleanFileName(input);
    int dot = name.lastIndexOf('.');
    if (dot < 0 || !policy.supports(name.substring(dot + 1).toLowerCase(Locale.ROOT))) {
      throw new BusinessException(ErrorCode.UNSUPPORTED_FILE_TYPE);
    }
    return name;
  }
}
