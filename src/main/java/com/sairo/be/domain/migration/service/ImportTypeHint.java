package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.util.List;

final class ImportTypeHint {

  private static final int CLEAR_LEAD = 2;

  private ImportTypeHint() {}

  static ImportTargetType find(
      HeaderMappingSuggester suggester,
      ImportTargetType chosen,
      List<ImportTargetType> candidates,
      List<String> headers) {
    long best = exact(suggester, chosen, headers) + CLEAR_LEAD;
    ImportTargetType found = null;
    for (ImportTargetType type : candidates) {
      long matched = type == chosen ? 0 : exact(suggester, type, headers);
      if (matched >= best) {
        best = matched + 1;
        found = type;
      }
    }
    return found;
  }

  private static long exact(
      HeaderMappingSuggester suggester, ImportTargetType type, List<String> headers) {
    return suggester.suggest(type, headers).stream()
        .filter(item -> "EXACT".equals(item.reason()))
        .count();
  }
}
