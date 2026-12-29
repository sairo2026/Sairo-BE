package com.sairo.be.domain.property.service;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class PropertySearchRegion {

  private static final List<List<String>> PROVINCES =
      List.of(
          List.of("서울", "서울시", "서울특별시"),
          List.of("부산", "부산시", "부산광역시"),
          List.of("대구", "대구시", "대구광역시"),
          List.of("인천", "인천시", "인천광역시"),
          List.of("광주", "광주시", "광주광역시"),
          List.of("대전", "대전시", "대전광역시"),
          List.of("울산", "울산시", "울산광역시"),
          List.of("세종", "세종시", "세종특별자치시"),
          List.of("경기", "경기도"),
          List.of("강원", "강원도", "강원특별자치도"),
          List.of("충북", "충청북도"),
          List.of("충남", "충청남도"),
          List.of("전북", "전라북도", "전북특별자치도"),
          List.of("전남", "전라남도"),
          List.of("경북", "경상북도"),
          List.of("경남", "경상남도"),
          List.of("제주", "제주도", "제주특별자치도"));
  private static final Pattern SPACES = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
  private static final Pattern DIVISION = Pattern.compile("[가-힣0-9]{1,20}[시군구읍면동리]");

  private PropertySearchRegion() {}

  public static List<String> provinceAliases(String name) {
    return PROVINCES.stream().filter(names -> names.contains(name)).findFirst().orElse(List.of());
  }

  static List<String> patterns(String region) {
    String normalized = Normalizer.normalize(region, Normalizer.Form.NFKC).strip();
    String[] parts = SPACES.split(normalized);
    if (normalized.length() > 80
        || parts.length > 4
        || Arrays.stream(parts).skip(1).anyMatch(part -> !DIVISION.matcher(part).matches())) {
      return List.of();
    }
    String subdivisions = String.join(" ", Arrays.copyOfRange(parts, 1, parts.length));
    String suffix = subdivisions.isEmpty() ? "" : " " + subdivisions;
    return PROVINCES.stream()
        .filter(province -> province.contains(parts[0]))
        .flatMap(List::stream)
        .flatMap(province -> Stream.of(province + suffix, province + suffix + " %"))
        .toList();
  }
}
