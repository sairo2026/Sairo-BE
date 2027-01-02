package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.request.ImportMappingConfirmRequest;
import com.sairo.be.domain.migration.dto.response.ImportMappingConfirmResponse;
import com.sairo.be.domain.migration.dto.response.ImportMappingSuggestionResponse;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportMappingVersion;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.mapper.ImportBatchMapper;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportMappingItemRepository;
import com.sairo.be.domain.migration.repository.ImportMappingVersionRepository;
import com.sairo.be.domain.migration.service.HeaderMappingSuggester.Suggestion;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.InputRules;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class ImportMappingService {

  private static final int SAMPLE_LIMIT = 3;

  private final ImportGuard guard;
  private final ImportBatchRepository batchRepository;
  private final ImportMappingVersionRepository versionRepository;
  private final ImportMappingItemRepository itemRepository;
  private final ImportFileReader fileReader;
  private final HeaderMappingSuggester suggester;
  private final TransactionTemplate transactionTemplate;
  private final ImportNewFields newFields;

  public ImportMappingService(
      ImportGuard guard,
      ImportBatchRepository batchRepository,
      ImportMappingVersionRepository versionRepository,
      ImportMappingItemRepository itemRepository,
      ImportFileReader fileReader,
      HeaderMappingSuggester suggester,
      TransactionTemplate transactionTemplate,
      ImportNewFields newFields) {
    this.newFields = newFields;
    this.guard = guard;
    this.batchRepository = batchRepository;
    this.versionRepository = versionRepository;
    this.itemRepository = itemRepository;
    this.fileReader = fileReader;
    this.suggester = suggester;
    this.transactionTemplate = transactionTemplate;
  }

  public ImportMappingSuggestionResponse suggestion(StaffPrincipal principal, Long batchId) {
    ImportBatch batch = guard.find(principal.officeId(), batchId);
    ParsedSheet sheet = fileReader.readSelectedSheet(batch);
    List<Suggestion> suggestions =
        ImportSuggestionRefiner.refine(
            suggester.suggest(newFields.fields(batch.getTargetType()), sheet.headers()), sheet);
    Map<String, String> mapped = new HashMap<>();
    suggestions.forEach(item -> mapped.put(item.sourceColumn(), item.targetField()));
    if (batch.getStatus() == ImportBatchStatus.MAPPING
        || batch.getStatus() == ImportBatchStatus.PREVIEW) {
      versionRepository
          .findFirstByImportBatchIdOrderByVersionNoDesc(batchId)
          .ifPresent(
              version -> {
                mapped.clear();
                itemRepository
                    .findByMappingVersionIdOrderById(version.getId())
                    .forEach(item -> mapped.put(item.getSourceColumn(), item.getTargetField()));
              });
    }
    boolean preserves = ImportTargetFields.extraInfoField(batch.getTargetType()) != null;
    List<ImportMappingSuggestionResponse.SourceColumn> columns = new ArrayList<>();
    for (int index = 0; index < sheet.headers().size(); index++) {
      String header = sheet.headers().get(index);
      String target = mapped.get(header);
      String effectiveTarget = target;
      String disposition;
      String excludedReason = null;
      if (target != null && ImportTargetFields.isExtraInfo(target)) {
        disposition = "EXTRA_INFO";
        target = null;
      } else if (target != null && ImportTargetFields.isExcluded(target)) {
        disposition = "EXCLUDED";
        excludedReason = ImportTargetFields.excludedReason(target);
        target = null;
      } else if (target != null) {
        disposition = "MAPPED";
      } else if (!preserves) {
        disposition = "EXCLUDED";
        excludedReason = ImportTargetFields.EXCLUDE_NOT_NEEDED;
      } else {
        String implicit = implicitTarget(sheet, index);
        effectiveTarget = implicit;
        if (ImportTargetFields.isExcluded(implicit)) {
          disposition = "EXCLUDED";
          excludedReason = ImportTargetFields.excludedReason(implicit);
        } else {
          disposition = "EXTRA_INFO";
        }
      }
      columns.add(
          new ImportMappingSuggestionResponse.SourceColumn(
              header,
              samples(sheet, index, header, effectiveTarget),
              target,
              disposition,
              excludedReason));
    }
    return new ImportMappingSuggestionResponse(
        columns,
        suggestions.stream()
            .map(
                item ->
                    new ImportMappingSuggestionResponse.SuggestedMapping(
                        item.sourceColumn(),
                        item.targetField(),
                        item.confidence(),
                        item.reason(),
                        item.needsConfirmation()))
            .toList(),
        newFields.fields(batch.getTargetType()).stream()
            .map(
                field ->
                    new ImportMappingSuggestionResponse.AvailableTargetField(
                        field.field(), field.label(), field.type(), field.required()))
            .toList(),
        new ImportMappingSuggestionResponse.Capabilities(
            preserves,
            ImportTargetFields.excludeReasons(),
            List.of(
                ImportTargetFields.CUSTOMER_MEMO,
                ImportTargetFields.PROPERTY_MEMO,
                ImportTargetFields.PROPERTY_DESCRIPTION,
                ImportTargetFields.CONTRACT_MEMO),
            InputRules.BODY_MEMO_MAX),
        looksLike(principal, batch, sheet));
  }

  private String looksLike(StaffPrincipal principal, ImportBatch batch, ParsedSheet sheet) {
    List<ImportTargetType> usable =
        Arrays.stream(ImportTargetType.values())
            .filter(newFields::allows)
            .filter(
                type -> type != ImportTargetType.CONTRACT || principal.role() != StaffRole.DEPUTY)
            .toList();
    ImportTargetType found =
        ImportTypeHint.find(suggester, batch.getTargetType(), usable, sheet.headers());
    return found == null ? null : found.name();
  }

  static String implicitTarget(ParsedSheet sheet, int index) {
    String header = sheet.headers().get(index);
    if (ImportSensitiveColumns.isSensitiveHeader(header)) {
      return ImportTargetFields.EXCLUDED_PREFIX + ImportTargetFields.EXCLUDE_SENSITIVE;
    }
    for (ParsedRow row : sheet.rows()) {
      String value = row.cell(index);
      if (value != null && !value.strip().isEmpty()) {
        return ImportTargetFields.EXTRA_INFO;
      }
    }
    return ImportTargetFields.EXCLUDED_PREFIX + ImportTargetFields.EXCLUDE_EMPTY;
  }

  public ImportMappingConfirmResponse confirm(
      StaffPrincipal principal, Long batchId, long expectedVersion, JsonNode body) {
    ImportMappingConfirmRequest request = ImportRequestParser.mappingConfirm(body);
    ImportBatch source = guard.find(principal.officeId(), batchId);
    requireMemberMapping(source, expectedVersion);
    ParsedSheet sheet = fileReader.readSelectedSheet(source);
    return transactionTemplate.execute(
        status -> {
          ImportBatch batch = guard.lock(principal.officeId(), batchId);
          guard.requirePermission(principal, batchId);
          requireMemberMapping(batch, expectedVersion);
          if (!Objects.equals(source.getFileObjectKey(), batch.getFileObjectKey())
              || !Objects.equals(source.getSelectedSheetName(), batch.getSelectedSheetName())) {
            throw BusinessException.versionConflict(batch.getVersion());
          }
          return persistMapping(
              batch,
              request,
              sheet,
              versionNo ->
                  ImportMappingVersion.byMembership(
                      batch, versionNo, request.sourceSystem(), principal.membershipId()));
        });
  }

  private void requireMemberMapping(ImportBatch batch, long expectedVersion) {
    guard.requireNotManagedBySupport(batch.getId());
    guard.requireEditable(batch);
    guard.requireVersion(batch, expectedVersion);
  }

  @Transactional
  public ImportMappingConfirmResponse confirmByOperator(
      Long batchId, Long operatorId, ImportMappingConfirmRequest request) {
    ImportBatch batch =
        batchRepository
            .findForUpdateById(batchId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    guard.requireEditable(batch);
    return persistMapping(
        batch,
        request,
        fileReader.readSelectedSheet(batch),
        (versionNo) ->
            ImportMappingVersion.byOperator(batch, versionNo, request.sourceSystem(), operatorId));
  }

  private ImportMappingConfirmResponse persistMapping(
      ImportBatch batch,
      ImportMappingConfirmRequest request,
      ParsedSheet sheet,
      java.util.function.IntFunction<ImportMappingVersion> versionFactory) {
    validate(batch, request, sheet);
    Map<String, Double> suggested =
        suggester.suggest(newFields.fields(batch.getTargetType()), sheet.headers()).stream()
            .collect(
                Collectors.toMap(
                    item -> item.sourceColumn() + '\n' + item.targetField(),
                    Suggestion::confidence,
                    (left, right) -> left));
    int versionNo = versionRepository.findMaxVersionNo(batch.getId()) + 1;
    ImportMappingVersion version = versionRepository.saveAndFlush(versionFactory.apply(versionNo));
    List<ImportMappingItem> items = new ArrayList<>();
    for (ImportMappingConfirmRequest.Mapping mapping : request.mappings()) {
      Double confidence = suggested.get(mapping.sourceColumn() + '\n' + mapping.targetField());
      items.add(
          ImportMappingItem.of(
              version.getId(),
              mapping.sourceColumn(),
              mapping.targetField(),
              confidence == null
                  ? null
                  : BigDecimal.valueOf(confidence).setScale(3, RoundingMode.HALF_UP)));
    }
    if (ImportTargetFields.extraInfoField(batch.getTargetType()) != null) {
      Set<String> covered =
          request.mappings().stream()
              .map(ImportMappingConfirmRequest.Mapping::sourceColumn)
              .collect(Collectors.toSet());
      for (int index = 0; index < sheet.headers().size(); index++) {
        String header = sheet.headers().get(index);
        if (!covered.contains(header)) {
          items.add(
              ImportMappingItem.of(version.getId(), header, implicitTarget(sheet, index), null));
        }
      }
    }
    itemRepository.saveAll(items);
    batch.confirmMapping(request.sourceSystem(), sheet.rowCount());
    return ImportBatchMapper.toMappingConfirm(batchRepository.saveAndFlush(batch));
  }

  private void validate(ImportBatch batch, ImportMappingConfirmRequest request, ParsedSheet sheet) {
    List<FieldErrorItem> errors = new ArrayList<>();
    Set<String> headers = new HashSet<>(sheet.headers());
    Set<String> allowed =
        newFields.fields(batch.getTargetType()).stream()
            .map(ImportTargetField::field)
            .collect(Collectors.toSet());
    boolean preserves = ImportTargetFields.extraInfoField(batch.getTargetType()) != null;
    Set<String> columns = new HashSet<>();
    Set<String> fields = new HashSet<>();
    for (ImportMappingConfirmRequest.Mapping mapping : request.mappings()) {
      String target = mapping.targetField();
      if (!headers.contains(mapping.sourceColumn())) {
        errors.add(
            new FieldErrorItem(
                "mappings[].sourceColumn", FieldErrorCode.NOT_ALLOWED, "선택한 시트에 없는 열입니다."));
      } else if (!columns.add(mapping.sourceColumn())) {
        errors.add(
            new FieldErrorItem(
                "mappings[].sourceColumn", FieldErrorCode.INVALID_VALUE, "같은 열을 두 번 연결할 수 없습니다."));
      }
      if (ImportTargetFields.isExtraInfo(target)) {
        if (!preserves) {
          errors.add(
              new FieldErrorItem(
                  "mappings[].targetField",
                  FieldErrorCode.NOT_ALLOWED,
                  "추가 정보로 보존할 수 없는 이전 대상입니다."));
        } else if (ImportSensitiveColumns.isSensitiveHeader(mapping.sourceColumn())) {
          errors.add(
              new FieldErrorItem(
                  "mappings[].targetField",
                  FieldErrorCode.NOT_ALLOWED,
                  "주민등록번호·카드·계좌·비밀번호처럼 저장할 수 없는 정보로 보이는 열은 보존할 수 없습니다. 제외로 바꿔 주세요."));
        }
      } else if (ImportTargetFields.isExcluded(target)) {
        if (!ImportTargetFields.isValidExcluded(target)) {
          errors.add(
              new FieldErrorItem(
                  "mappings[].targetField",
                  FieldErrorCode.INVALID_VALUE,
                  "제외 사유는 EXCLUDED:EMPTY, EXCLUDED:DUPLICATE, EXCLUDED:NOT_NEEDED,"
                      + " EXCLUDED:SENSITIVE 중 하나여야 합니다."));
        }
      } else if (!allowed.contains(target)) {
        errors.add(
            new FieldErrorItem(
                "mappings[].targetField", FieldErrorCode.NOT_ALLOWED, "허용되지 않는 대상 항목입니다."));
      } else if (ImportSensitiveColumns.isSensitiveHeader(mapping.sourceColumn())) {
        errors.add(
            new FieldErrorItem(
                "mappings[].targetField",
                FieldErrorCode.NOT_ALLOWED,
                "주민등록번호·카드·계좌·비밀번호처럼 저장할 수 없는 정보로 보이는 열은 연결할 수 없습니다. 제외로 바꿔 주세요."));
      } else if (!fields.add(target) && !ImportTargetFields.allowsMultipleColumns(target)) {
        errors.add(
            new FieldErrorItem(
                "mappings[].targetField",
                FieldErrorCode.INVALID_VALUE,
                "같은 대상 항목을 두 열에 연결할 수 없습니다. 메모에 합치려면 메모 항목이나 추가 정보로 연결해 주세요."));
      }
    }
    for (ImportTargetField field : ImportTargetFields.forType(batch.getTargetType())) {
      if (field.required() && !fields.contains(field.field())) {
        errors.add(
            new FieldErrorItem(
                "mappings", FieldErrorCode.REQUIRED, field.label() + " 항목을 열에 연결해야 합니다."));
      }
    }
    if (!errors.isEmpty()) {
      throw BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, errors);
    }
    Map<String, String> mapped = new HashMap<>();
    request.mappings().forEach(item -> mapped.put(item.sourceColumn(), item.targetField()));
    ReimportSheets.verify(batch.getTargetType(), sheet.headers(), mapped::get);
  }

  private static List<String> samples(ParsedSheet sheet, int index, String header, String target) {
    List<String> samples = new ArrayList<>();
    for (ParsedRow row : sheet.rows()) {
      String value = row.cell(index);
      if (value != null) {
        samples.add(ImportLoadedData.shown(header, target, value));
        if (samples.size() == SAMPLE_LIMIT) {
          break;
        }
      }
    }
    return samples;
  }
}
