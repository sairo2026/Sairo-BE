package com.sairo.be.domain.property.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record BuildingParcel(
    String sigunguCd, String bjdongCd, String platGbCd, String bun, String ji) {

  private static final Pattern BUILDING_KEY = Pattern.compile("[0-9]{25}");
  private static final String ORDINARY_LOT = "1";
  private static final Pattern LOT = Pattern.compile("([0-9]{1,4})(?:-([0-9]{1,4}))?");
  private static final Pattern WHITESPACE = Pattern.compile("\\s+");
  private static final String LOT_SUFFIX = "번지";
  private static final String MOUNTAIN = "산";

  public static Optional<int[]> trailingLot(String address) {
    if (address == null) {
      return Optional.empty();
    }
    List<String> tokens = new ArrayList<>(List.of(WHITESPACE.split(address.strip())));
    boolean separateSuffix = tokens.size() > 1 && LOT_SUFFIX.equals(tokens.get(tokens.size() - 1));
    if (separateSuffix) {
      tokens.remove(tokens.size() - 1);
    }
    String last = tokens.get(tokens.size() - 1);
    if (!separateSuffix && last.endsWith(LOT_SUFFIX)) {
      last = last.substring(0, last.length() - LOT_SUFFIX.length());
    }
    Matcher matcher = LOT.matcher(last);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    for (int i = 0; i < tokens.size() - 1; i++) {
      String token = tokens.get(i);
      boolean mountain = token.equals(MOUNTAIN) || token.matches(MOUNTAIN + "[0-9].*");
      if (mountain || (i == tokens.size() - 2 && blocksLot(token))) {
        return Optional.empty();
      }
    }
    return Optional.of(
        new int[] {
          Integer.parseInt(matcher.group(1)),
          matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2))
        });
  }

  private static boolean blocksLot(String previous) {
    char first = previous.charAt(0);
    char end = previous.charAt(previous.length() - 1);
    return first == '-'
        || end == '-'
        || Character.isDigit(first)
        || Character.isDigit(end)
        || previous.startsWith(MOUNTAIN)
        || previous.endsWith(MOUNTAIN);
  }

  public static Optional<BuildingParcel> fromBuildingKey(String buildingKey) {
    if (buildingKey == null || !BUILDING_KEY.matcher(buildingKey).matches()) {
      return Optional.empty();
    }
    if (!ORDINARY_LOT.equals(buildingKey.substring(10, 11))
        || "0000".equals(buildingKey.substring(11, 15))) {
      return Optional.empty();
    }
    return Optional.of(
        new BuildingParcel(
            buildingKey.substring(0, 5),
            buildingKey.substring(5, 10),
            "0",
            buildingKey.substring(11, 15),
            buildingKey.substring(15, 19)));
  }
}
