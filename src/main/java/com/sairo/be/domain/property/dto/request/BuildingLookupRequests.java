package com.sairo.be.domain.property.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class BuildingLookupRequests {

  private static final String NO_CONTROL = "^[^\\p{Cntrl}]*$";
  private static final String BUILDING_KEY = "^[0-9]{25}$";

  private BuildingLookupRequests() {}

  @Schema(name = "BuildingCandidateSearchRequest")
  public record Search(
      @NotBlank @Size(max = 100) String query,
      @Schema(description = "0부터 시작하는 페이지 번호. 생략하면 0이다.", defaultValue = "0")
          @Min(0)
          @Max(99_999_999)
          Integer page) {}

  @Schema(name = "BuildingRegisterRequest")
  public record Register(@NotBlank @Pattern(regexp = BUILDING_KEY) String buildingKey) {}

  @Schema(name = "BuildingUnitListRequest")
  public record Units(
      @NotBlank @Pattern(regexp = BUILDING_KEY) String buildingKey,
      @Size(max = 50) @Pattern(regexp = NO_CONTROL) String dongName) {}

  @Schema(name = "BuildingUnitAreaRequest")
  public record UnitArea(
      @NotBlank @Pattern(regexp = BUILDING_KEY) String buildingKey,
      @Size(max = 50) @Pattern(regexp = NO_CONTROL) String dongName,
      @NotBlank @Size(max = 50) @Pattern(regexp = NO_CONTROL) String unitName,
      @Size(max = 100) @Pattern(regexp = NO_CONTROL) String buildingName) {}
}
