package com.sairo.be.domain.office.service;

import java.util.Set;
import java.util.regex.Pattern;

public final class OfficeSearchFormats {

  public static final int MAX_INPUT_LENGTH = 50;
  public static final int MIN_KEYWORD_LENGTH = 2;

  private static final int VISIBLE_LICENSE_TAIL = 4;
  private static final Pattern CONTROL_OR_SPACE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Z}\\s]+");
  private static final Pattern NUMBER_LIKE = Pattern.compile("[0-9\\- ]+");
  private static final Set<String> PROVINCE_SHORT_NAMES =
      Set.of(
          "서울", "부산", "대구", "인천", "광주", "대전", "울산", "세종", "경기", "강원", "충북", "충남", "전북", "전남", "경북",
          "경남", "제주");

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
    String normalized = normalizeKeyword(address);
    if (normalized.isEmpty()) {
      return "";
    }
    String[] tokens = normalized.split(" ");
    if (!isProvince(tokens[0])) {
      return "";
    }
    StringBuilder label = new StringBuilder(tokens[0]);
    if (tokens.length > 1 && isCity(tokens[1])) {
      label.append(' ').append(tokens[1]);
      if (tokens[1].endsWith("시") && tokens.length > 2 && isCity(tokens[2], "구")) {
        label.append(' ').append(tokens[2]);
      }
    }
    return label.toString();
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

  private static boolean isProvince(String token) {
    if (PROVINCE_SHORT_NAMES.contains(token)) {
      return true;
    }
    return token.length() >= 2 && (token.endsWith("도") || token.endsWith("시"));
  }

  private static boolean isCity(String token) {
    return isCity(token, "시") || isCity(token, "군") || isCity(token, "구");
  }

  private static boolean isCity(String token, String suffix) {
    return token.length() >= 2 && token.endsWith(suffix);
  }
}
