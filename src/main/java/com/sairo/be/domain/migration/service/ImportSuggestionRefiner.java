package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.service.HeaderMappingSuggester.Suggestion;
import com.sairo.be.domain.migration.service.parser.ParsedRow;
import com.sairo.be.domain.migration.service.parser.ParsedSheet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 열 제목만으로 제안한 원본 ID 후보를 실제 값으로 다시 확인한다. 단순 행 번호를 고유 ID로 확정하지 않는다. */
final class ImportSuggestionRefiner {

  private ImportSuggestionRefiner() {}

  static List<Suggestion> refine(List<Suggestion> suggestions, ParsedSheet sheet) {
    List<Suggestion> result = new ArrayList<>();
    for (Suggestion suggestion : suggestions) {
      if (!ImportTargetFields.CUSTOMER_SOURCE_ID.equals(suggestion.targetField())
          && !ImportTargetFields.PROPERTY_SOURCE_ID.equals(suggestion.targetField())) {
        result.add(suggestion);
        continue;
      }
      int index = sheet.headers().indexOf(suggestion.sourceColumn());
      if (index < 0) {
        result.add(suggestion);
        continue;
      }
      List<String> values = new ArrayList<>();
      for (ParsedRow row : sheet.rows()) {
        String value = row.cell(index);
        if (value != null && !value.strip().isEmpty()) {
          values.add(value.strip());
        }
      }
      boolean rowNumberLike = isSequentialNumbers(values) && values.size() == sheet.rows().size();
      boolean weak = "WEAK_ALIAS".equals(suggestion.reason());
      if (rowNumberLike && weak) {
        continue;
      }
      if (rowNumberLike) {
        result.add(withReason(suggestion, "ROW_NUMBER_LIKE"));
      } else if (new HashSet<>(values).size() != values.size()) {
        result.add(withReason(suggestion, "DUPLICATE_VALUES"));
      } else {
        result.add(suggestion);
      }
    }
    return result;
  }

  private static Suggestion withReason(Suggestion suggestion, String reason) {
    return new Suggestion(
        suggestion.sourceColumn(), suggestion.targetField(), suggestion.confidence(), reason, true);
  }

  static boolean isSequentialNumbers(List<String> values) {
    if (values.size() < 2) {
      return false;
    }
    Set<Long> seen = new HashSet<>();
    long min = Long.MAX_VALUE;
    for (String value : values) {
      long number;
      try {
        number = Long.parseLong(value);
      } catch (NumberFormatException e) {
        return false;
      }
      if (!seen.add(number)) {
        return false;
      }
      min = Math.min(min, number);
    }
    if (min > 1) {
      return false;
    }
    long max = Long.MIN_VALUE;
    for (Long number : seen) {
      max = Math.max(max, number);
    }
    return max - min + 1 == values.size();
  }
}
