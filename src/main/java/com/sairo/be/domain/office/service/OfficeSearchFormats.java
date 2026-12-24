package com.sairo.be.domain.office.service;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class OfficeSearchFormats {

  public static final int MAX_INPUT_LENGTH = 50;
  public static final int MIN_KEYWORD_LENGTH = 2;

  private static final int VISIBLE_LICENSE_TAIL = 4;
  private static final Pattern CONTROL_OR_SPACE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Z}\\s]+");
  private static final Pattern NUMBER_LIKE = Pattern.compile("[0-9\\- ]+");
  private static final List<String> PROVINCES =
      List.of(
          "서울특별시", "부산광역시", "대구광역시", "인천광역시", "광주광역시", "대전광역시", "울산광역시", "세종특별자치시", "경기도",
          "강원특별자치도", "강원도", "충청북도", "충청남도", "전북특별자치도", "전라북도", "전라남도", "경상북도", "경상남도", "제주특별자치도",
          "제주도", "서울", "부산", "대구", "인천", "광주", "대전", "울산", "세종", "경기", "강원", "충북", "충남", "전북", "전남",
          "경북", "경남", "제주");
  private static final String NOT_ENTRANCE = "(?!\\S*(?:출입구|진입구|입구|출구)(?=\\s|$))";
  private static final String CITY =
      "(?:"
          + NOT_ENTRANCE
          + "\\S{1,5}[군구](?=\\s|$)"
          + "|\\S{1,5}시(?=\\s|$)(?:\\s"
          + NOT_ENTRANCE
          + "\\S{1,5}구(?=\\s|$))?)";
  private static final String REGION_REGEX =
      "^((?:" + String.join("|", PROVINCES) + ")(?=\\s|$)(?:\\s" + CITY + ")?|" + CITY + ")";
  private static final String REGION_SEARCH_REGEX =
      "^((?:(?![0-9(])(?!\\S*(?:로|길|출입구|진입구|입구|출구)(?=\\s|$))\\S+(?:\\s+|$))+)";
  private static final Pattern REGION_PATTERN = Pattern.compile(REGION_REGEX);
  private static final Pattern REGION_SEARCH_PATTERN = Pattern.compile(REGION_SEARCH_REGEX);
  private static final String REGION_PAREN_REGEX = "\\(([^),]*)";
  private static final Pattern REGION_PAREN_PATTERN = Pattern.compile(REGION_PAREN_REGEX);

  private OfficeSearchFormats() {}

  public static String normalizeKeyword(String raw) {
    if (raw == null) {
      return "";
    }
    return CONTROL_OR_SPACE.matcher(raw).replaceAll(" ").strip();
  }

  public static int keywordLength(String normalized) {
    return normalized.codePointCount(0, normalized.length());
  }

  public static boolean looksLikeNumber(String normalized) {
    return !normalized.isEmpty() && NUMBER_LIKE.matcher(normalized).matches();
  }

  public static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  public static String regionLabel(String address) {
    Matcher matcher = REGION_PATTERN.matcher(normalizeKeyword(address));
    return matcher.find() ? matcher.group(1) : "";
  }

  public static String regionSearchText(String address) {
    String normalized = normalizeKeyword(address);
    Matcher prefix = REGION_SEARCH_PATTERN.matcher(normalized);
    Matcher paren = REGION_PAREN_PATTERN.matcher(normalized);
    String prefixText = prefix.find() ? prefix.group(1).strip() : "";
    String parenText = paren.find() ? paren.group(1).strip() : "";
    return (prefixText + " " + parenText).strip();
  }

  public static String regionSqlPattern() {
    return REGION_SEARCH_REGEX;
  }

  public static String regionParenSqlPattern() {
    return REGION_PAREN_REGEX;
  }

  public static String maskLicenseNumber(String licenseNumber) {
    String normalized = normalizeKeyword(licenseNumber);
    int total = 0;
    for (int i = 0; i < normalized.length(); i++) {
      if (normalized.charAt(i) != '-') {
        total++;
      }
    }
    int maskedCount = total <= VISIBLE_LICENSE_TAIL ? total : total - VISIBLE_LICENSE_TAIL;
    StringBuilder masked = new StringBuilder(normalized.length());
    int seen = 0;
    for (int i = 0; i < normalized.length(); i++) {
      char current = normalized.charAt(i);
      if (current == '-') {
        masked.append(current);
        continue;
      }
      masked.append(seen < maskedCount ? '*' : current);
      seen++;
    }
    return masked.toString();
  }
}
