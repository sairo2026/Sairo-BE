package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportMappingItem;
import com.sairo.be.domain.migration.entity.ImportMappingVersion;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record ImportLoadedData(
    ImportBatch batch,
    ImportMappingVersion mapping,
    List<ImportMappingItem> items,
    ParsedSheet sheet) {

  public Map<String, String> columnByField() {
    Map<String, String> result = new LinkedHashMap<>();
    for (ImportMappingItem item : items) {
      result.put(item.getTargetField(), item.getSourceColumn());
    }
    return result;
  }

  public Map<String, String> rawByField(ParsedRow row) {
    Map<String, String> result = new LinkedHashMap<>();
    for (ImportMappingItem item : items) {
      int index = sheet.headers().indexOf(item.getSourceColumn());
      if (index >= 0) {
        result.put(
            item.getTargetField(),
            ImportTargetFields.isPhone(item.getTargetField())
                ? row.phoneCell(index)
                : row.cell(index));
      }
    }
    return result;
  }

  public ImportRowNormalizer.PhoneCells phoneCells(ParsedRow row, Map<String, String> corrections) {
    if (row.droppedPaddedColumns().isEmpty() && row.paddedCells().isEmpty()) {
      return ImportRowNormalizer.PhoneCells.NONE;
    }
    Set<String> lost = new HashSet<>();
    Map<String, String> plain = new LinkedHashMap<>();
    for (ImportMappingItem item : items) {
      String field = item.getTargetField();
      if (ImportTargetFields.isPhone(field) && !corrections.containsKey(field)) {
        int index = sheet.headers().indexOf(item.getSourceColumn());
        if (row.paddingLost(index)) {
          lost.add(field);
        } else if (row.paddedCells().containsKey(index)) {
          plain.put(field, row.cell(index));
        }
      }
    }
    return lost.isEmpty() && plain.isEmpty()
        ? ImportRowNormalizer.PhoneCells.NONE
        : new ImportRowNormalizer.PhoneCells(lost, plain);
  }

  public Map<String, String> sourceValues(ParsedRow row) {
    List<String> texts = cellTexts(row);
    Map<String, String> result = new LinkedHashMap<>();
    for (int index = 0; index < sheet.headers().size(); index++) {
      result.put(sheet.headers().get(index), texts.get(index));
    }
    return result;
  }

  public List<String> cellTexts(ParsedRow row) {
    Set<Integer> phone = phoneColumns();
    List<String> result = new ArrayList<>(sheet.headers().size());
    for (int index = 0; index < sheet.headers().size(); index++) {
      result.add(phone.contains(index) ? row.phoneCell(index) : row.cell(index));
    }
    return result;
  }

  private Set<Integer> phoneColumns() {
    Set<Integer> result = new HashSet<>();
    for (ImportMappingItem item : items) {
      int index = sheet.headers().indexOf(item.getSourceColumn());
      if (index >= 0 && ImportTargetFields.isPhone(item.getTargetField())) {
        result.add(index);
      }
    }
    return result;
  }
}
