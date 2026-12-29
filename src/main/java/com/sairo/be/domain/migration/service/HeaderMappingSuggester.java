package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.util.List;

public interface HeaderMappingSuggester {

  record Suggestion(
      String sourceColumn,
      String targetField,
      double confidence,
      String reason,
      boolean needsConfirmation) {

    public Suggestion(String sourceColumn, String targetField, double confidence) {
      this(sourceColumn, targetField, confidence, "EXACT", confidence < 0.9);
    }
  }

  default List<Suggestion> suggest(ImportTargetType targetType, List<String> headers) {
    return suggest(ImportTargetFields.forType(targetType), headers);
  }

  List<Suggestion> suggest(List<ImportTargetField> fields, List<String> headers);
}
