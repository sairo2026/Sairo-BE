package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.contract.dto.response.ContractFeeResponse.CapPreview;
import com.sairo.be.domain.contract.entity.ContractValues;
import com.sairo.be.domain.contract.entity.DealType;
import com.sairo.be.domain.contract.repository.ContractRepository;
import com.sairo.be.domain.contract.repository.ContractRepository.FeeFacts;
import com.sairo.be.domain.customer.service.CustomerInput;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TimeRules;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class ContractFeeCapService {
  public enum AssetKind {
    HOUSING,
    QUALIFIED_OFFICETEL,
    OTHER
  }

  private record Bracket(long from, int permille, Long fixedCapWon) {}

  private record Schedule(String jurisdiction, LocalDate effectiveSince, String sourceUrl) {}

  private static final Schedule SEOUL =
      new Schedule(
          "SEOUL",
          LocalDate.of(2021, 12, 30),
          "https://land.seoul.go.kr/land/broker/brokerageCommission.do");
  private static final Schedule GYEONGGI =
      new Schedule(
          "GYEONGGI", LocalDate.of(2022, 3, 4), "https://map.gg.go.kr/reb/selectRebInfoView.do");
  private static final Schedule BUSAN =
      new Schedule(
          "BUSAN", LocalDate.of(2022, 2, 16), "https://www.busan.go.kr/depart/ahestateprice");
  private static final Schedule INCHEON =
      new Schedule(
          "INCHEON",
          LocalDate.of(2022, 4, 21),
          "https://www.law.go.kr/LSW/ordinInfoP.do?ordinSeq=1701965");
  private static final Schedule SEJONG =
      new Schedule(
          "SEJONG",
          LocalDate.of(2023, 4, 17),
          "https://www.law.go.kr/LSW/ordinInfoP.do?ordinSeq=1802169");
  private static final Schedule DAEJEON =
      new Schedule(
          "DAEJEON", LocalDate.of(2024, 5, 17), "https://www.law.go.kr/자치법규/대전광역시주택의중개보수등에관한조례");
  private static final Schedule ULSAN =
      new Schedule(
          "ULSAN",
          LocalDate.of(2025, 7, 3),
          "https://www.ulsan.go.kr/u/metro/contents.ulsan?mId=001005011001001000");
  private static final Schedule DAEGU = ordinance("DAEGU", LocalDate.of(2023, 8, 10), 1846727);
  private static final Schedule GANGWON = ordinance("GANGWON", LocalDate.of(2023, 9, 27), 1862753);
  private static final Schedule CHUNGBUK =
      ordinance("CHUNGBUK", LocalDate.of(2025, 7, 11), 2056017);
  private static final Schedule CHUNGNAM =
      ordinance("CHUNGNAM", LocalDate.of(2025, 9, 30), 2074461);
  private static final Schedule JEONBUK = ordinance("JEONBUK", LocalDate.of(2024, 1, 18), 1902493);
  private static final Schedule GYEONGBUK =
      ordinance("GYEONGBUK", LocalDate.of(2025, 1, 1), 2004189);
  private static final Schedule GYEONGNAM =
      ordinance("GYEONGNAM", LocalDate.of(2024, 8, 1), 1960657);
  private static final Schedule JEJU = ordinance("JEJU", LocalDate.of(2023, 5, 10), 1808059);
  private static final Schedule GWANGJU = ordinance("GWANGJU", LocalDate.of(2023, 9, 25), 1855347);
  private static final Schedule JEONNAM = ordinance("JEONNAM", LocalDate.of(2024, 12, 19), 1994307);
  private static final Schedule JEONNAM_GWANGJU =
      ordinance("JEONNAM_GWANGJU", LocalDate.of(2026, 11, 12), 2185237);
  private static final Schedule NATIONAL =
      new Schedule(
          "NATIONAL",
          LocalDate.of(2015, 1, 6),
          "https://www.law.go.kr/LSW/lsLinkCommonInfo.do?lsJoLnkSeq=1013419503");
  private static final Schedule OFFICETEL =
      new Schedule(
          "NATIONAL",
          LocalDate.of(2015, 1, 6),
          "https://www.law.go.kr/LSW/flDownload.do?flSeq=168170299");
  private static final Set<String> HOUSING_CATEGORIES =
      Set.of("APARTMENT", "DETACHED_MULTI", "ROWHOUSE_MULTI");
  private static final Set<String> OTHER_CATEGORIES =
      Set.of("COMMERCIAL_BUILDING", "LAND", "RETAIL_OFFICE", "FACTORY_WAREHOUSE", "LODGING");

  private static final List<Bracket> HOUSING_SALE =
      List.of(
          new Bracket(1_500_000_000L, 7, null),
          new Bracket(1_200_000_000L, 6, null),
          new Bracket(900_000_000L, 5, null),
          new Bracket(200_000_000L, 4, null),
          new Bracket(50_000_000L, 5, 800_000L),
          new Bracket(0, 6, 250_000L));
  private static final List<Bracket> HOUSING_LEASE =
      List.of(
          new Bracket(1_500_000_000L, 6, null),
          new Bracket(1_200_000_000L, 5, null),
          new Bracket(600_000_000L, 4, null),
          new Bracket(100_000_000L, 3, null),
          new Bracket(50_000_000L, 4, 300_000L),
          new Bracket(0, 5, 200_000L));

  private final ContractRepository contracts;
  private final Clock clock;

  public ContractFeeCapService(ContractRepository contracts, Clock clock) {
    this.contracts = contracts;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public CapPreview preview(StaffPrincipal principal, Long contractId, AssetKind assetKind) {
    var contract =
        contracts
            .find(principal.officeId(), contractId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    LocalDate asOf = contract.values().signedDate();
    if (asOf == null) {
      asOf = ContractSupport.today(clock.instant());
    }
    FeeFacts facts =
        contracts
            .findFeeFacts(
                contract.officeId(), contract.propertyId(), TimeRules.startOfDisplayDay(asOf))
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    requireMatchingAssetKind(assetKind, facts);
    if (assetKind == AssetKind.HOUSING
        && contract.values().signedDate() != null
        && facts.addressChanged()) {
      throw CustomerInput.invalid(
          "officeAddress", FieldErrorCode.INVALID_VALUE, "체결 당시 사무소의 소재지를 확인해 주세요.");
    }
    return calculate(contract.values(), facts.officeAddress(), asOf, assetKind);
  }

  private static void requireMatchingAssetKind(AssetKind kind, FeeFacts facts) {
    String code = facts.categoryCode();
    if ("PRESALE_RIGHT".equals(code)) {
      throw CustomerInput.invalid(
          "assetKind", FieldErrorCode.INVALID_VALUE, "분양권 거래는 계약 당시 납부액과 프리미엄을 확인해 주세요.");
    }
    boolean matches =
        switch (kind) {
          case HOUSING -> HOUSING_CATEGORIES.contains(code);
          case QUALIFIED_OFFICETEL ->
              "OFFICETEL".equals(code)
                  && facts.exclusiveArea() != null
                  && facts.exclusiveArea().signum() > 0
                  && facts.exclusiveArea().compareTo(BigDecimal.valueOf(85)) <= 0;
          case OTHER ->
              OTHER_CATEGORIES.contains(code)
                  || ("OFFICETEL".equals(code)
                      && facts.exclusiveArea() != null
                      && facts.exclusiveArea().compareTo(BigDecimal.valueOf(85)) > 0);
        };
    if (!matches) {
      throw CustomerInput.invalid(
          "assetKind", FieldErrorCode.INVALID_VALUE, "등록한 매물 분류와 전용면적을 확인해 주세요.");
    }
  }

  static CapPreview calculate(
      ContractValues values, String officeAddress, LocalDate asOf, AssetKind assetKind) {
    Schedule schedule =
        switch (assetKind) {
          case HOUSING -> housingSchedule(officeAddress, asOf);
          case QUALIFIED_OFFICETEL -> OFFICETEL;
          case OTHER -> NATIONAL;
        };
    if (asOf.isBefore(schedule.effectiveSince())) {
      throw CustomerInput.invalid(
          "signedDate", FieldErrorCode.OUT_OF_RANGE, "확인된 중개보수 기준의 시행일 이전 계약입니다.");
    }
    long transactionValue = transactionValue(values);
    Bracket bracket =
        switch (assetKind) {
          case HOUSING ->
              (values.dealType() == DealType.SALE ? HOUSING_SALE : HOUSING_LEASE)
                  .stream()
                      .filter(item -> transactionValue >= item.from())
                      .findFirst()
                      .orElseThrow();
          case QUALIFIED_OFFICETEL ->
              new Bracket(0, values.dealType() == DealType.SALE ? 5 : 4, null);
          case OTHER -> new Bracket(0, 9, null);
        };
    long fee =
        BigDecimal.valueOf(transactionValue)
            .multiply(BigDecimal.valueOf(bracket.permille()))
            .divide(BigDecimal.valueOf(1_000), 0, RoundingMode.DOWN)
            .longValueExact();
    long cap = bracket.fixedCapWon() == null ? fee : Math.min(fee, bracket.fixedCapWon());
    return new CapPreview(
        assetKind.name(),
        values.dealType().name(),
        asOf,
        schedule.jurisdiction(),
        schedule.effectiveSince(),
        schedule.sourceUrl(),
        transactionValue,
        bracket.permille(),
        bracket.fixedCapWon(),
        cap);
  }

  private static Schedule ordinance(String jurisdiction, LocalDate effectiveSince, int sequence) {
    return new Schedule(
        jurisdiction,
        effectiveSince,
        "https://www.law.go.kr/LSW/ordinInfoP.do?ordinSeq=" + sequence);
  }

  private static Schedule housingSchedule(String address, LocalDate asOf) {
    String region = address == null ? "" : address.strip().split("\\s+", 2)[0];
    return switch (region) {
      case "서울", "서울시", "서울특별시" -> SEOUL;
      case "경기", "경기도" -> GYEONGGI;
      case "부산", "부산시", "부산광역시" -> BUSAN;
      case "인천", "인천시", "인천광역시" -> INCHEON;
      case "세종", "세종시", "세종특별자치시" -> SEJONG;
      case "대전", "대전시", "대전광역시" -> DAEJEON;
      case "울산", "울산시", "울산광역시" -> ULSAN;
      case "대구", "대구시", "대구광역시" -> DAEGU;
      case "강원", "강원도", "강원특별자치도" -> GANGWON;
      case "충북", "충청북도" -> CHUNGBUK;
      case "충남", "충청남도" -> CHUNGNAM;
      case "전북", "전라북도", "전북특별자치도" -> JEONBUK;
      case "경북", "경상북도" -> GYEONGBUK;
      case "경남", "경상남도" -> GYEONGNAM;
      case "제주", "제주도", "제주특별자치도" -> JEJU;
      case "전남광주통합특별시" -> JEONNAM_GWANGJU;
      case "광주광역시" -> asOf.isBefore(JEONNAM_GWANGJU.effectiveSince()) ? GWANGJU : JEONNAM_GWANGJU;
      case "전남", "전라남도" ->
          asOf.isBefore(JEONNAM_GWANGJU.effectiveSince()) ? JEONNAM : JEONNAM_GWANGJU;
      default ->
          throw CustomerInput.invalid(
              "officeAddress", FieldErrorCode.INVALID_VALUE, "등록 사무소 소재지의 중개보수 기준을 확인할 수 없습니다.");
    };
  }

  private static long transactionValue(ContractValues values) {
    return switch (values.dealType()) {
      case SALE -> amount(values.salePrice(), "salePrice");
      case JEONSE -> amount(values.depositAmount(), "depositAmount");
      case MONTHLY -> {
        long deposit = amount(values.depositAmount(), "depositAmount");
        long rent = amount(values.monthlyRentAmount(), "monthlyRentAmount");
        try {
          long base = Math.addExact(deposit, Math.multiplyExact(rent, 100));
          yield base < 50_000_000L ? deposit + rent * 70 : base;
        } catch (ArithmeticException e) {
          throw CustomerInput.invalid(
              "monthlyRentAmount", FieldErrorCode.OUT_OF_RANGE, "환산 거래금액이 지원 범위를 초과합니다.");
        }
      }
    };
  }

  private static long amount(Long value, String field) {
    if (value == null || value < 0) {
      throw CustomerInput.invalid(field, FieldErrorCode.INVALID_VALUE, "계약의 거래금액을 확인해 주세요.");
    }
    return value;
  }
}
