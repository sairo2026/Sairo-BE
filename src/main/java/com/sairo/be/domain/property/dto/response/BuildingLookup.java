package com.sairo.be.domain.property.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

public final class BuildingLookup {

  public static final String SOURCE_OFFICIAL = "OFFICIAL";

  private static final BigDecimal PYEONG_NUMERATOR = BigDecimal.valueOf(121);
  private static final BigDecimal PYEONG_DENOMINATOR = BigDecimal.valueOf(400);

  private BuildingLookup() {}

  public static BigDecimal toPyeong(BigDecimal sqm) {
    return sqm.multiply(PYEONG_NUMERATOR)
        .divide(PYEONG_DENOMINATOR)
        .setScale(2, RoundingMode.HALF_UP);
  }

  public enum Status {
    OK,
    NOT_FOUND,
    LOOKUP_UNAVAILABLE,
    RATE_LIMITED
  }

  public enum AreaReason {
    NOT_RECORDED,
    NOT_PROVIDED,
    AMBIGUOUS
  }

  @Schema(name = "BuildingAreaValue")
  public record AreaValue(BigDecimal sqm, BigDecimal pyeong, AreaReason reasonCode, String reason) {

    public static AreaValue of(BigDecimal sqm) {
      return new AreaValue(sqm, toPyeong(sqm), null, null);
    }

    public static AreaValue missing(AreaReason code, String reason) {
      return new AreaValue(null, null, code, reason);
    }
  }

  @Schema(name = "BuildingCandidate")
  public record Candidate(
      String buildingKey, String roadAddress, String jibunAddress, String buildingName) {}

  @Schema(name = "BuildingCandidateSearchResponse")
  public record Candidates(
      boolean available,
      Status status,
      String reason,
      String source,
      Long retryAfterSeconds,
      List<Candidate> items,
      int page,
      boolean hasNext) {

    public static Candidates ok(List<Candidate> items, int page, boolean hasNext) {
      return new Candidates(true, Status.OK, null, SOURCE_OFFICIAL, null, items, page, hasNext);
    }

    public static Candidates empty(Status status, String reason, Long retryAfterSeconds, int page) {
      return new Candidates(
          status == Status.NOT_FOUND,
          status,
          reason,
          SOURCE_OFFICIAL,
          retryAfterSeconds,
          List.of(),
          page,
          false);
    }
  }

  @Schema(name = "BuildingLedgerSummary")
  public record Ledger(
      String ledgerKey,
      String buildingName,
      String dongName,
      String ledgerKind,
      String mainAttach,
      String mainPurpose,
      String otherPurpose,
      String approvalDate,
      String roadAddress,
      String jibunAddress,
      AreaValue landArea,
      AreaValue grossFloorArea,
      @Schema(description = "공식 자료의 생성일자(yyyy-MM-dd). 알 수 없으면 null이다.", nullable = true)
          String sourceDate) {}

  @Schema(name = "BuildingRegisterResponse")
  public record Register(
      boolean available,
      Status status,
      String reason,
      String source,
      Long retryAfterSeconds,
      boolean complete,
      List<Ledger> items) {

    public static Register ok(List<Ledger> items, boolean complete) {
      return new Register(true, Status.OK, null, SOURCE_OFFICIAL, null, complete, items);
    }

    public static Register empty(Status status, String reason, Long retryAfterSeconds) {
      return new Register(
          status == Status.NOT_FOUND,
          status,
          reason,
          SOURCE_OFFICIAL,
          retryAfterSeconds,
          false,
          List.of());
    }
  }

  @Schema(name = "BuildingUnit")
  public record Unit(
      String buildingName, String dongName, String unitName, List<String> floorNames) {}

  @Schema(name = "BuildingUnitListResponse")
  public record Units(
      boolean available,
      Status status,
      String reason,
      String source,
      Long retryAfterSeconds,
      boolean complete,
      String incompleteReason,
      List<String> dongNames,
      List<Unit> items) {

    public static Units ok(
        List<Unit> items, List<String> dongNames, boolean complete, String incompleteReason) {
      return new Units(
          true,
          Status.OK,
          null,
          SOURCE_OFFICIAL,
          null,
          complete,
          incompleteReason,
          dongNames,
          items);
    }

    public static Units noMatch(List<String> dongNames, String reason) {
      return new Units(
          true, Status.OK, reason, SOURCE_OFFICIAL, null, true, null, dongNames, List.of());
    }

    public static Units empty(Status status, String reason, Long retryAfterSeconds) {
      return new Units(
          status == Status.NOT_FOUND,
          status,
          reason,
          SOURCE_OFFICIAL,
          retryAfterSeconds,
          false,
          null,
          List.of(),
          List.of());
    }
  }

  @Schema(name = "BuildingAreaRow")
  public record AreaRow(
      String floorName,
      String kind,
      String mainAttach,
      String mainPurpose,
      String otherPurpose,
      BigDecimal sqm,
      BigDecimal pyeong) {}

  @Schema(name = "BuildingUnitArea")
  public record UnitArea(
      String buildingName,
      String dongName,
      String unitName,
      AreaValue exclusiveArea,
      AreaValue supplyArea,
      List<AreaRow> rows,
      @Schema(description = "공식 자료의 생성일자(yyyy-MM-dd). 알 수 없으면 null이다.", nullable = true)
          String sourceDate) {}

  @Schema(name = "BuildingUnitAreaResponse")
  public record UnitAreas(
      boolean available,
      Status status,
      String reason,
      String source,
      Long retryAfterSeconds,
      boolean complete,
      List<UnitArea> items) {

    public static UnitAreas ok(List<UnitArea> items, boolean complete) {
      return new UnitAreas(true, Status.OK, null, SOURCE_OFFICIAL, null, complete, items);
    }

    public static UnitAreas noMatch(String reason) {
      return new UnitAreas(true, Status.OK, reason, SOURCE_OFFICIAL, null, true, List.of());
    }

    public static UnitAreas empty(Status status, String reason, Long retryAfterSeconds) {
      return new UnitAreas(
          status == Status.NOT_FOUND,
          status,
          reason,
          SOURCE_OFFICIAL,
          retryAfterSeconds,
          false,
          List.of());
    }
  }
}
