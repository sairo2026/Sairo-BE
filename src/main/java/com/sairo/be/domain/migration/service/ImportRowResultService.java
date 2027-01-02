package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.request.ImportContractEndDatesRequest;
import com.sairo.be.domain.migration.dto.response.ImportContractEndDatesResponse;
import com.sairo.be.domain.migration.dto.response.ImportRowResultsResponse;
import com.sairo.be.domain.migration.dto.response.ImportRowResultsResponse.FieldValue;
import com.sairo.be.domain.migration.dto.response.ImportRowResultsResponse.Issue;
import com.sairo.be.domain.migration.dto.response.ImportRowResultsResponse.Row;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.entity.ImportRowResult;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportRecordLinkRepository;
import com.sairo.be.domain.migration.repository.ImportRowCorrectionJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.PhoneNumbers;
import com.sairo.be.global.support.TimeRules;
import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class ImportRowResultService {

  private static final String TERM = "TERM";

  public static final int DEFAULT_SIZE = 50;
  public static final int MAX_SIZE = 100;
  private static final int VALUE_MAX = 10_000;
  private static final Set<ImportBatchStatus> READABLE =
      Set.of(
          ImportBatchStatus.EXECUTING,
          ImportBatchStatus.COMPLETED,
          ImportBatchStatus.FAILED,
          ImportBatchStatus.CANCELLED);
  private static final String BOM = "﻿";

  private final ImportGuard guard;
  private final ImportRowResultRepository rowResultRepository;
  private final ImportRecordLinkRepository linkRepository;
  private final ImportRowCorrectionJdbcRepository correctionRepository;
  private final ImportFileReader fileReader;
  private final ImportRowNormalizer normalizer;
  private final EntityManager entityManager;
  private final Clock clock;

  public ImportRowResultService(
      ImportGuard guard,
      ImportRowResultRepository rowResultRepository,
      ImportRecordLinkRepository linkRepository,
      ImportRowCorrectionJdbcRepository correctionRepository,
      ImportFileReader fileReader,
      ImportRowNormalizer normalizer,
      EntityManager entityManager,
      Clock clock) {
    this.clock = clock;
    this.guard = guard;
    this.rowResultRepository = rowResultRepository;
    this.linkRepository = linkRepository;
    this.correctionRepository = correctionRepository;
    this.fileReader = fileReader;
    this.normalizer = normalizer;
    this.entityManager = entityManager;
  }

  @Transactional
  public ImportRowResultsResponse list(
      StaffPrincipal principal, Long batchId, String outcomeInput, Integer page, Integer size) {
    ImportBatch batch = guard.find(principal.officeId(), batchId);
    requireReadable(batch);
    ImportRowOutcome outcome = parseOutcome(outcomeInput);
    int pageIndex = page == null ? 0 : page;
    int pageSize = size == null ? DEFAULT_SIZE : size;
    if (pageIndex < 0) {
      throw ImportRequestParser.invalid("page", FieldErrorCode.OUT_OF_RANGE, "0 이상이어야 합니다.");
    }
    if (pageSize < 1 || pageSize > MAX_SIZE) {
      throw ImportRequestParser.invalid(
          "size", FieldErrorCode.OUT_OF_RANGE, "1 이상 " + MAX_SIZE + " 이하여야 합니다.");
    }
    PageRequest request = PageRequest.of(pageIndex, pageSize, Sort.by("sourceRowNumber"));
    Page<ImportRowResult> found =
        outcome == null
            ? rowResultRepository.findByBatchId(batchId, request)
            : rowResultRepository.findByBatchIdAndResult(batchId, outcome, request);
    ImportLoadedData data =
        fileReader.loadWithCompletedMapping(batch).withSensitiveColumnsExcluded();
    Map<Integer, ParsedRow> byNumber = rowsByNumber(data);
    Map<Integer, Map<String, String>> corrections = correctionRepository.findByBatch(batchId);
    List<Row> rows = new ArrayList<>();
    for (ImportRowResult result : found.getContent()) {
      rows.add(
          toRow(
              batch,
              data,
              result,
              byNumber.get(result.getSourceRowNumber()),
              corrections.getOrDefault(result.getSourceRowNumber(), Map.of())));
    }
    var summary =
        new ImportRowResultsResponse.Summary(
            rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SUCCEEDED),
            rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.FAILED),
            rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SKIPPED));
    recheckSource(principal, batch);
    return new ImportRowResultsResponse(
        rows, summary, pageIndex, pageSize, found.getTotalElements());
  }

  @Transactional
  public Row correct(StaffPrincipal principal, Long batchId, int rowNumber, JsonNode body) {
    Map<String, String> input = parseCorrection(body);
    ImportBatch batch = guard.lock(principal.officeId(), batchId);
    guard.requirePermission(principal, batchId);
    guard.requireNotManagedBySupport(batchId);
    if (batch.getStatus() != ImportBatchStatus.COMPLETED
        && batch.getStatus() != ImportBatchStatus.FAILED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    ImportRowResult result =
        rowResultRepository
            .findByBatchIdAndSourceRowNumber(batchId, rowNumber)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (result.getResult() != ImportRowOutcome.FAILED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    ImportLoadedData data =
        fileReader.loadWithCompletedMapping(batch).withSensitiveColumnsExcluded();
    Set<String> mapped = data.columnByField().keySet();
    Set<String> correctable = new HashSet<>(data.correctableColumns());
    for (Map.Entry<String, String> entry : input.entrySet()) {
      String field = entry.getKey();
      String column =
          field.startsWith(ImportTargetFields.COLUMN_CORRECTION_PREFIX)
              ? field.substring(ImportTargetFields.COLUMN_CORRECTION_PREFIX.length())
              : data.columnByField().get(field);
      if (ImportLoadedData.HIDDEN_VALUE.equals(entry.getValue().strip())) {
        throw ImportRequestParser.invalid(
            "values." + field,
            FieldErrorCode.INVALID_VALUE,
            "화면에 가려 보여주는 안내 문구는 값으로 저장할 수 없습니다. 원래 값을 입력하거나 비워 주세요.");
      }
      boolean identityOnly = ImportTargetFields.isIdentityChecked(field);
      if (identityOnly
          && ImportSensitiveColumns.looksLikeSecretFor(field, column, entry.getValue())) {
        throw ImportRequestParser.invalid(
            "values." + field,
            FieldErrorCode.INVALID_VALUE,
            "주민등록번호 같은 민감 번호가 감지되어 저장할 수 없습니다. 지우거나 다른 값으로 바꿔 주세요.");
      }
      if (!identityOnly
          && ((column != null && ImportSensitiveColumns.blocksExtra(column, entry.getValue()))
              || (!ImportTargetFields.isPhone(field)
                  && ImportSensitiveColumns.holdsStrayNumber(entry.getValue())))) {
        throw ImportRequestParser.invalid(
            "values." + field,
            FieldErrorCode.INVALID_VALUE,
            "주민등록번호·카드번호·계좌번호 같은 민감 번호가 감지되어 저장할 수 없습니다. 지우거나 다른 값으로 바꿔 주세요.");
      }
      if (field.startsWith(ImportTargetFields.COLUMN_CORRECTION_PREFIX)) {
        if (!correctable.contains(column)) {
          throw ImportRequestParser.invalid(
              "values." + field, FieldErrorCode.NOT_ALLOWED, "고칠 수 있는 열이 아닙니다.");
        }
      } else if (!mapped.contains(field)
              && !ImportTargetFields.isConfirmable(batch.getTargetType(), field)
          || data.columnsOf(field).size() > 1) {
        throw ImportRequestParser.invalid(
            "values." + field, FieldErrorCode.NOT_ALLOWED, "이 이전에서 연결하지 않은 항목입니다.");
      }
    }
    Map<String, String> merged = new LinkedHashMap<>(correctionRepository.find(batchId, rowNumber));
    merged
        .entrySet()
        .removeIf(
            existing -> {
              String key = existing.getKey();
              String existingColumn =
                  key.startsWith(ImportTargetFields.COLUMN_CORRECTION_PREFIX)
                      ? key.substring(ImportTargetFields.COLUMN_CORRECTION_PREFIX.length())
                      : data.columnByField().get(key);
              String value = existing.getValue();
              if (value == null) {
                return false;
              }
              if (existingColumn == null) {
                return !ImportTargetFields.isConfirmable(batch.getTargetType(), key);
              }
              if (ImportTargetFields.isIdentityChecked(key)) {
                return ImportSensitiveColumns.looksLikeSecretFor(key, existingColumn, value);
              }
              return ImportSensitiveColumns.blocksExtra(existingColumn, value)
                  || (!ImportTargetFields.isPhone(key)
                      && ImportSensitiveColumns.holdsStrayNumber(value));
            });
    merged.putAll(input);
    correctionRepository.save(batchId, rowNumber, merged);
    return toRow(batch, data, result, rowsByNumber(data).get(rowNumber), merged);
  }

  @Transactional
  public ImportContractEndDatesResponse useTermAsEndDate(
      StaffPrincipal principal, Long batchId, ImportContractEndDatesRequest request) {
    if (request == null || !TERM.equals(request.source())) {
      throw ImportRequestParser.invalid("source", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
    List<Integer> rowNumbers = request.rowNumbers();
    if (rowNumbers == null
        || rowNumbers.isEmpty()
        || rowNumbers.stream().anyMatch(Objects::isNull)) {
      throw ImportRequestParser.invalid(
          "rowNumbers", FieldErrorCode.REQUIRED, "종료일을 적을 줄을 하나 이상 골라 주세요.");
    }
    if (rowNumbers.size() > SpreadsheetParser.MAX_ROWS) {
      throw ImportRequestParser.invalid(
          "rowNumbers",
          FieldErrorCode.OUT_OF_RANGE,
          "줄은 1개 이상 " + SpreadsheetParser.MAX_ROWS + "개 이하로 골라 주세요.");
    }
    ImportBatch batch = guard.lock(principal.officeId(), batchId);
    guard.requirePermission(principal, batchId);
    guard.requireNotManagedBySupport(batchId);
    guard.requireFileAvailable(batch);
    if (batch.getTargetType() != ImportTargetType.CONTRACT
        || (batch.getStatus() != ImportBatchStatus.COMPLETED
            && batch.getStatus() != ImportBatchStatus.FAILED)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    ImportLoadedData data =
        fileReader.loadWithCompletedMapping(batch).withSensitiveColumnsExcluded();
    Map<Integer, ParsedRow> byNumber = rowsByNumber(data);
    Map<Integer, Map<String, String>> corrections = correctionRepository.findByBatch(batchId);
    LocalDate today = TimeRules.displayDate(clock.instant());
    Set<Integer> chosen = new HashSet<>(rowNumbers);
    Map<Integer, Map<String, String>> changed = new LinkedHashMap<>();
    for (ImportRowResult result : rowResultRepository.findFailed(batchId)) {
      int rowNumber = result.getSourceRowNumber();
      ParsedRow parsed = byNumber.get(rowNumber);
      if (parsed == null || !chosen.contains(rowNumber)) {
        continue;
      }
      Map<String, String> before = corrections.getOrDefault(rowNumber, Map.of());
      NormalizedRow normalized =
          normalizer.normalize(
              ImportTargetType.CONTRACT,
              data.rawByField(parsed, before),
              data.columnByFieldMarked(),
              ImportTargetFields.autoSourceId(batchId, rowNumber),
              data.extras(parsed, before));
      ContractImportLinker.usableTermEnd(normalized, today)
          .ifPresent(
              day -> {
                Map<String, String> merged = new LinkedHashMap<>(before);
                merged.put(ImportTargetFields.CONTRACT_ENDED, "예");
                merged.put(ImportTargetFields.CONTRACT_ENDED_DATE, day.toString());
                changed.put(rowNumber, merged);
              });
    }
    correctionRepository.saveAll(batchId, changed);
    return new ImportContractEndDatesResponse(changed.size(), chosen.size() - changed.size());
  }

  @Transactional
  public byte[] failedRowsCsv(StaffPrincipal principal, Long batchId, boolean retry) {
    ImportBatch batch = guard.find(principal.officeId(), batchId);
    requireReadable(batch);
    ImportLoadedData data =
        fileReader.loadWithCompletedMapping(batch).withSensitiveColumnsExcluded();
    Map<Integer, ParsedRow> byNumber = rowsByNumber(data);
    Map<Integer, Map<String, String>> corrections = correctionRepository.findByBatch(batchId);
    StringBuilder out = new StringBuilder(BOM);
    List<String> header = new ArrayList<>(data.sheet().headers());
    if (!retry) {
      header.addFirst("원본 행 번호");
      header.add("실패 원인");
      header.add("고치는 방법");
    }
    appendLine(out, header);
    for (ImportRowResult result : rowResultRepository.findFailed(batchId)) {
      ParsedRow row = byNumber.get(result.getSourceRowNumber());
      List<String> cells = new ArrayList<>();
      if (!retry) {
        cells.add(String.valueOf(result.getSourceRowNumber()));
      }
      Map<String, String> rowCorrections =
          corrections.getOrDefault(result.getSourceRowNumber(), Map.of());
      ParsedRow effective = row == null ? null : data.corrected(row, rowCorrections);
      for (int index = 0; index < data.sheet().headers().size(); index++) {
        String cell = effective == null ? "" : effective.cell(index);
        String target = data.targetOf(data.sheet().headers().get(index));
        if (effective != null
            && target != null
            && data.columnsOf(target).size() == 1
            && rowCorrections.containsKey(target)) {
          cell = rowCorrections.get(target);
        }
        cells.add(effective == null ? "" : exportCell(data, index, cell));
      }
      if (!retry) {
        Row view = toRow(batch, data, result, row, rowCorrections);
        cells.add(view.issues().stream().map(Issue::message).collect(Collectors.joining(" / ")));
        cells.add(view.issues().stream().map(Issue::fix).collect(Collectors.joining(" / ")));
      }
      appendLine(out, cells);
    }
    byte[] csv = out.toString().getBytes(StandardCharsets.UTF_8);
    ImportBatch current = recheckSource(principal, batch);
    guard.requireVersion(current, batch.getVersion());
    return csv;
  }

  private ImportBatch recheckSource(StaffPrincipal principal, ImportBatch batch) {
    // 보존 기한이 지나면 버전 변경 없이 원본이 가려진다. 파일 처리 후 캐시된 배치를 빼고 다시 읽는다.
    entityManager.detach(batch);
    ImportBatch current = guard.lock(principal.officeId(), batch.getId());
    guard.requirePermission(principal, current.getId());
    guard.requireFileAvailable(current);
    requireReadable(current);
    return current;
  }

  private Row toRow(
      ImportBatch batch,
      ImportLoadedData data,
      ImportRowResult result,
      ParsedRow parsed,
      Map<String, String> corrections) {
    ImportTargetType type = batch.getTargetType();
    String label = null;
    String sourceId = null;
    String displayId = null;
    List<Issue> issues = List.of();
    List<FieldValue> fields = List.of();
    boolean ready = false;
    Long targetId = result.getMatchedEntityId();
    NormalizedRow normalized = null;
    Map<String, String> raw = null;
    if (parsed != null) {
      raw = new LinkedHashMap<>(data.rawByField(parsed, corrections));
      normalized =
          normalizer.normalize(
              type,
              raw,
              data.columnByFieldMarked(),
              ImportTargetFields.autoSourceId(batch.getId(), result.getSourceRowNumber()),
              data.extras(parsed, corrections));
      sourceId = normalized.sourceId();
      displayId = normalized.displaySourceId();
      Object name = normalized.values().get(ImportTargetFields.nameField(type));
      label =
          name == null
              ? null
              : ImportLoadedData.shown(
                  data.columnByFieldMarked().get(ImportTargetFields.nameField(type)),
                  ImportTargetFields.nameField(type),
                  name.toString());
    }
    ImportRowOutcome outcome = result.getResult();
    String linkSourceId = sourceId;
    String sourceIdField = ImportTargetFields.sourceIdField(type);
    if (raw != null
        && sourceIdField != null
        && (sourceId == null || sourceId.startsWith(ImportTargetFields.AUTO_SOURCE_ID_PREFIX))
        && raw.get(sourceIdField) != null
        && !raw.get(sourceIdField).isBlank()) {
      linkSourceId = raw.get(sourceIdField).strip();
    }
    if (outcome == ImportRowOutcome.SUCCEEDED && linkSourceId != null) {
      targetId =
          linkRepository
              .findByOfficeIdAndSourceSystemAndSourceTypeAndSourceId(
                  batch.getOfficeId(), data.mapping().getSourceSystem(), type, linkSourceId)
              .filter(link -> batch.getId().equals(link.getBatchId()))
              .map(link -> link.getTargetEntityId())
              .orElse(null);
    }
    if (outcome == ImportRowOutcome.FAILED) {
      if (normalized != null && normalized.hasError()) {
        issues = ImportFailureDescriber.describe(type, normalized.errorSummary());
      } else if (!corrections.isEmpty()) {
        ready = true;
      } else {
        issues = ImportFailureDescriber.describe(type, result.getFailureReason());
      }
      fields = fieldValues(type, data, raw, corrections, parsed);
    }
    return new Row(
        result.getSourceRowNumber(),
        outcome.name(),
        label,
        displayId,
        issues,
        result.getSkipReason() == null ? null : result.getSkipReason().name(),
        targetId,
        fields,
        ready);
  }

  private static List<FieldValue> fieldValues(
      ImportTargetType type,
      ImportLoadedData data,
      Map<String, String> raw,
      Map<String, String> corrections,
      ParsedRow parsed) {
    List<FieldValue> fields = new ArrayList<>();
    if (raw == null) {
      return fields;
    }
    for (ImportTargetField target : ImportTargetFields.forType(type)) {
      if (data.columnsOf(target.field()).isEmpty()
          && ImportTargetFields.isConfirmable(type, target.field())) {
        String value = corrections.get(target.field());
        fields.add(new FieldValue(target.field(), target.label(), value, value != null, null));
        continue;
      }
      if (data.columnByField().containsKey(target.field())
          && data.columnsOf(target.field()).size() == 1) {
        String value =
            ImportLoadedData.shown(
                data.columnByFieldMarked().get(target.field()),
                target.field(),
                raw.get(target.field()));
        fields.add(
            new FieldValue(
                target.field(),
                target.label(),
                value,
                corrections.containsKey(target.field()),
                suggestion(target.field(), value)));
      }
    }
    ParsedRow shown = parsed == null ? null : data.corrected(parsed, corrections);
    for (String column : data.correctableColumns()) {
      int index = data.sheet().headers().indexOf(column);
      String key = ImportTargetFields.COLUMN_CORRECTION_PREFIX + column;
      fields.add(
          new FieldValue(
              key,
              column,
              shown == null
                  ? null
                  : ImportLoadedData.shown(
                      column, ImportTargetFields.EXTRA_INFO, shown.cell(index)),
              corrections.containsKey(key),
              null));
    }
    return fields;
  }

  static String suggestion(String field, Object value) {
    return field != null && ImportTargetFields.isPhone(field) && value instanceof String text
        ? PhoneNumbers.restoreMobileLeadingZero(text).orElse(null)
        : null;
  }

  private static String exportCell(ImportLoadedData data, int index, String value) {
    String header = data.sheet().headers().get(index);
    return ImportLoadedData.shown(header, data.targetOf(header), value);
  }

  private static Map<Integer, ParsedRow> rowsByNumber(ImportLoadedData data) {
    Map<Integer, ParsedRow> byNumber = new HashMap<>();
    for (ParsedRow row : data.sheet().rows()) {
      byNumber.put(row.rowNumber(), row);
    }
    return byNumber;
  }

  private static void requireReadable(ImportBatch batch) {
    if (!READABLE.contains(batch.getStatus())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private static ImportRowOutcome parseOutcome(String input) {
    if (input == null || input.isBlank()) {
      return null;
    }
    try {
      return ImportRowOutcome.valueOf(input.strip());
    } catch (IllegalArgumentException e) {
      throw ImportRequestParser.invalid("outcome", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 값입니다.");
    }
  }

  private static Map<String, String> parseCorrection(JsonNode body) {
    ImportRequestParser.requireObject(body, Set.of("values"));
    JsonNode values = body.get("values");
    if (values == null || !values.isObject()) {
      throw ImportRequestParser.invalid("values", FieldErrorCode.TYPE_MISMATCH, "JSON 객체여야 합니다.");
    }
    if (values.isEmpty()) {
      throw ImportRequestParser.invalid("values", FieldErrorCode.REQUIRED, "고친 값을 하나 이상 보내야 합니다.");
    }
    Map<String, String> result = new LinkedHashMap<>();
    for (String name : values.propertyNames()) {
      JsonNode value = values.get(name);
      if (value == null || !value.isString()) {
        throw ImportRequestParser.invalid(
            "values." + name, FieldErrorCode.TYPE_MISMATCH, "문자열이어야 합니다.");
      }
      if (value.asString().length() > VALUE_MAX) {
        throw ImportRequestParser.invalid(
            "values." + name, FieldErrorCode.TOO_LONG, VALUE_MAX + "자 이하여야 합니다.");
      }
      result.put(name, value.asString());
    }
    return result;
  }

  private static void appendLine(StringBuilder out, List<String> cells) {
    out.append(cells.stream().map(ImportRowResultService::csvCell).collect(Collectors.joining(",")))
        .append("\r\n");
  }

  /** 부호가 붙은 값은 문자열 전체가 숫자일 때만 그대로 내보낸다. 숫자로 시작해도 뒤에 수식이 붙으면 접두 따옴표를 붙인다. */
  private static final java.util.regex.Pattern PLAIN_NUMBER =
      java.util.regex.Pattern.compile("[+-][0-9]+(\\.[0-9]+)?");

  static String csvCell(String value) {
    String text = value == null ? "" : value;
    // CSV 파서는 수식 앞 작은따옴표가 한두 개일 때 하나를 벗긴 뒤 외곽 공백을 정리한다.
    // 원래 두 개인 값은 선행 공백으로 보호 접두사와 구별한다. 일반 파일의 해석은 바꾸지 않는다.
    if (text.startsWith("''") && ExportGenerationService.startsLikeFormula(text.substring(2))) {
      text = " " + text;
    } else if (isFormulaLike(text)
        || (text.length() > 1
            && text.charAt(0) == '\''
            && ExportGenerationService.startsLikeFormula(text.substring(1)))) {
      text = "'" + text;
    }
    if (text.contains(",")
        || text.contains("\"")
        || text.contains("\n")
        || text.contains("\r")
        || text.contains("\t")
        || text.contains(";")) {
      return "\"" + text.replace("\"", "\"\"") + "\"";
    }
    return text;
  }

  private static boolean isFormulaLike(String text) {
    if (text.isEmpty()) {
      return false;
    }
    char first = text.charAt(0);
    if ((first == '+' || first == '-') && PLAIN_NUMBER.matcher(text).matches()) {
      return false;
    }
    return ExportGenerationService.startsLikeFormula(text);
  }
}
