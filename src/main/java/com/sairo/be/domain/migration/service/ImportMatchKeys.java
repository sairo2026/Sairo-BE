package com.sairo.be.domain.migration.service;

final class ImportMatchKeys {

  private ImportMatchKeys() {}

  static String compact(Object value) {
    if (value == null) {
      return "";
    }
    String text = value.toString();
    for (int i = 0; i < text.length(); i++) {
      if (isWhitespace(text.charAt(i))) {
        StringBuilder kept = new StringBuilder(text.length());
        kept.append(text, 0, i);
        for (int k = i + 1; k < text.length(); k++) {
          char c = text.charAt(k);
          if (!isWhitespace(c)) {
            kept.append(c);
          }
        }
        return kept.toString().toLowerCase();
      }
    }
    return text.toLowerCase();
  }

  static String digits(Object value) {
    if (value == null) {
      return "";
    }
    String text = value.toString();
    StringBuilder kept = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c >= '0' && c <= '9') {
        kept.append(c);
      }
    }
    return kept.toString();
  }

  private static boolean isWhitespace(char c) {
    return c == ' ' || (c >= '\t' && c <= '\r');
  }
}
