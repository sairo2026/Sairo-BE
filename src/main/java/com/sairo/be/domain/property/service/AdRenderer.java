package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.AdResponses.AdContentView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdItemView;
import com.sairo.be.domain.property.entity.AdTypes.AdFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

final class AdRenderer {

  private static final String BYTE_ORDER_MARK = "\uFEFF";
  private static final String FORMULA_START = "=+-@\t\r";

  private AdRenderer() {}

  static String text(AdFormat format, AdContentView content) {
    String headline = content.headline() == null ? "" : content.headline();
    String body = content.body() == null ? "" : content.body();
    return switch (format) {
      case FIELDS ->
          rows(content).stream()
              .map(row -> row.label() + ": " + row.value())
              .collect(Collectors.joining("\n"));
      case LONG_TEXT ->
          headline
              + "\n\n"
              + (body.isEmpty() ? "" : body + "\n\n")
              + content.items().stream()
                  .map(row -> "- " + row.label() + ": " + row.value())
                  .collect(Collectors.joining("\n"));
      case SHORT_TEXT ->
          headline
              + "\n"
              + content.items().stream()
                  .map(row -> row.label() + " " + row.value())
                  .collect(Collectors.joining(" | "));
    };
  }

  static String extension(AdFormat format) {
    return format == AdFormat.FIELDS ? "csv" : "txt";
  }

  static String mediaType(AdFormat format) {
    return (format == AdFormat.FIELDS ? "text/csv" : "text/plain") + ";charset=UTF-8";
  }

  static String file(AdFormat format, AdContentView content) {
    if (format != AdFormat.FIELDS) {
      return text(format, content);
    }
    List<AdItemView> rows = rows(content);
    return BYTE_ORDER_MARK + line(rows, AdItemView::label) + line(rows, AdItemView::value);
  }

  private static List<AdItemView> rows(AdContentView content) {
    List<AdItemView> rows = new ArrayList<>();
    rows.add(
        AdContent.item("HEADLINE", "제목", content.headline() == null ? "" : content.headline()));
    rows.add(AdContent.item("BODY", "설명", content.body() == null ? "" : content.body()));
    rows.addAll(content.items());
    return rows;
  }

  private static String line(List<AdItemView> rows, Function<AdItemView, String> column) {
    return rows.stream().map(column).map(AdRenderer::cell).collect(Collectors.joining(","))
        + "\r\n";
  }

  static String cell(String value) {
    String text = value == null ? "" : value;
    if (!text.isEmpty() && FORMULA_START.indexOf(text.charAt(0)) >= 0) {
      text = "'" + text;
    }
    return "\"" + text.replace("\"", "\"\"") + "\"";
  }
}
