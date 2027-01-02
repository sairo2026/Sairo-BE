package com.sairo.be.domain.migration.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.migration.dto.request.ImportSheetFileRequest;
import com.sairo.be.domain.migration.dto.request.ImportSheetSelectRequest;
import com.sairo.be.domain.migration.dto.response.ImportBatchStatusResponse;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportSheetInfo;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.mapper.ImportBatchMapper;
import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.service.parser.ParsedFile;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.IdempotentRequests;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

@Profile("!migrate")
@Service
public class ImportUploadService {

  private static final int FILE_NAME_MAX = 255;
  private static final String GOOGLE_SHEET_OPERATION = "POST /api/import-batches/google-sheets";
  private static final Pattern RECEIPT_KEY =
      Pattern.compile(
          "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}",
          Pattern.CASE_INSENSITIVE);

  private final ImportBatchRepository batchRepository;
  private final ImportBatchJdbcRepository jdbcRepository;
  private final ImportGuard guard;
  private final ObjectStorage objectStorage;
  private final ImportStoredFiles storedFiles;
  private final IdempotentRequests idempotentRequests;

  private final OfficeConsentRestriction consentRestriction;
  private final ImportSessionService sessionService;
  private final ImportNewFields newFields;
  private final ImportSessionPolicy sessionPolicy;
  private final ImportWriteGate writeGate;

  public ImportUploadService(
      ImportBatchRepository batchRepository,
      ImportBatchJdbcRepository jdbcRepository,
      ImportGuard guard,
      ObjectStorage objectStorage,
      ImportStoredFiles storedFiles,
      IdempotentRequests idempotentRequests,
      OfficeConsentRestriction consentRestriction,
      ImportSessionService sessionService,
      ImportNewFields newFields,
      ImportSessionPolicy sessionPolicy,
      ImportWriteGate writeGate) {
    this.writeGate = writeGate;
    this.sessionPolicy = sessionPolicy;
    this.newFields = newFields;
    this.sessionService = sessionService;
    this.consentRestriction = consentRestriction;
    this.batchRepository = batchRepository;
    this.jdbcRepository = jdbcRepository;
    this.guard = guard;
    this.objectStorage = objectStorage;
    this.storedFiles = storedFiles;
    this.idempotentRequests = idempotentRequests;
  }

  @Transactional
  public ImportBatchStatusResponse upload(
      StaffPrincipal principal, MultipartFile file, String targetType, String idempotencyKey) {
    return upload(principal, file, targetType, null, idempotencyKey);
  }

  @Transactional
  public ImportBatchStatusResponse upload(
      StaffPrincipal principal,
      MultipartFile file,
      String targetTypeInput,
      Long sessionId,
      String idempotencyKey) {
    ImportTargetType targetType = requireAllowed(principal, targetTypeInput, idempotencyKey);
    if (file == null || file.isEmpty()) {
      throw ImportRequestParser.invalid("file", FieldErrorCode.REQUIRED, "파일이 필요합니다.");
    }
    if (file.getSize() > SpreadsheetParser.MAX_BYTES) {
      throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
    }
    byte[] content = read(file);
    if (content.length > SpreadsheetParser.MAX_BYTES) {
      throw new BusinessException(ErrorCode.FILE_TOO_LARGE);
    }
    String fileName = fileName(file);
    if (sessionId != null) {
      sessionPolicy.requireEnabled();
    }
    if (idempotencyKey == null) {
      return addBatch(principal, targetType, content, fileName, sessionId);
    }
    ObjectNode fingerprint =
        JsonNodeFactory.instance
            .objectNode()
            .put("targetType", targetType.name())
            .put("fileName", fileName)
            .put("fileSha256", HmacSupport.sha256Hex(content));
    if (sessionId != null) {
      fingerprint.put("sessionId", sessionId);
    }
    return createOnce(
        principal,
        "POST /api/import-batches",
        idempotencyKey,
        fingerprint,
        () -> addBatch(principal, targetType, content, fileName, sessionId).batchId());
  }

  @Transactional
  public Optional<ImportBatchStatusResponse> beforeGoogleSheet(
      StaffPrincipal principal,
      String targetTypeInput,
      Long sessionId,
      String idempotencyKey,
      JsonNode fingerprint) {
    requireAllowed(principal, targetTypeInput, idempotencyKey);
    Optional<ImportBatchStatusResponse> earlier =
        idempotencyKey == null
            ? Optional.empty()
            : idempotentRequests
                .replay(
                    principal,
                    GOOGLE_SHEET_OPERATION,
                    idempotencyKey.toLowerCase(Locale.ROOT),
                    fingerprint,
                    Long.class)
                .map(batchId -> status(principal, batchId));
    if (earlier.isEmpty()) {
      requireRoom(principal, sessionId);
    }
    return earlier;
  }

  @Transactional
  public ImportBatchStatusResponse receiveGoogleSheet(
      StaffPrincipal principal,
      byte[] content,
      String fileName,
      String targetTypeInput,
      Long sessionId,
      String idempotencyKey,
      JsonNode fingerprint,
      Runnable beforeCommit) {
    writeGate.require(principal, null);
    ImportTargetType targetType = requireAllowed(principal, targetTypeInput, idempotencyKey);
    if (sessionId != null) {
      sessionPolicy.requireEnabled();
    }
    ImportBatchStatusResponse batch =
        idempotencyKey == null
            ? addBatch(principal, targetType, content, fileName, sessionId)
            : createOnce(
                principal,
                GOOGLE_SHEET_OPERATION,
                idempotencyKey,
                fingerprint,
                () -> addBatch(principal, targetType, content, fileName, sessionId).batchId());
    beforeCommit.run();
    return batch;
  }

  private ImportTargetType requireAllowed(
      StaffPrincipal principal, String targetTypeInput, String idempotencyKey) {
    guard.requirePermission(principal, null);
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    ImportTargetType targetType = parseTargetType(targetTypeInput);
    newFields.requireAllowed(targetType);
    guard.requireTypeAllowed(principal, targetType);
    if (idempotencyKey != null && !RECEIPT_KEY.matcher(idempotencyKey).matches()) {
      throw ImportRequestParser.invalid(
          IdempotentRequests.HEADER, FieldErrorCode.INVALID_FORMAT, "UUID v4 형식이어야 합니다.");
    }
    return targetType;
  }

  private void requireRoom(StaffPrincipal principal, Long sessionId) {
    if (sessionId != null) {
      sessionPolicy.requireEnabled();
      sessionService.requireRoom(principal, sessionId);
    }
  }

  private ImportBatchStatusResponse createOnce(
      StaffPrincipal principal,
      String operation,
      String idempotencyKey,
      JsonNode fingerprint,
      Supplier<Long> creation) {
    return status(
        principal,
        idempotentRequests.execute(
            principal,
            operation,
            idempotencyKey.toLowerCase(Locale.ROOT),
            fingerprint,
            Long.class,
            200,
            creation));
  }

  private ImportBatchStatusResponse status(StaffPrincipal principal, long batchId) {
    return ImportBatchMapper.toStatus(
        guard.find(principal.officeId(), batchId), jdbcRepository.findSheets(batchId));
  }

  private ImportBatchStatusResponse addBatch(
      StaffPrincipal principal,
      ImportTargetType targetType,
      byte[] content,
      String fileName,
      Long sessionId) {
    if (sessionId != null) {
      sessionService.requireRoom(principal, sessionId);
    }
    return createBatch(principal, targetType, content, fileName, sessionId);
  }

  @Transactional
  public ImportBatchStatusResponse addSheet(
      StaffPrincipal principal,
      Long batchId,
      ImportSheetFileRequest request,
      String idempotencyKey) {
    newFields.requireSheetFiles();
    ImportTargetType targetType = requireAllowed(principal, request.targetType(), idempotencyKey);
    guard.requirePermission(principal, batchId);
    if (request.sheetName() == null || request.sheetName().isBlank()) {
      throw ImportRequestParser.invalid("sheetName", FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    if (idempotencyKey == null) {
      return copySheet(principal, batchId, request.sheetName(), targetType);
    }
    return createOnce(
        principal,
        "POST /api/import-batches/{batchId}/sheet-files",
        idempotencyKey,
        JsonNodeFactory.instance
            .objectNode()
            .put("batchId", batchId)
            .put("sheetName", request.sheetName())
            .put("targetType", targetType.name()),
        () -> copySheet(principal, batchId, request.sheetName(), targetType).batchId());
  }

  private ImportBatchStatusResponse copySheet(
      StaffPrincipal principal, Long batchId, String sheetName, ImportTargetType targetType) {
    ImportBatch source = guard.find(principal.officeId(), batchId);
    guard.requireNotManagedBySupport(batchId);
    requireRoom(principal, source.getSessionId());
    if (sheetName.equals(source.getSelectedSheetName()) && targetType == source.getTargetType()) {
      throw ImportRequestParser.invalid(
          "sheetName", FieldErrorCode.INVALID_VALUE, "이 가져오기에서 이미 고른 시트입니다.");
    }
    if (source.getFileDeletedAt() != null) {
      throw new BusinessException(ErrorCode.IMPORT_FILE_DELETED);
    }
    byte[] content =
        objectStorage
            .find(source.getFileObjectKey())
            .orElseThrow(() -> new BusinessException(ErrorCode.IMPORT_FILE_DELETED));
    return createBatch(
        principal, targetType, content, source.getFileName(), source.getSessionId(), sheetName);
  }

  public ImportBatchStatusResponse createBatch(
      StaffPrincipal principal,
      ImportTargetType targetType,
      byte[] content,
      String fileName,
      Long sessionId) {
    return createBatch(principal, targetType, content, fileName, sessionId, null);
  }

  private ImportBatchStatusResponse createBatch(
      StaffPrincipal principal,
      ImportTargetType targetType,
      byte[] content,
      String fileName,
      Long sessionId,
      String sheetName) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("가져오기 파일을 등록하려면 트랜잭션이 필요합니다.");
    }
    PreparedBatch prepared = prepareBatch(principal, targetType, content, fileName, sheetName);
    try (var file = storedFiles.pending(prepared.key())) {
      file.bind();
      return registerBatch(principal, targetType, sessionId, prepared);
    }
  }

  record PreparedBatch(
      String key, String fileName, String selectedSheet, List<ImportSheetInfo> sheets) {}

  private PreparedBatch prepareBatch(
      StaffPrincipal principal,
      ImportTargetType targetType,
      byte[] content,
      String fileName,
      String sheetName) {
    PreparedBatch prepared =
        inspectBatch(
            targetType,
            content,
            fileName,
            sheetName,
            "import-batches/"
                + principal.officeId()
                + "/"
                + UUID.randomUUID()
                + extension(fileName));
    try {
      objectStorage.put(prepared.key(), content, contentType(fileName));
      return prepared;
    } catch (RuntimeException | Error failure) {
      objectStorage.delete(prepared.key());
      throw failure;
    }
  }

  PreparedBatch inspectBatch(
      ImportTargetType targetType, byte[] content, String fileName, String key) {
    return inspectBatch(targetType, content, fileName, null, key);
  }

  private static PreparedBatch inspectBatch(
      ImportTargetType targetType, byte[] content, String fileName, String sheetName, String key) {
    ParsedFile parsed = SpreadsheetParser.parse(content, fileName, null);
    String selectedSheet =
        sheetName == null ? initialSheet(parsed, targetType) : filledSheet(parsed, sheetName);
    List<ImportSheetInfo> sheets =
        parsed.sheets().stream()
            .map(
                sheet ->
                    new ImportSheetInfo(
                        sheet.name(),
                        sheet.rowCount(),
                        sheet.columnCount(),
                        headerHash(sheet.headers())))
            .toList();
    return new PreparedBatch(key, fileName, selectedSheet, sheets);
  }

  ImportBatchStatusResponse registerBatch(
      StaffPrincipal principal,
      ImportTargetType targetType,
      Long sessionId,
      PreparedBatch prepared) {
    ImportBatch uploaded =
        ImportBatch.upload(
            principal.officeId(),
            principal.membershipId(),
            targetType,
            prepared.key(),
            prepared.fileName(),
            prepared.selectedSheet());
    uploaded.joinSession(sessionId);
    ImportBatch batch = batchRepository.saveAndFlush(uploaded);
    jdbcRepository.saveSheets(batch.getId(), prepared.sheets());
    return ImportBatchMapper.toStatus(batch, prepared.sheets());
  }

  static String initialSheet(ParsedFile file, ImportTargetType type) {
    // 두 입력 양식은 반대쪽 시트의 제목 행도 포함한다. 잘못된 종류로 대신 가져오지 않는다.
    if (type != ImportTargetType.CONTRACT
        && file.find("고객").filter(s -> s.headers().contains("고객명")).isPresent()
        && file.find("매물").filter(s -> s.headers().contains("매물명")).isPresent()) {
      var target = file.find(type == ImportTargetType.CUSTOMER ? "고객" : "매물").orElseThrow();
      requireRows(target.rowCount());
      return target.name();
    }
    return file.sheets().stream()
        .filter(sheet -> sheet.rowCount() > 0)
        .findFirst()
        .orElseThrow(
            () ->
                ImportRequestParser.invalid(
                    "file", FieldErrorCode.INVALID_VALUE, "제목 행 아래에 가져올 자료를 입력해 주세요."))
        .name();
  }

  private static String filledSheet(ParsedFile file, String name) {
    var sheet =
        file.find(name)
            .orElseThrow(
                () ->
                    ImportRequestParser.invalid(
                        "sheetName", FieldErrorCode.NOT_ALLOWED, "업로드한 파일에 없는 시트입니다."));
    requireRows(sheet.rowCount());
    return sheet.name();
  }

  private static void requireRows(int rows) {
    if (rows == 0) {
      throw ImportRequestParser.invalid(
          "sheetName", FieldErrorCode.INVALID_VALUE, "선택한 시트에 가져올 자료가 없습니다.");
    }
  }

  @Transactional
  public ImportBatchStatusResponse selectSheet(
      StaffPrincipal principal, Long batchId, long expectedVersion, JsonNode body) {
    ImportSheetSelectRequest request = ImportRequestParser.sheetSelect(body);
    ImportBatch batch = guard.lock(principal.officeId(), batchId);
    guard.requirePermission(principal, batchId);
    guard.requireNotManagedBySupport(batchId);
    guard.requireEditable(batch);
    guard.requireVersion(batch, expectedVersion);
    List<ImportSheetInfo> sheets = jdbcRepository.findSheets(batchId);
    ImportSheetInfo selected =
        sheets.stream()
            .filter(sheet -> sheet.name().equals(request.sheetName()))
            .findFirst()
            .orElseThrow(
                () ->
                    ImportRequestParser.invalid(
                        "sheetName", FieldErrorCode.NOT_ALLOWED, "업로드한 파일에 없는 시트입니다."));
    requireRows(selected.rowCount());
    if (request.sheetName().equals(batch.getSelectedSheetName())) {
      return ImportBatchMapper.toStatus(batch, sheets);
    }
    batch.selectSheet(request.sheetName());
    ImportBatch saved = batchRepository.saveAndFlush(batch);
    return ImportBatchMapper.toStatus(saved, sheets);
  }

  private static String headerHash(List<String> headers) {
    return HmacSupport.sha256Hex(String.join("\u0000", headers).getBytes(StandardCharsets.UTF_8));
  }

  static ImportTargetType parseTargetType(String input) {
    if (input == null || input.isBlank()) {
      throw ImportRequestParser.invalid("targetType", FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    try {
      return ImportTargetType.valueOf(input.strip());
    } catch (IllegalArgumentException e) {
      throw ImportRequestParser.invalid("targetType", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
  }

  private static byte[] read(MultipartFile file) {
    try {
      return file.getBytes();
    } catch (IOException e) {
      throw ImportRequestParser.invalid("file", FieldErrorCode.INVALID_FORMAT, "파일을 읽을 수 없습니다.");
    }
  }

  private static String fileName(MultipartFile file) {
    String original = file.getOriginalFilename();
    if (original == null || original.isBlank()) {
      return "upload";
    }
    return cleanFileName(original);
  }

  static String cleanFileName(String original) {
    String name = original.replace('\\', '/');
    name = name.substring(name.lastIndexOf('/') + 1).strip();
    if (name.length() > FILE_NAME_MAX) {
      String extension = extension(name);
      name = name.substring(0, FILE_NAME_MAX - extension.length()) + extension;
    }
    return name.isEmpty() ? "upload" : name;
  }

  private static String extension(String fileName) {
    int dot = fileName.lastIndexOf('.');
    return dot < 0 ? "" : fileName.substring(dot).toLowerCase(Locale.ROOT);
  }

  private static String contentType(String fileName) {
    return switch (extension(fileName)) {
      case ".csv" -> "text/csv";
      case ".xls" -> "application/vnd.ms-excel";
      default -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    };
  }
}
