package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.property.dto.response.AdResponses.AdContentView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdItemView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdProfileView;
import com.sairo.be.domain.property.entity.AdTypes.AdApprovalKind;
import com.sairo.be.domain.property.entity.AdTypes.AdDirection;
import com.sairo.be.domain.property.entity.AdTypes.AdDirectionBasis;
import com.sairo.be.domain.property.entity.AdTypes.AdFloorBand;
import com.sairo.be.domain.property.entity.AdTypes.AdFormat;
import com.sairo.be.domain.property.entity.AdTypes.AdKind;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceItem;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceType;
import com.sairo.be.domain.property.entity.AdTypes.AdRegistryNote;
import com.sairo.be.domain.property.entity.DealType;
import com.sairo.be.domain.property.repository.AdFactRepository.AdFacts;
import com.sairo.be.domain.property.repository.AdFactRepository.OfferFacts;
import com.sairo.be.domain.property.repository.AdFactRepository.OfficeFacts;
import com.sairo.be.domain.property.repository.AdFactRepository.PropertyFacts;
import com.sairo.be.domain.property.repository.AdFactRepository.StoredProfile;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AdContentBuilderTest {

  private static final LocalDate TODAY = LocalDate.of(2027, 1, 5);
  private static final OfficeFacts OFFICE =
      new OfficeFacts("시험공인중개사사무소", "서울특별시 시험구 시험로 1", "11110-2026-00001", "나대표", "02-555-0100");

  private static PropertyFacts property(String category, Long fee, LocalDate moveIn) {
    return new PropertyFacts(
        1L,
        1L,
        "내부 이름",
        "서울특별시 시험구 시험동 100-1",
        "101동 1203호",
        "최저 구천만원까지 조정 가능",
        category,
        true,
        false,
        5L,
        new BigDecimal("59.90"),
        new BigDecimal("330.00"),
        moveIn,
        true,
        fee);
  }

  private static AdProfileView empty(AdKind kind) {
    return new AdProfileView(
        kind,
        "제목",
        null,
        "서울특별시 시험구 시험동",
        false,
        null,
        AdRegistryNote.NONE,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        false,
        null,
        null,
        null,
        Map.of(),
        false);
  }

  private static AdProfileView full(
      AdKind kind, AdDirectionBasis basis, Integer rooms, AdMaintenanceType fee) {
    return new AdProfileView(
        kind,
        "제목",
        null,
        "서울특별시 시험구 시험동 100-1",
        false,
        "공동주택",
        AdRegistryNote.VIOLATION,
        kind == AdKind.OTHER_BUILDING ? -1 : null,
        AdFloorBand.MID,
        15,
        AdApprovalKind.USE_INSPECTION,
        LocalDate.of(2015, 4, 1),
        AdDirection.SOUTH_EAST,
        basis,
        rooms,
        1,
        false,
        null,
        new BigDecimal("1.20"),
        fee,
        Map.of(),
        false);
  }

  private static AdFacts facts(PropertyFacts property, AdProfileView profile) {
    return new AdFacts(
        OFFICE,
        property,
        List.of(new OfferFacts(DealType.MONTHLY, null, 0L, 800_000L)),
        profile == null ? null : new StoredProfile(profile, 1),
        List.of("가나다라"));
  }

  private static AdContentBuilder.Draft build(PropertyFacts property, AdProfileView profile) {
    return AdContentBuilder.build(facts(property, profile), DealType.MONTHLY, TODAY);
  }

  private static String value(AdContentBuilder.Draft draft, String key) {
    return draft.content().items().stream()
        .filter(item -> item.key().equals(key))
        .map(AdItemView::value)
        .findFirst()
        .orElse(null);
  }

  @Test
  void 광고_정보가_없으면_막고_내부_이름은_어디에도_넣지_않는다() {
    var draft = build(property("APARTMENT", null, null), null);
    assertThat(draft.blockers()).containsExactly("PROFILE");
    assertThat(draft.content().toString()).doesNotContain("내부 이름", "101동", "1203호", "구천만원", "가나다라");
  }

  @Test
  void 종류마다_빠진_법정_항목을_모두_알려준다() {
    assertThat(build(property("LAND", null, null), empty(AdKind.LAND)).blockers())
        .containsExactly("USAGE");
    assertThat(build(property("APARTMENT", null, null), empty(AdKind.MULTI_HOUSE)).blockers())
        .containsExactly(
            "LOCATION",
            "USAGE",
            "FLOOR",
            "TOTAL_FLOORS",
            "APPROVAL_DATE",
            "DIRECTION",
            "ROOMS",
            "BATHROOMS",
            "MOVE_IN",
            "PARKING",
            "MAINTENANCE");
    assertThat(
            build(property("RETAIL_OFFICE", null, null), empty(AdKind.OTHER_BUILDING)).blockers())
        .containsExactly(
            "USAGE",
            "FLOOR",
            "TOTAL_FLOORS",
            "APPROVAL_DATE",
            "DIRECTION",
            "BATHROOMS",
            "MOVE_IN",
            "PARKING");
    assertThat(
            build(property("DETACHED_MULTI", null, null), empty(AdKind.DETACHED_HOUSE)).blockers())
        .contains("LOCATION", "ROOMS", "MAINTENANCE")
        .doesNotContain("FLOOR");
  }

  @Test
  void 사무소_표시_사항과_가격이_없으면_막는다() {
    var facts =
        new AdFacts(
            new OfficeFacts("시험", null, " ", null, null),
            property("LAND", null, null),
            List.of(new OfferFacts(DealType.SALE, 0L, null, null)),
            new StoredProfile(empty(AdKind.LAND), 1),
            List.of());
    assertThat(AdContentBuilder.build(facts, DealType.SALE, TODAY).blockers())
        .containsExactly(
            "PRICE",
            "USAGE",
            "OFFICE_ADDRESS",
            "OFFICE_PHONE",
            "OFFICE_NUMBER",
            "OFFICE_REPRESENTATIVE");
  }

  @Test
  void 필요한_항목이_모두_있으면_고시가_정한_표현으로_적는다() {
    var draft =
        build(
            property("APARTMENT", 90_000L, LocalDate.of(2027, 2, 15)),
            full(AdKind.MULTI_HOUSE, AdDirectionBasis.LIVING_ROOM, 2, AdMaintenanceType.FIXED));
    assertThat(draft.blockers()).isEmpty();
    assertThat(value(draft, "AREA")).isEqualTo("59.9㎡");
    assertThat(value(draft, "PRICE")).isEqualTo("보증금 0원 / 월세 800,000원");
    assertThat(value(draft, "USAGE")).isEqualTo("공동주택 (위반건축물)");
    assertThat(value(draft, "FLOOR")).isEqualTo("중층");
    assertThat(value(draft, "DIRECTION")).isEqualTo("남동향 (거실 기준)");
    assertThat(value(draft, "MOVE_IN")).isEqualTo("2027년 2월 중순 (협의 가능)");
    assertThat(value(draft, "PARKING")).isEqualTo("세대당 1.2대");
    assertThat(value(draft, "MAINTENANCE")).isEqualTo("정액 월 90,000원");
    assertThat(value(draft, "OFFICE_PHONE")).isEqualTo("02-555-0100");
  }

  @Test
  void 주택이_아닌_건물은_방_수와_관리비를_생략하고_방향은_출입구를_기준으로_한다() {
    var draft =
        build(
            property("RETAIL_OFFICE", null, TODAY),
            full(AdKind.OTHER_BUILDING, AdDirectionBasis.MAIN_ENTRANCE, null, null));
    assertThat(draft.blockers()).isEmpty();
    assertThat(value(draft, "FLOOR")).isEqualTo("지하 1층");
    assertThat(
            build(
                    property("RETAIL_OFFICE", null, TODAY),
                    full(AdKind.OTHER_BUILDING, AdDirectionBasis.LIVING_ROOM, null, null))
                .blockers())
        .containsExactly("DIRECTION");
  }

  @Test
  void 정액_관리비가_십만원_이상이면_비목_합계가_맞아야_한다() {
    assertThat(maintenance(150_000L, Map.of(), false)).isNull();
    assertThat(maintenance(150_000L, Map.of(), true)).contains("비목별 금액 확인 불가");
    assertThat(maintenance(150_000L, Map.of(AdMaintenanceItem.COMMON, 140_000L), false)).isNull();
    assertThat(maintenance(150_000L, Map.of(AdMaintenanceItem.COMMON, 150_000L), false))
        .isEqualTo("정액 월 150,000원 (일반(공용)관리비 150,000원)");
  }

  private static String maintenance(
      long amount, Map<AdMaintenanceItem, Long> items, boolean unverified) {
    AdProfileView base = full(AdKind.MULTI_HOUSE, AdDirectionBasis.LIVING_ROOM, 2, null);
    AdProfileView profile =
        new AdProfileView(
            base.kind(),
            base.headline(),
            base.body(),
            base.location(),
            base.lotHiddenByClient(),
            base.usage(),
            base.registryNote(),
            base.floor(),
            base.floorBand(),
            base.totalFloors(),
            base.approvalKind(),
            base.approvalDate(),
            base.direction(),
            base.directionBasis(),
            base.rooms(),
            base.bathrooms(),
            base.immediateMoveIn(),
            base.parkingTotal(),
            base.parkingPerHousehold(),
            AdMaintenanceType.FIXED,
            items,
            unverified);
    return value(build(property("APARTMENT", amount, TODAY), profile), "MAINTENANCE");
  }

  @Test
  void 지난_입주일과_분양권은_막는다() {
    assertThat(
            build(
                    property("PRESALE_RIGHT", 90_000L, TODAY.minusDays(1)),
                    full(
                        AdKind.MULTI_HOUSE,
                        AdDirectionBasis.LIVING_ROOM,
                        2,
                        AdMaintenanceType.FIXED))
                .blockers())
        .containsExactly("UNSUPPORTED_CATEGORY", "MOVE_IN");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "101동 남향",
        "래미안101동",
        "A동 좋은 층",
        "1203호 급매",
        "12 호",
        "문의 010-1234-5678",
        "문의 01012345678",
        "문의 010 1234 5678",
        "문의 02)555-0100",
        "문의 +82 10-1234-5678",
        "문의 1588-1234",
        "메일 a@example.com",
        "900101-1234567",
        "가나다라 님 매물",
        "최저 구천만원까지 조정 가능 합니다"
      })
  void 동호와_연락처와_소유자와_메모는_광고_문구에서_막는다(String text) {
    assertThat(AdPrivateText.violation(text, facts(property("APARTMENT", null, null), null)))
        .isNotNull();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "서울특별시 시험구 시험동 100-1",
        "서울특별시 시험구 상도1동 100-12",
        "2호선 역세권",
        "3층 남동향, 방 2개",
        "100 동향",
        "호텔 3 호텔 근처",
        "2015년 준공, 보증금 10,000,000원"
      })
  void 공개해도_되는_표현은_막지_않는다(String text) {
    assertThat(AdPrivateText.violation(text, facts(property("APARTMENT", null, null), null)))
        .isNull();
  }

  @Test
  void 파일은_수식으로_읽힐_값을_보호하고_따옴표를_겹친다() {
    assertThat(AdRenderer.cell("=1+1")).isEqualTo("\"'=1+1\"");
    assertThat(AdRenderer.cell("가\"나")).isEqualTo("\"가\"\"나\"");
    var content = new AdContentView("제목", null, List.of(new AdItemView("PRICE", "가격", "1,000원")));
    assertThat(AdRenderer.file(AdFormat.FIELDS, content))
        .isEqualTo("\uFEFF\"제목\",\"설명\",\"가격\"\r\n\"제목\",\"\",\"1,000원\"\r\n");
    assertThat(AdRenderer.text(AdFormat.LONG_TEXT, content)).isEqualTo("제목\n\n- 가격: 1,000원");
    assertThat(AdRenderer.text(AdFormat.SHORT_TEXT, content)).isEqualTo("제목\n가격 1,000원");
  }
}
