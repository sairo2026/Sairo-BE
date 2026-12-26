package com.sairo.be.domain.property.service;

import java.util.Optional;
import java.util.regex.Pattern;

public record BuildingParcel(
    String sigunguCd, String bjdongCd, String platGbCd, String bun, String ji) {

  private static final Pattern BUILDING_KEY = Pattern.compile("[0-9]{25}");
  private static final String ORDINARY_LOT = "1";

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
