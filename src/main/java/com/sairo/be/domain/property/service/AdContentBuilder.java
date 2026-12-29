package com.sairo.be.domain.property.service;

import static com.sairo.be.domain.property.service.AdContent.item;

import com.sairo.be.domain.property.dto.response.AdResponses.AdContentView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdItemView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdProfileView;
import com.sairo.be.domain.property.entity.AdTypes.AdDirectionBasis;
import com.sairo.be.domain.property.entity.AdTypes.AdKind;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceItem;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceType;
import com.sairo.be.domain.property.entity.AdTypes.AdRegistryNote;
import com.sairo.be.domain.property.entity.DealType;
import com.sairo.be.domain.property.repository.AdFactRepository.AdFacts;
import com.sairo.be.domain.property.repository.AdFactRepository.OfferFacts;
import com.sairo.be.domain.property.repository.AdFactRepository.OfficeFacts;
import com.sairo.be.domain.property.repository.AdFactRepository.PropertyFacts;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class AdContentBuilder {

  static final String PRESALE_CODE = "PRESALE_RIGHT";
  static final long FIXED_BREAKDOWN_MIN = 100_000;
  static final String BUILDING_DONG = "BUILDING_DONG";

  record Draft(AdContentView content, List<String> blockers) {}

  private final AdFacts facts;
  private final DealType dealType;
  private final LocalDate today;
  private final List<AdItemView> items = new ArrayList<>();
  private final List<String> blockers = new ArrayList<>();

  private AdContentBuilder(AdFacts facts, DealType dealType, LocalDate today) {
    this.facts = facts;
    this.dealType = dealType;
    this.today = today;
  }

  static Draft build(AdFacts facts, DealType dealType, LocalDate today) {
    return new AdContentBuilder(facts, dealType, today).build();
  }

  static List<String> closedReasons(AdFacts facts, DealType dealType) {
    List<String> reasons = new ArrayList<>();
    if (facts.property().archived()) {
      reasons.add("PROPERTY_ARCHIVED");
    }
    if (!facts.property().active()) {
      reasons.add("PROPERTY_DRAFT");
    }
    if (offer(facts, dealType) == null) {
      reasons.add("OFFER_CLOSED");
    }
    if (PRESALE_CODE.equals(facts.property().categoryCode())) {
      reasons.add("UNSUPPORTED_CATEGORY");
    }
    return reasons;
  }

  static List<String> ownNotices(AdFacts facts) {
    return facts.profile() != null && facts.profile().view().kind() == AdKind.MULTI_HOUSE
        ? List.of(BUILDING_DONG)
        : List.of();
  }

  private static OfferFacts offer(AdFacts facts, DealType dealType) {
    return facts.offers().stream()
        .filter(offer -> offer.dealType() == dealType)
        .findFirst()
        .orElse(null);
  }

  private Draft build() {
    blockers.addAll(closedReasons(facts, dealType));
    String headline = null;
    String body = null;
    if (facts.profile() == null) {
      blockers.add("PROFILE");
    } else {
      AdProfileView profile = facts.profile().view();
      headline = profile.headline();
      body = profile.body();
      if (Stream.of(headline, body, profile.location(), profile.usage())
          .anyMatch(text -> AdPrivateText.violation(text, facts) != null)) {
        blockers.add("PRIVATE_DATA");
      }
      location(profile);
      area(profile);
    }
    price();
    if (facts.profile() != null) {
      AdProfileView profile = facts.profile().view();
      usage(profile);
      if (profile.kind().building()) {
        building(profile);
      }
    }
    office();
    return new Draft(new AdContentView(headline, body, List.copyOf(items)), List.copyOf(blockers));
  }

  private void put(String key, String label, String value) {
    if (value == null || value.isBlank()) {
      blockers.add(key);
    } else {
      items.add(item(key, label, value));
    }
  }

  private void location(AdProfileView profile) {
    boolean lotRequired =
        profile.kind() == AdKind.MULTI_HOUSE
            || (profile.kind() == AdKind.DETACHED_HOUSE && !profile.lotHiddenByClient());
    boolean lotMissing = profile.location().chars().noneMatch(Character::isDigit);
    put("LOCATION", "소재지", lotRequired && lotMissing ? null : profile.location());
  }

  private void area(AdProfileView profile) {
    PropertyFacts property = facts.property();
    boolean land = profile.kind() == AdKind.LAND;
    BigDecimal area = land ? property.landAreaSqm() : property.exclusiveAreaSqm();
    put(
        "AREA",
        land ? "토지면적" : "전용면적",
        area == null || area.signum() <= 0
            ? null
            : area.stripTrailingZeros().toPlainString() + "㎡");
  }

  private void price() {
    String type =
        switch (dealType) {
          case SALE -> "매매";
          case JEONSE -> "전세";
          case MONTHLY -> "월세";
        };
    items.add(item("DEAL_TYPE", "거래 형태", type));
    OfferFacts offer = offer(facts, dealType);
    if (offer == null) {
      return;
    }
    String price =
        switch (dealType) {
          case SALE -> positive(offer.salePrice()) ? "매매가 " + won(offer.salePrice()) : null;
          case JEONSE ->
              positive(offer.depositAmount()) ? "보증금 " + won(offer.depositAmount()) : null;
          case MONTHLY ->
              offer.depositAmount() != null && positive(offer.monthlyRentAmount())
                  ? "보증금 " + won(offer.depositAmount()) + " / 월세 " + won(offer.monthlyRentAmount())
                  : null;
        };
    put("PRICE", "가격", price);
  }

  private void usage(AdProfileView profile) {
    String usage = profile.usage();
    if (usage != null && profile.registryNote() == AdRegistryNote.UNREGISTERED) {
      usage += " (미등기건물)";
    } else if (usage != null && profile.registryNote() == AdRegistryNote.VIOLATION) {
      usage += " (위반건축물)";
    }
    put("USAGE", profile.kind() == AdKind.LAND ? "지목" : "건축물 용도", usage);
  }

  private void building(AdProfileView profile) {
    boolean house = profile.kind().house();
    floor(profile);
    put("TOTAL_FLOORS", "총 층수", profile.totalFloors() == null ? null : profile.totalFloors() + "층");
    put(
        "APPROVAL_DATE",
        profile.approvalKind() == null ? "사용승인일" : profile.approvalKind().label,
        profile.approvalKind() == null
                || profile.approvalDate() == null
                || profile.approvalDate().isAfter(today)
            ? null
            : profile.approvalDate().toString());
    boolean basisMatches =
        profile.directionBasis() != null
            && house == (profile.directionBasis() != AdDirectionBasis.MAIN_ENTRANCE);
    put(
        "DIRECTION",
        "방향",
        profile.direction() == null || !basisMatches
            ? null
            : profile.direction().label + " (" + profile.directionBasis().label + " 기준)");
    if (house || profile.rooms() != null) {
      put("ROOMS", "방 수", profile.rooms() == null ? null : profile.rooms() + "개");
    }
    put("BATHROOMS", "욕실 수", profile.bathrooms() == null ? null : profile.bathrooms() + "개");
    put("MOVE_IN", "입주가능일", moveIn(profile));
    put("PARKING", "주차대수", parking(profile));
    if (house || profile.maintenanceType() != null) {
      put("MAINTENANCE", "관리비", maintenance(profile));
    }
  }

  private void floor(AdProfileView profile) {
    Integer floor = profile.floor();
    boolean valid =
        floor != null && profile.totalFloors() != null && floor <= profile.totalFloors();
    String text = floor == null ? null : floor < 0 ? "지하 " + Math.abs(floor) + "층" : floor + "층";
    if (profile.kind() == AdKind.MULTI_HOUSE && floor == null && profile.floorBand() != null) {
      text = profile.floorBand().label;
      valid = true;
    }
    if (profile.kind() != AdKind.DETACHED_HOUSE || floor != null) {
      put("FLOOR", "해당 층", valid ? text : null);
    }
  }

  private String moveIn(AdProfileView profile) {
    if (profile.immediateMoveIn()) {
      return "즉시입주";
    }
    LocalDate date = facts.property().moveInDate();
    if (date == null || date.isBefore(today)) {
      return null;
    }
    if (!facts.property().moveInNegotiable()) {
      return date.toString();
    }
    String part = date.getDayOfMonth() <= 10 ? "초순" : date.getDayOfMonth() <= 20 ? "중순" : "하순";
    return date.getYear() + "년 " + date.getMonthValue() + "월 " + part + " (협의 가능)";
  }

  private static String parking(AdProfileView profile) {
    String text =
        Stream.of(
                profile.parkingTotal() == null ? null : "총 " + profile.parkingTotal() + "대",
                profile.parkingPerHousehold() == null
                    ? null
                    : "세대당 "
                        + profile.parkingPerHousehold().stripTrailingZeros().toPlainString()
                        + "대")
            .filter(java.util.Objects::nonNull)
            .collect(Collectors.joining(" / "));
    return text.isEmpty() ? null : text;
  }

  private String maintenance(AdProfileView profile) {
    if (profile.maintenanceType() == null) {
      return null;
    }
    if (profile.maintenanceType() == AdMaintenanceType.NONE) {
      return "없음";
    }
    Long amount = facts.property().maintenanceFeeAmount();
    if (!positive(amount)) {
      return null;
    }
    Map<AdMaintenanceItem, Long> parts = profile.maintenanceItems();
    if (profile.maintenanceType() == AdMaintenanceType.VARIABLE) {
      return "월 평균 "
          + won(amount)
          + (parts.isEmpty()
              ? ""
              : " ("
                  + parts.keySet().stream()
                      .map(part -> part.label)
                      .collect(Collectors.joining(", "))
                  + " 포함)");
    }
    if (parts.isEmpty()) {
      if (amount < FIXED_BREAKDOWN_MIN) {
        return "정액 월 " + won(amount);
      }
      return profile.maintenanceUnverified()
          ? "정액 월 " + won(amount) + " (의뢰인이 세부내역을 제시하지 않아 비목별 금액 확인 불가)"
          : null;
    }
    if (parts.values().stream().anyMatch(java.util.Objects::isNull)
        || parts.values().stream().mapToLong(Long::longValue).sum() != amount) {
      return null;
    }
    return "정액 월 "
        + won(amount)
        + " ("
        + parts.entrySet().stream()
            .map(part -> part.getKey().label + " " + won(part.getValue()))
            .collect(Collectors.joining(", "))
        + ")";
  }

  private void office() {
    OfficeFacts office = facts.office();
    put("OFFICE_NAME", "중개사무소", office.name());
    put("OFFICE_ADDRESS", "사무소 소재지", office.address());
    put("OFFICE_PHONE", "사무소 전화", office.registeredPhone());
    put("OFFICE_NUMBER", "등록번호", office.licenseNumber());
    put("OFFICE_REPRESENTATIVE", "개업공인중개사", office.representativeName());
  }

  private static boolean positive(Long value) {
    return value != null && value > 0;
  }

  private static String won(long value) {
    return String.format(Locale.ROOT, "%,d원", value);
  }
}
