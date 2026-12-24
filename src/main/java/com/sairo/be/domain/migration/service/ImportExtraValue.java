package com.sairo.be.domain.migration.service;

public record ImportExtraValue(String column, String value, Origin origin) {

  public enum Origin {
    SOURCE,
    ORIGINAL,
    ORIGINAL_NUMBER
  }

  public ImportExtraValue(String column, String value) {
    this(column, value, Origin.SOURCE);
  }

  public static ImportExtraValue original(String column, String value) {
    return new ImportExtraValue(column, value, Origin.ORIGINAL);
  }

  public static ImportExtraValue originalNumber(String column, String value) {
    return new ImportExtraValue(column, value, Origin.ORIGINAL_NUMBER);
  }
}
