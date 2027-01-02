package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.property.dto.response.BuildingLookup;
import com.sairo.be.domain.property.dto.response.BuildingLookup.AreaReason;
import com.sairo.be.domain.property.service.BuildingRegisterClient.AreaRow;
import com.sairo.be.domain.property.service.BuildingRegisterClient.TitleRow;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class BuildingParcelAndAreaRulesTest {

  private static final String KEY = "4183031021" + "1" + "0066" + "0000" + "007779";

  private static AreaRow row(
      String building,
      String dong,
      String unit,
      String floor,
      String kindCode,
      String attachCode,
      String area,
      String otherPurpose) {
    return new AreaRow(
        "ledger-1",
        building,
        dong,
        unit,
        floor,
        kindCode,
        "1".equals(kindCode) ? "전유" : "공용",
        attachCode,
        null,
        "공동주택",
        otherPurpose,
        area == null ? null : new BigDecimal(area),
        null);
  }

  private static AreaRow dated(String kindCode, String sourceDate) {
    AreaRow row = row("가상아파트", "101동", "1001호", "10층", kindCode, "0", "84.97", null);
    return new AreaRow(
        row.ledgerKey(),
        row.buildingName(),
        row.dongName(),
        row.unitName(),
        row.floorName(),
        row.exposPubuseCode(),
        row.exposPubuseName(),
        row.mainAttachCode(),
        row.mainAttachName(),
        row.mainPurpose(),
        row.otherPurpose(),
        row.area(),
        sourceDate);
  }

  private static String unitDate(AreaRow... rows) {
    return BuildingAreaRules.unitAreas(List.of(rows), "101동", "1001호", null).get(0).sourceDate();
  }

  @Test
  void 호_면적의_기준일은_가장_이른_생성일자이고_하나라도_모르면_비운다() {
    assertThat(unitDate(dated("1", "20261105"), dated("2", "20260901"))).isEqualTo("2026-09-01");
    assertThat(unitDate(dated("1", "20261105"), dated("2", null))).isNull();
    assertThat(unitDate(dated("1", "20261399"))).isNull();
  }

  @Test
  void 건물관리번호에서_시군구_법정동_대지구분_본번_부번을_풀어낸다() {
    var parcel = BuildingParcel.fromBuildingKey(KEY).orElseThrow();

    assertThat(parcel).isEqualTo(new BuildingParcel("41830", "31021", "0", "0066", "0000"));
  }

  @Test
  void 산_번지나_본번_0이나_자릿수가_다른_키는_풀지_않는다() {
    assertThat(BuildingParcel.fromBuildingKey("4183031021" + "2" + "0066" + "0000" + "007779"))
        .isEmpty();
    assertThat(BuildingParcel.fromBuildingKey("4183031021" + "1" + "0000" + "0000" + "007779"))
        .isEmpty();
    assertThat(BuildingParcel.fromBuildingKey("4183031021")).isEmpty();
    assertThat(BuildingParcel.fromBuildingKey("4183031021" + "1" + "00A6" + "0000" + "007779"))
        .isEmpty();
    assertThat(BuildingParcel.fromBuildingKey(null)).isEmpty();
  }

  @Test
  void 제곱미터를_평으로_바꿀_때_400분의_121을_곱하고_소수_둘째_자리에서_반올림한다() {
    assertThat(BuildingLookup.toPyeong(new BigDecimal("84.97"))).isEqualByComparingTo("25.70");
    assertThat(BuildingLookup.toPyeong(new BigDecimal("59.99"))).isEqualByComparingTo("18.15");
    assertThat(BuildingLookup.toPyeong(new BigDecimal("100"))).isEqualByComparingTo("30.25");
    assertThat(BuildingLookup.toPyeong(new BigDecimal("0.01"))).isEqualByComparingTo("0.00");
    assertThat(BuildingLookup.toPyeong(new BigDecimal("33.06")).scale()).isEqualTo(2);
    assertThat(BuildingLookup.toPyeong(new BigDecimal("0.5"))).isEqualByComparingTo("0.15");
    assertThat(BuildingLookup.toPyeong(new BigDecimal("1.65"))).isEqualByComparingTo("0.50");
  }

  @Test
  void 대지면적이_0이면_없음과_사유를_돌려주고_추정하지_않는다() {
    var ledgers =
        BuildingAreaRules.ledgers(
            List.of(
                new TitleRow(
                    "fixture-1",
                    "가상아파트",
                    "101동",
                    "집합",
                    "0",
                    "주건축물",
                    "공동주택",
                    "아파트",
                    "20090320",
                    "가상로 1",
                    "가상동 1",
                    BigDecimal.ZERO,
                    new BigDecimal("12345.67"),
                    null)));

    var ledger = ledgers.get(0);
    assertThat(ledger.landArea().sqm()).isNull();
    assertThat(ledger.landArea().pyeong()).isNull();
    assertThat(ledger.landArea().reasonCode()).isEqualTo(AreaReason.NOT_RECORDED);
    assertThat(ledger.grossFloorArea().sqm()).isEqualByComparingTo("12345.67");
    assertThat(ledger.grossFloorArea().pyeong()).isEqualByComparingTo("3734.57");
    assertThat(ledger.approvalDate()).isEqualTo("2009-03-20");
    assertThat(ledger.mainAttach()).isEqualTo("MAIN");
  }

  @Test
  void 호의_전용면적은_주건축물_전유_행만_합산하고_부속과_공용은_따로_보여준다() {
    var rows =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "59.99", null),
            row("가상아파트", "101동", "1001호", "11층", "1", "0", "20.01", null),
            row("가상아파트", "101동", "1001호", "지1층", "1", "1", "3.5", "창고"),
            row("가상아파트", "101동", "1001호", "10층", "2", "0", "12", "계단"),
            row("가상아파트", "101동", "1002호", "10층", "1", "0", "84.97", null));

    var areas = BuildingAreaRules.unitAreas(rows, "101동", "1001호", null);

    assertThat(areas).hasSize(1);
    var area = areas.get(0);
    assertThat(area.exclusiveArea().sqm()).isEqualByComparingTo("80");
    assertThat(area.exclusiveArea().pyeong()).isEqualByComparingTo("24.20");
    assertThat(area.supplyArea().sqm()).isNull();
    assertThat(area.supplyArea().reasonCode()).isEqualTo(AreaReason.NOT_PROVIDED);
    assertThat(area.rows()).hasSize(4);
    assertThat(area.rows())
        .extracting(BuildingLookup.AreaRow::kind)
        .containsExactly("EXCLUSIVE", "EXCLUSIVE", "EXCLUSIVE", "COMMON");
    assertThat(area.rows())
        .extracting(BuildingLookup.AreaRow::mainAttach)
        .containsExactly("MAIN", "MAIN", "ATTACHED", "MAIN");
  }

  @Test
  void 주건축물_구분이_없는_전유면적이_섞이면_합산하지_않고_모호함을_알린다() {
    var rows = List.of(row("가상아파트", "101동", "1001호", "10층", "1", null, "59.99", null));

    var area = BuildingAreaRules.unitAreas(rows, null, "1001호", null).get(0);

    assertThat(area.exclusiveArea().sqm()).isNull();
    assertThat(area.exclusiveArea().reasonCode()).isEqualTo(AreaReason.AMBIGUOUS);
  }

  @Test
  void 전유_행이_없거나_면적이_0이면_전용면적은_없음이다() {
    var rows =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "2", "0", "12", "계단"),
            row("가상아파트", "101동", "1001호", "11층", "1", "0", "0", null));

    var area = BuildingAreaRules.unitAreas(rows, "101동", "1001호", null).get(0);

    assertThat(area.exclusiveArea().sqm()).isNull();
    assertThat(area.exclusiveArea().reasonCode()).isEqualTo(AreaReason.NOT_RECORDED);
  }

  @Test
  void 같은_호_이름이_여러_건물이나_동에_있으면_후보를_나눠서_돌려준다() {
    var rows =
        List.of(
            row("가상아파트 가동", "가동", "101호", "1층", "1", "0", "50", null),
            row("가상아파트 나동", "나동", "101호", "1층", "1", "0", "60", null));

    assertThat(BuildingAreaRules.unitAreas(rows, null, "101호", null)).hasSize(2);
    assertThat(BuildingAreaRules.unitAreas(rows, "나동", "101호", null))
        .singleElement()
        .satisfies(area -> assertThat(area.exclusiveArea().sqm()).isEqualByComparingTo("60"));
    assertThat(BuildingAreaRules.unitAreas(rows, null, "101호", "가상아파트 가동")).hasSize(1);
    assertThat(BuildingAreaRules.unitAreas(rows, "다동", "101호", null)).isEmpty();
  }

  @Test
  void 호_목록은_동과_호를_숫자_순으로_정렬하고_동_목록을_함께_준다() {
    var rows =
        List.of(
            row("가상아파트", "102동", "1001호", "10층", "1", "0", "50", null),
            row("가상아파트", "101동", "202호", "2층", "1", "0", "50", null),
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "50", null),
            row("가상아파트", "101동", "1001호", "10층", "2", "0", "5", null),
            row("가상아파트", "101동", null, "1층", "2", "0", "500", "기계실"));

    var units = BuildingAreaRules.units(rows, null, true);

    assertThat(units.dongNames()).containsExactly("101동", "102동");
    assertThat(units.items())
        .extracting(BuildingLookup.Unit::unitName)
        .containsExactly("202호", "1001호", "1001호");
    assertThat(units.items().get(1).floorNames()).containsExactly("10층");
    assertThat(units.complete()).isTrue();
    assertThat(units.incompleteReason()).isNull();
    assertThat(BuildingAreaRules.units(rows, "102동", true).items()).hasSize(1);
  }

  @Test
  void 쪽_상한으로_일부만_읽었으면_불완전과_안내를_준다() {
    var rows = List.of(row("가상아파트", "101동", "1001호", "10층", "1", "0", "50", null));

    var units = BuildingAreaRules.units(rows, null, false);

    assertThat(units.complete()).isFalse();
    assertThat(units.incompleteReason()).contains("동을 선택");
  }

  @Test
  void 사용승인일은_날짜로_읽을_수_있을_때만_돌려주고_아니면_null이다() {
    assertThat(BuildingAreaRules.isoDate("20090320")).isEqualTo("2009-03-20");
    assertThat(BuildingAreaRules.isoDate("19991231")).isEqualTo("1999-12-31");
    assertThat(BuildingAreaRules.isoDate("20240229")).isEqualTo("2024-02-29");
    assertThat(BuildingAreaRules.isoDate("20230229")).isNull();
    assertThat(BuildingAreaRules.isoDate("00000000")).isNull();
    assertThat(BuildingAreaRules.isoDate("20091340")).isNull();
    assertThat(BuildingAreaRules.isoDate("2009032")).isNull();
    assertThat(BuildingAreaRules.isoDate("abcdefgh")).isNull();
    assertThat(BuildingAreaRules.isoDate(null)).isNull();
  }

  @Test
  void 주건축물_전유_행의_면적이_없으면_읽을_수_없음으로_알리고_부속이나_공용_행은_따지지_않는다() {
    var missingMain =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "40", null),
            row("가상아파트", "101동", "1001호", "10층", "1", "0", null, null));
    var missingAttached =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "40", null),
            row("가상아파트", "101동", "1001호", "지하1층", "1", "1", null, null),
            row("가상아파트", "101동", "1001호", "10층", "2", "0", null, null));
    assertThat(BuildingAreaRules.hasUnreadableExclusiveArea(missingMain, "101동", "1001호", null))
        .isTrue();
    assertThat(BuildingAreaRules.hasUnreadableExclusiveArea(missingAttached, "101동", "1001호", null))
        .isFalse();
  }

  @Test
  void 주건축물_전유_행의_면적이_일부만_0이면_읽을_수_없음이고_모두_0이면_아니다() {
    var someZero =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "40", null),
            row("가상아파트", "101동", "1001호", "11층", "1", "0", "0", null));
    var allZero =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "0", null),
            row("가상아파트", "101동", "1001호", "11층", "1", "0", "0", null));
    var unknownAttachZero =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "40", null),
            row("가상아파트", "101동", "1001호", "11층", "1", null, "0", null));
    assertThat(BuildingAreaRules.hasUnreadableExclusiveArea(someZero, "101동", "1001호", null))
        .isTrue();
    assertThat(BuildingAreaRules.hasUnreadableExclusiveArea(allZero, "101동", "1001호", null))
        .isFalse();
    assertThat(
            BuildingAreaRules.hasUnreadableExclusiveArea(unknownAttachZero, "101동", "1001호", null))
        .isTrue();
  }

  @Test
  void 요청한_동이나_건물명을_견줄_수_없는_전유_행이_있으면_견줄_수_없음으로_알린다() {
    var noDong = List.of(row("가상아파트", null, "1001호", "10층", "1", "0", "40", null));
    var noBuilding = List.of(row(null, "101동", "1001호", "10층", "1", "0", "40", null));
    var commonOnly = List.of(row("가상아파트", null, "1001호", "10층", "2", "0", "40", null));
    assertThat(BuildingAreaRules.hasUncomparableUnitRow(noDong, "101동", "1001호", null)).isTrue();
    assertThat(BuildingAreaRules.hasUncomparableUnitRow(noDong, null, "1001호", null)).isFalse();
    assertThat(BuildingAreaRules.hasUncomparableUnitRow(noBuilding, null, "1001호", "가상아파트"))
        .isTrue();
    assertThat(BuildingAreaRules.hasUncomparableUnitRow(noBuilding, "101동", "1001호", null))
        .isFalse();
    assertThat(BuildingAreaRules.hasUncomparableUnitRow(commonOnly, "101동", "1001호", null))
        .isFalse();
    assertThat(BuildingAreaRules.hasUncomparableDongRow(noDong, "101동")).isTrue();
    assertThat(BuildingAreaRules.hasUncomparableDongRow(noDong, null)).isFalse();
  }

  @Test
  void 같은_호의_전유_행에서_동_건물명_층이_일부만_빠지면_식별이_불완전하다고_알린다() {
    var partialDong =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "40", null),
            row("가상아파트", null, "1001호", "11층", "1", "0", "30", null));
    var partialBuilding =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "40", null),
            row(null, "101동", "1001호", "11층", "1", "0", "30", null));
    var partialFloor =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "40", null),
            row("가상아파트", "101동", "1001호", null, "1", "0", "40", null));
    var complete =
        List.of(
            row("가상아파트", "101동", "1001호", "10층", "1", "0", "40", null),
            row("가상아파트", "102동", "1001호", "10층", "1", "0", "30", null),
            row("가상아파트", null, "공용복도", "10층", "2", "0", "30", null));
    assertThat(BuildingAreaRules.hasInconsistentUnitIdentity(partialDong)).isTrue();
    assertThat(BuildingAreaRules.hasInconsistentUnitIdentity(partialBuilding)).isTrue();
    assertThat(BuildingAreaRules.hasInconsistentUnitIdentity(partialFloor)).isTrue();
    assertThat(BuildingAreaRules.hasInconsistentUnitIdentity(complete)).isFalse();
  }

  @Test
  void 지번_끝_번지는_지원하는_표기만_읽고_산_표기나_앞에_숫자_토큰이_더_붙으면_읽지_않는다() {
    for (String address :
        List.of(
            "경기도 가상군 가상면 12",
            "경기도 가상군 가상면 12번지",
            "경기도 가상군 가상면 12 번지",
            "경기도 가상군 가상산동 12-3",
            "  경기도 가상군 가상면 12-3번지  ",
            "경기도 가산면 12")) {
      assertThat(BuildingParcel.trailingLot(address)).as(address).isPresent();
    }
    assertThat(BuildingParcel.trailingLot("경기도 가상군 가상면 12-3번지").get()).containsExactly(12, 3);
    assertThat(BuildingParcel.trailingLot("경기도 가상군 가상면 12").get()).containsExactly(12, 0);
    for (String address :
        List.of(
            "경기도 가상군 가상면 산 12번지",
            "경기도 가상군 가상면 산12번지",
            "경기도 가상군 가상면 산12",
            "경기도 가상군 산 가상면 12",
            "경기도 가상군 가상면 3 12번지",
            "경기도 가상군 가상면 3-1 12",
            "경기도 가상군 가상면 12번지 가상빌딩",
            "경기도 가상군 가상면 가상리",
            "",
            "경기도 가상군 가상면 12 - 3",
            "경기도 가상군 가상면 12 -3",
            "경기도 가상군 가상면 12- 3",
            "경기도 가상군 가상면 12-3-4",
            "경기도 가상군 가상면 12,3",
            "경기도 가상군 가상면 12 3",
            "경기도 가상군 가상면 (12번지)",
            "경기도 가상군 가상면 12번지,",
            "경기도 가상군 가상면 -12",
            "경기도 가상군 가상면 12-",
            "경기도 가상군 한산 12",
            "경기도 가상군 산서면 12",
            "경기도 가상군 가상면 12-3 번지 번지",
            "경기도 가상군 가상면 12번지번지",
            "경기도 가상군 가상면 12번지 번지",
            "경기도 가상군 가상면 12번지.")) {
      assertThat(BuildingParcel.trailingLot(address)).as(address).isEmpty();
    }
    assertThat(BuildingParcel.trailingLot(null)).isEmpty();
  }

  @Test
  void 대장이_다르거나_식별할_수_없는_같은_호수는_합산하지_않는다() {
    for (String second : new String[] {null, "ledger-2"}) {
      var rows =
          List.of(
              new AreaRow(
                  "ledger-1",
                  null,
                  null,
                  "101호",
                  "1층",
                  "1",
                  "전유",
                  "0",
                  null,
                  null,
                  null,
                  new BigDecimal("30"),
                  null),
              new AreaRow(
                  second,
                  null,
                  null,
                  "101호",
                  "2층",
                  "1",
                  "전유",
                  "0",
                  null,
                  null,
                  null,
                  new BigDecimal("40"),
                  null));
      var area = BuildingAreaRules.unitAreas(rows, null, "101호", null).getFirst();
      assertThat(area.exclusiveArea().sqm()).isNull();
      assertThat(area.exclusiveArea().reasonCode()).isEqualTo(AreaReason.AMBIGUOUS);
    }
  }
}
