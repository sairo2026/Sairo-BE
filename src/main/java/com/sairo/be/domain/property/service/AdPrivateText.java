package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.repository.AdFactRepository.AdFacts;
import com.sairo.be.domain.property.repository.AdFactRepository.PropertyFacts;
import java.util.List;
import java.util.regex.Pattern;

final class AdPrivateText {

  private static final Pattern BUILDING =
      Pattern.compile(
          "(?<![가-힣0-9])\\d{1,4}\\s*동(?![가-힣])|\\d{3,4}동(?!향|쪽)"
              + "|(?<![A-Za-z가-힣])[A-Za-z]\\s*동(?![가-힣])");
  private static final Pattern UNIT = Pattern.compile("\\d{1,5}\\s*호(?!선|점|기|봉|텔|수|실|재)");
  private static final Pattern PHONE =
      Pattern.compile(
          "(?<!\\d)(?:\\+?82[\\s.)-]*0?|\\(?0)\\d{1,2}\\)?[\\s.-]*\\d{3,4}[\\s.-]*\\d{4}(?!\\d)"
              + "|(?<!\\d)1[568]\\d{2}[\\s.-]?\\d{4}(?!\\d)");
  private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+\\.[\\w.-]+");
  private static final Pattern IDENTITY =
      Pattern.compile("(?<!\\d)\\d{6}[\\s-]?[1-8]\\d{6}(?!\\d)");
  private static final Pattern WORD_BREAK = Pattern.compile("[\\s,/()]+");
  private static final Pattern UNIT_PART = Pattern.compile("(?!.*층$).*\\d.*|.{1,2}[동호]");
  private static final int NAME_MIN = 2;
  private static final int MEMO_MIN = 8;

  private AdPrivateText() {}

  static String violation(String text, AdFacts facts) {
    if (text == null || text.isBlank()) {
      return null;
    }
    if (BUILDING.matcher(text).find() || UNIT.matcher(text).find()) {
      return "동·호는 광고에 적을 수 없습니다.";
    }
    if (IDENTITY.matcher(text).find() || PHONE.matcher(text).find() || EMAIL.matcher(text).find()) {
      return "연락처나 개인 번호는 광고에 적을 수 없습니다. 사무소 전화는 자동으로 들어갑니다.";
    }
    String compact = compact(text);
    if (facts.privateNames().stream()
        .map(AdPrivateText::compact)
        .anyMatch(name -> name.length() >= NAME_MIN && compact.contains(name))) {
      return "매물에 연결된 소유자·점유자 이름은 광고에 적을 수 없습니다.";
    }
    if (containsDetail(text, facts.property())) {
      return "매물의 상세주소는 광고에 적을 수 없습니다.";
    }
    if (facts.property().memo() != null
        && facts
            .property()
            .memo()
            .lines()
            .map(AdPrivateText::compact)
            .anyMatch(line -> line.length() >= MEMO_MIN && compact.contains(line))) {
      return "매물 메모 내용은 광고에 적을 수 없습니다.";
    }
    return null;
  }

  private static boolean containsDetail(String text, PropertyFacts property) {
    if (property.addressDetail() == null) {
      return false;
    }
    String address = property.address() == null ? "" : property.address();
    List<String> words = List.of(WORD_BREAK.split(text));
    return WORD_BREAK
        .splitAsStream(property.addressDetail().strip())
        .filter(part -> UNIT_PART.matcher(part).matches() && !address.contains(part))
        .anyMatch(words::contains);
  }

  private static String compact(String value) {
    return value.replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT);
  }
}
