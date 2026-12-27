package com.sairo.be.domain.property.service;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record BuildingParcel(
    String sigunguCd, String bjdongCd, String platGbCd, String bun, String ji) {

  private static final Pattern BUILDING_KEY = Pattern.compile("[0-9]{25}");
  private static final String ORDINARY_LOT = "1";
  private static final Pattern TRAILING_LOT =
      Pattern.compile("(?:^|\\s)([0-9]{1,4})(?:-([0-9]{1,4}))?(?:\\s*번지)?\\s*$");

  public static Optional<int[]> trailingLot(String address) {
    if (address == null) {
      return Optional.empty();
    }
    Matcher matcher = TRAILING_LOT.matcher(address.strip());
    if (!matcher.find()) {
      return Optional.empty();
    }
    return Optional.of(
        new int[] {
          Integer.parseInt(matcher.group(1)),
          matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2))
        });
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
