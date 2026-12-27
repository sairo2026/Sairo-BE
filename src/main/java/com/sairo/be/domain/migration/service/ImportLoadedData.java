package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportMappingVersion;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.support.PhoneNumbers;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

public record ImportLoadedData(
    ImportBatch batch,
    ImportMappingVersion mapping,
    List<ImportMappingItem> items,
    ParsedSheet sheet) {

  public static final String HIDDEN_VALUE = "[저장할 수 없는 정보라 표시하지 않음]";

  public record ExcludedColumn(String column, String reason) {}

  public Map<String, String> columnByField() {
    Map<String, String> result = new LinkedHashMap<>();
    for (ImportMappingItem item : items) {
      if (isStandard(item)) {
        result.putIfAbsent(item.getTargetField(), item.getSourceColumn());
      }
    }
    return result;
  }

  public Map<String, String> columnByFieldMarked() {
    Map<String, String> result = columnByField();
    for (String field : new ArrayList<>(result.keySet())) {
      if (columnsOf(field).size() > 1) {
        result.put(field, ImportSensitiveColumns.MERGED_COLUMNS);
      }
    }
    return result;
  }

  // 열 위치는 한 시트 안에서 고정이다. 여러 원본 열을 모으는 필드는 기존 표지·금액 처리에 맡긴다.
  Function<ParsedRow, Map<String, String>> previewFields() {
    Map<String, Integer> positions = new LinkedHashMap<>();
    for (ImportMappingItem item : items) {
      if (!isStandard(item)) {
        continue;
      }
      int index = sheet.headers().indexOf(item.getSourceColumn());
      if (index >= 0 && positions.putIfAbsent(item.getTargetField(), index) != null) {
        return this::rawByField;
      }
    }
    return row -> {
      Map<String, String> result = new LinkedHashMap<>();
      positions.forEach((field, index) -> result.put(field, singleValue(row.cell(index))));
      return result;
    };
  }

  private static String singleValue(String value) {
    return value != null && HIDDEN_VALUE.equals(value.strip()) ? "" : value;
  }

  public Map<String, String> rawByField(ParsedRow row) {
    Map<String, List<String[]>> columns = new LinkedHashMap<>();
    for (ImportMappingItem item : items) {
      if (!isStandard(item)) {
        continue;
      }
      int index = sheet.headers().indexOf(item.getSourceColumn());
      if (index >= 0) {
        columns
            .computeIfAbsent(item.getTargetField(), key -> new ArrayList<>())
            .add(new String[] {item.getSourceColumn(), row.cell(index)});
      }
    }
    Map<String, String> result = new LinkedHashMap<>();
    for (Map.Entry<String, List<String[]>> entry : columns.entrySet()) {
      List<String[]> parts = entry.getValue();
      if (parts.size() == 1) {
        result.put(entry.getKey(), singleValue(parts.get(0)[1]));
        continue;
      }
      StringBuilder joined = new StringBuilder();
      for (String[] part : parts) {
        String value = part[1] == null ? "" : part[1].strip();
        if (value.isEmpty() || HIDDEN_VALUE.equals(value)) {
          continue;
        }
        if (joined.length() > 0) {
          joined.append('\n');
        }
        joined
            .append(part[0])
            .append(": ")
            .append(ImportSensitiveColumns.groupAmount(part[0], value).replace("\n", "\n  "));
      }
      result.put(entry.getKey(), joined.length() == 0 ? null : joined.toString());
    }
    return result;
  }

  public List<String> columnsOf(String field) {
    List<String> result = new ArrayList<>();
    for (ImportMappingItem item : items) {
      if (isStandard(item) && item.getTargetField().equals(field)) {
        result.add(item.getSourceColumn());
      }
    }
    return result;
  }

  public List<String> correctableColumns() {
    List<String> result = new ArrayList<>(extraColumns());
    for (ImportMappingItem item : items) {
      if (isStandard(item)
          && ImportTargetFields.allowsMultipleColumns(item.getTargetField())
          && columnsOf(item.getTargetField()).size() > 1) {
        result.add(item.getSourceColumn());
      }
    }
    return result;
  }

  public ParsedRow corrected(ParsedRow row, Map<String, String> corrections) {
    List<String> cells = new ArrayList<>(row.cells());
    boolean changed = false;
    for (Map.Entry<String, String> entry : corrections.entrySet()) {
      if (!entry.getKey().startsWith(ImportTargetFields.COLUMN_CORRECTION_PREFIX)) {
        continue;
      }
      int index =
          sheet
              .headers()
              .indexOf(
                  entry.getKey().substring(ImportTargetFields.COLUMN_CORRECTION_PREFIX.length()));
      if (index < 0) {
        continue;
      }
      while (cells.size() <= index) {
        cells.add(null);
      }
      cells.set(index, entry.getValue());
      changed = true;
    }
    return changed ? new ParsedRow(row.rowNumber(), cells) : row;
  }

  public Map<String, String> rawByField(ParsedRow row, Map<String, String> corrections) {
    Map<String, String> raw = rawByField(corrected(row, corrections));
    Map<String, String> mapped = columnByField();
    for (Map.Entry<String, String> entry : corrections.entrySet()) {
      if (!entry.getKey().startsWith(ImportTargetFields.COLUMN_CORRECTION_PREFIX)
          && mapped.containsKey(entry.getKey())) {
        raw.put(entry.getKey(), entry.getValue());
      }
    }
    return raw;
  }

  public List<ImportExtraValue> extras(ParsedRow row, Map<String, String> corrections) {
    return extras(corrected(row, corrections));
  }

  public List<ImportExtraValue> extras(ParsedRow row) {
    List<ImportExtraValue> result = new ArrayList<>();
    for (ImportMappingItem item : items) {
      if (!ImportTargetFields.isExtraInfo(item.getTargetField())) {
        continue;
      }
      int index = sheet.headers().indexOf(item.getSourceColumn());
      String value = index >= 0 ? row.cell(index) : null;
      if (value != null && !value.strip().isEmpty() && !HIDDEN_VALUE.equals(value.strip())) {
        result.add(new ImportExtraValue(item.getSourceColumn(), value.strip()));
      }
    }
    return result;
  }

  public List<String> extraColumns() {
    return items.stream()
        .filter(item -> ImportTargetFields.isExtraInfo(item.getTargetField()))
        .map(ImportMappingItem::getSourceColumn)
        .toList();
  }

  public List<ExcludedColumn> excludedColumns() {
    return items.stream()
        .filter(item -> ImportTargetFields.isExcluded(item.getTargetField()))
        .map(
            item ->
                new ExcludedColumn(
                    item.getSourceColumn(),
                    ImportTargetFields.excludedReason(item.getTargetField())))
        .toList();
  }

  public Map<String, String> sourceValues(ParsedRow row) {
    Map<String, String> result = new LinkedHashMap<>();
    for (int index = 0; index < sheet.headers().size(); index++) {
      String header = sheet.headers().get(index);
      result.put(header, shown(header, targetOf(header), row.cell(index)));
    }
    return result;
  }

  public String targetOf(String header) {
    for (ImportMappingItem item : items) {
      if (item.getSourceColumn().equals(header)) {
        return item.getTargetField();
      }
    }
    return null;
  }

  public static String shown(String header, String target, String value) {
    if (value == null || value.isBlank()) {
      return value;
    }
    if (ImportSensitiveColumns.isSensitiveHeader(header)) {
      return HIDDEN_VALUE;
    }
    if (target != null
        && ImportTargetFields.isExcluded(target)
        && ImportTargetFields.EXCLUDE_SENSITIVE.equals(ImportTargetFields.excludedReason(target))) {
      return HIDDEN_VALUE;
    }
    if (!ImportSensitiveColumns.isPrefixedBusinessId(value)
        && (ImportSensitiveColumns.looksLikeSecret(value)
            || ImportSensitiveColumns.holdsCardNumber(value))) {
      return HIDDEN_VALUE;
    }
    if (target != null
        && !ImportTargetFields.isIdentityChecked(target)
        && !ImportTargetFields.CUSTOMER_PHONE.equals(target)
        && !ImportTargetFields.CUSTOMER_SECONDARY_PHONE.equals(target)
        && ImportSensitiveColumns.holdsStrayNumber(value)) {
      return HIDDEN_VALUE;
    }
    if ((ImportTargetFields.CUSTOMER_NAME.equals(target)
            || ImportTargetFields.PROPERTY_NAME.equals(target))
        && ImportSensitiveColumns.looksSensitive(null, value)) {
      return HIDDEN_VALUE;
    }
    if (ImportSensitiveColumns.isMergedColumn(header)
        || value.contains(ImportTargetFields.EXTRA_INFO_HEADING)) {
      return ImportSensitiveColumns.mergedTextHoldsSecret(value) ? HIDDEN_VALUE : value;
    }
    if (target != null
        && (ImportTargetFields.CUSTOMER_PHONE.equals(target)
            || ImportTargetFields.CUSTOMER_SECONDARY_PHONE.equals(target))
        && value.replaceAll("\\D", "").length() >= 9
        && !PhoneNumbers.isContactNumber(value)) {
      return HIDDEN_VALUE;
    }
    if (target != null
        && ImportTargetFields.isIdentityChecked(target)
        && ImportSensitiveColumns.looksLikeSecretFor(target, header, value)) {
      return HIDDEN_VALUE;
    }
    if (ImportSensitiveColumns.statusHoldsValue(header, value)) {
      return HIDDEN_VALUE;
    }
    if (ImportSensitiveColumns.headerHoldsCode(header, value)
        || ImportSensitiveColumns.accountColumnHoldsNumber(header, value)) {
      return HIDDEN_VALUE;
    }
    boolean textLike =
        target == null
            || ImportTargetFields.isExcluded(target)
            || ImportTargetFields.isExtraInfo(target)
            || ImportTargetFields.isFreeTextField(target);
    if (!textLike && ImportSensitiveColumns.holdsLabeledSecret(value)) {
      return HIDDEN_VALUE;
    }
    return textLike
            && ImportSensitiveColumns.looksSensitiveText(
                header, ImportSensitiveColumns.groupAmount(header, value))
        ? HIDDEN_VALUE
        : value;
  }

  public void requireNoSensitiveMapping() {
    requireNoSensitiveMapping(items);
  }

  public ImportLoadedData withSensitiveColumnsExcluded() {
    List<ImportMappingItem> converted = new ArrayList<>();
    boolean changed = false;
    for (ImportMappingItem item : items) {
      if (isStandard(item) && ImportSensitiveColumns.isSensitiveHeader(item.getSourceColumn())) {
        converted.add(
            ImportMappingItem.of(
                item.getMappingVersionId(),
                item.getSourceColumn(),
                ImportTargetFields.EXCLUDED_PREFIX + ImportTargetFields.EXCLUDE_SENSITIVE,
                null));
        changed = true;
      } else {
        converted.add(item);
      }
    }
    return changed ? new ImportLoadedData(batch, mapping, converted, sheet) : this;
  }

  public static void requireNoSensitiveMapping(List<ImportMappingItem> mappingItems) {
    List<FieldErrorItem> errors = new ArrayList<>();
    for (ImportMappingItem item : mappingItems) {
      if (isStandard(item) && ImportSensitiveColumns.isSensitiveHeader(item.getSourceColumn())) {
        errors.add(
            new FieldErrorItem(
                "mappings[].sourceColumn",
                FieldErrorCode.NOT_ALLOWED,
                "'"
                    + item.getSourceColumn()
                    + "' 열은 저장할 수 없는 정보로 보여 이전 설정을 다시 확정해야 합니다. 제외로 바꿔 주세요."));
      }
    }
    if (!errors.isEmpty()) {
      throw BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, errors);
    }
  }

  public static String hide(String value) {
    return value == null || value.isBlank() ? value : HIDDEN_VALUE;
  }

  private static boolean isStandard(ImportMappingItem item) {
    return !ImportTargetFields.isExtraInfo(item.getTargetField())
        && !ImportTargetFields.isExcluded(item.getTargetField());
  }
}
