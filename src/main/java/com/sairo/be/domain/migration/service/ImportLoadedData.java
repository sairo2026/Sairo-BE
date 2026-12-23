package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportMappingVersion;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record ImportLoadedData(
    ImportBatch batch,
    ImportMappingVersion mapping,
    List<ImportMappingItem> items,
    ParsedSheet sheet) {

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
        result.put(entry.getKey(), parts.get(0)[1]);
        continue;
      }
      StringBuilder joined = new StringBuilder();
      for (String[] part : parts) {
        String value = part[1] == null ? "" : part[1].strip();
        if (value.isEmpty()) {
          continue;
        }
        if (joined.length() > 0) {
          joined.append('\n');
        }
        joined.append(part[0]).append(": ").append(value);
      }
      result.put(entry.getKey(), joined.length() == 0 ? null : joined.toString());
    }
    return result;
  }

  public List<ImportExtraValue> extras(ParsedRow row) {
    List<ImportExtraValue> result = new ArrayList<>();
    for (ImportMappingItem item : items) {
      if (!ImportTargetFields.isExtraInfo(item.getTargetField())) {
        continue;
      }
      int index = sheet.headers().indexOf(item.getSourceColumn());
      String value = index >= 0 ? row.cell(index) : null;
      if (value != null && !value.strip().isEmpty()) {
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
      result.put(sheet.headers().get(index), row.cell(index));
    }
    return result;
  }

  private static boolean isStandard(ImportMappingItem item) {
    return !ImportTargetFields.isExtraInfo(item.getTargetField())
        && !ImportTargetFields.isExcluded(item.getTargetField());
  }
}
