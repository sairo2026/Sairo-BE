package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.property.service.PropertyInputParser;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

public final class ImportTargetFields {

  public static final String CUSTOMER_SOURCE_ID = "customerSourceId";
  public static final String CUSTOMER_NAME = "customerName";
  public static final String CUSTOMER_IS_CORPORATION = "customerIsCorporation";
  public static final String CUSTOMER_PHONE = "customerPhone";
  public static final String CUSTOMER_SECONDARY_PHONE = "customerSecondaryPhone";
  public static final String CUSTOMER_EMAIL = "customerEmail";
  public static final String CUSTOMER_MEMO = "customerMemo";
  public static final String CUSTOMER_ROLE = "customerRole";
  public static final String CUSTOMER_DEMAND_DEAL_TYPE = "customerDemandDealType";
  public static final String CUSTOMER_DEMAND_REGION = "customerDemandRegion";
  public static final String CUSTOMER_DEMAND_PRICE_MIN = "customerDemandPriceMin";
  public static final String CUSTOMER_DEMAND_PRICE_MAX = "customerDemandPriceMax";
  public static final String CUSTOMER_DEMAND_DEPOSIT_MIN = "customerDemandDepositMin";
  public static final String CUSTOMER_DEMAND_DEPOSIT_MAX = "customerDemandDepositMax";
  public static final String CUSTOMER_DEMAND_RENT_MIN = "customerDemandRentMin";
  public static final String CUSTOMER_DEMAND_RENT_MAX = "customerDemandRentMax";
  public static final String CUSTOMER_DEMAND_AREA_MIN = "customerDemandAreaMin";
  public static final String CUSTOMER_DEMAND_AREA_MAX = "customerDemandAreaMax";
  public static final String PROPERTY_SOURCE_ID = "propertySourceId";
  public static final String PROPERTY_NAME = "propertyName";
  public static final String PROPERTY_ADDRESS = "propertyAddress";
  public static final String PROPERTY_ADDRESS_DETAIL = "propertyAddressDetail";
  public static final String EXCLUSIVE_AREA = "exclusiveAreaSqm";
  public static final String COMMON_AREA = "commonAreaSqm";
  public static final String SUPPLY_AREA = "supplyAreaSqm";
  public static final String LAND_AREA = "landAreaSqm";
  public static final String GROSS_FLOOR_AREA = "grossFloorAreaSqm";
  public static final String MOVE_IN_DATE = "moveInDate";
  public static final String MOVE_IN_NEGOTIABLE = "moveInNegotiable";
  public static final String MAINTENANCE_FEE_AMOUNT = "maintenanceFeeAmount";
  public static final String MAINTENANCE_FEE_ITEMS = "maintenanceFeeItems";
  public static final String OCCUPANCY_STATUS = "occupancyStatus";
  public static final String PROPERTY_DESCRIPTION = "propertyDescription";
  public static final String PROPERTY_MEMO = "propertyMemo";
  public static final String PROPERTY_BUILDING_NAME = "propertyBuildingName";
  public static final String PROPERTY_DEAL_TYPE = "propertyDealType";
  public static final String PROPERTY_SALE_PRICE = "propertySalePrice";
  public static final String PROPERTY_DEPOSIT = "propertyDepositAmount";
  public static final String PROPERTY_MONTHLY_RENT = "propertyMonthlyRentAmount";
  public static final String PROPERTY_MANAGER_NAME = "propertyManagerName";

  public static final String CONTRACT_SOURCE_ID = "contractSourceId";
  public static final String CONTRACT_PROPERTY_SOURCE_ID = "contractPropertySourceId";
  public static final String CONTRACT_PROPERTY_ADDRESS = "contractPropertyAddress";
  public static final String CONTRACT_PROPERTY_ADDRESS_DETAIL = "contractPropertyAddressDetail";
  public static final String CONTRACT_DEAL_TYPE = "contractDealType";
  public static final String CONTRACT_SIGNED_DATE = "contractSignedDate";
  public static final String CONTRACT_SALE_PRICE = "contractSalePrice";
  public static final String CONTRACT_DEPOSIT = "contractDepositAmount";
  public static final String CONTRACT_MONTHLY_RENT = "contractMonthlyRentAmount";
  public static final String CONTRACT_BALANCE_DUE_DATE = "contractBalanceDueDate";
  public static final String CONTRACT_LEASE_START = "contractLeaseStartDate";
  public static final String CONTRACT_LEASE_END = "contractLeaseEndDate";
  public static final String CONTRACT_ENDED = "contractEnded";
  public static final String CONTRACT_ENDED_DATE = "contractEndedDate";
  public static final String CONTRACT_SELLER_NAME = "contractSellerName";
  public static final String CONTRACT_SELLER_PHONE = "contractSellerPhone";
  public static final String CONTRACT_SELLER_SOURCE_ID = "contractSellerSourceId";
  public static final String CONTRACT_BUYER_NAME = "contractBuyerName";
  public static final String CONTRACT_BUYER_PHONE = "contractBuyerPhone";
  public static final String CONTRACT_BUYER_SOURCE_ID = "contractBuyerSourceId";
  public static final String CONTRACT_MEMO = "contractMemo";

  public static final String AUTO_SOURCE_ID_PREFIX = "SAIRO-AUTO-";

  public static final String EXTRA_INFO = "EXTRA_INFO";
  public static final String COLUMN_CORRECTION_PREFIX = "extra:";
  public static final String EXCLUDED_PREFIX = "EXCLUDED:";
  public static final String EXTRA_INFO_HEADING = "[이전 자료 원본 열]";
  public static final String EXCLUDE_EMPTY = "EMPTY";
  public static final String EXCLUDE_DUPLICATE = "DUPLICATE";

  public static final String EXCLUDE_NOT_NEEDED = "NOT_NEEDED";
  public static final String EXCLUDE_SENSITIVE = "SENSITIVE";

  private static final List<String> EXCLUDE_REASONS =
      List.of(EXCLUDE_EMPTY, EXCLUDE_DUPLICATE, EXCLUDE_NOT_NEEDED, EXCLUDE_SENSITIVE);

  private static final Set<String> MULTI_COLUMN_FIELDS =
      Set.of(CUSTOMER_MEMO, PROPERTY_MEMO, PROPERTY_DESCRIPTION, CONTRACT_MEMO);

  private static final List<ImportTargetField> CUSTOMER =
      List.of(
          new ImportTargetField(CUSTOMER_SOURCE_ID, "원본 고객 ID", "string", false),
          new ImportTargetField(CUSTOMER_NAME, "고객명", "string", true),
          new ImportTargetField(CUSTOMER_IS_CORPORATION, "법인 여부", "boolean", false),
          new ImportTargetField(CUSTOMER_PHONE, "연락처", "string", false),
          new ImportTargetField(CUSTOMER_SECONDARY_PHONE, "보조 연락처", "string", false),
          new ImportTargetField(CUSTOMER_EMAIL, "이메일", "string", false),
          new ImportTargetField(CUSTOMER_MEMO, "고객 메모", "string", false),
          new ImportTargetField(CUSTOMER_ROLE, "고객 구분(매수·매도·임대·임차)", "string", false),
          new ImportTargetField(CUSTOMER_DEMAND_DEAL_TYPE, "희망 거래유형", "string", false),
          new ImportTargetField(CUSTOMER_DEMAND_REGION, "희망 지역", "string", false),
          new ImportTargetField(CUSTOMER_DEMAND_PRICE_MIN, "희망 매매가 최소", "number", false),
          new ImportTargetField(CUSTOMER_DEMAND_PRICE_MAX, "희망 매매가 최대", "number", false),
          new ImportTargetField(CUSTOMER_DEMAND_DEPOSIT_MIN, "희망 보증금 최소", "number", false),
          new ImportTargetField(CUSTOMER_DEMAND_DEPOSIT_MAX, "희망 보증금 최대", "number", false),
          new ImportTargetField(CUSTOMER_DEMAND_RENT_MIN, "희망 월세 최소", "number", false),
          new ImportTargetField(CUSTOMER_DEMAND_RENT_MAX, "희망 월세 최대", "number", false),
          new ImportTargetField(CUSTOMER_DEMAND_AREA_MIN, "희망 면적(㎡) 최소", "number", false),
          new ImportTargetField(CUSTOMER_DEMAND_AREA_MAX, "희망 면적(㎡) 최대", "number", false));

  static final Set<String> CUSTOMER_DEMAND =
      new LinkedHashSet<>(
          List.of(
              CUSTOMER_DEMAND_DEAL_TYPE,
              CUSTOMER_DEMAND_REGION,
              CUSTOMER_DEMAND_PRICE_MIN,
              CUSTOMER_DEMAND_PRICE_MAX,
              CUSTOMER_DEMAND_DEPOSIT_MIN,
              CUSTOMER_DEMAND_DEPOSIT_MAX,
              CUSTOMER_DEMAND_RENT_MIN,
              CUSTOMER_DEMAND_RENT_MAX,
              CUSTOMER_DEMAND_AREA_MIN,
              CUSTOMER_DEMAND_AREA_MAX));

  private static final List<ImportTargetField> PROPERTY =
      List.of(
          new ImportTargetField(PROPERTY_SOURCE_ID, "원본 매물 ID", "string", false),
          new ImportTargetField(PROPERTY_NAME, "매물명", "string", true),
          new ImportTargetField(PROPERTY_ADDRESS, "기본주소", "string", false),
          new ImportTargetField(PROPERTY_ADDRESS_DETAIL, "상세주소", "string", false),
          new ImportTargetField(EXCLUSIVE_AREA, "전용면적(㎡)", "number", false),
          new ImportTargetField(COMMON_AREA, "공용면적(㎡)", "number", false),
          new ImportTargetField(SUPPLY_AREA, "공급면적(㎡)", "number", false),
          new ImportTargetField(LAND_AREA, "대지면적(㎡)", "number", false),
          new ImportTargetField(GROSS_FLOOR_AREA, "연면적(㎡)", "number", false),
          new ImportTargetField(MOVE_IN_DATE, "입주 가능일", "date", false),
          new ImportTargetField(MOVE_IN_NEGOTIABLE, "입주일 협의 가능 여부", "boolean", false),
          new ImportTargetField(MAINTENANCE_FEE_AMOUNT, "관리비 금액", "number", false),
          new ImportTargetField(MAINTENANCE_FEE_ITEMS, "관리비 포함 항목", "string", false),
          new ImportTargetField(OCCUPANCY_STATUS, "점유상태", "string", false),
          new ImportTargetField(PROPERTY_DESCRIPTION, "매물 설명", "string", false),
          new ImportTargetField(PROPERTY_MEMO, "매물 메모", "string", false),
          new ImportTargetField(PROPERTY_DEAL_TYPE, "거래유형", "string", false),
          new ImportTargetField(PROPERTY_SALE_PRICE, "매매가", "number", false),
          new ImportTargetField(PROPERTY_DEPOSIT, "보증금", "number", false),
          new ImportTargetField(PROPERTY_MONTHLY_RENT, "월세", "number", false),
          new ImportTargetField(PROPERTY_MANAGER_NAME, "담당자 이름", "string", false));

  private static final List<ImportTargetField> PROPERTY_WITH_BUILDING =
      Stream.concat(
              PROPERTY.stream(),
              Stream.of(new ImportTargetField(PROPERTY_BUILDING_NAME, "건물명", "string", false)))
          .toList();

  private static final List<ImportTargetField> CONTRACT =
      List.of(
          new ImportTargetField(CONTRACT_SOURCE_ID, "원본 계약 번호", "string", false),
          new ImportTargetField(CONTRACT_PROPERTY_SOURCE_ID, "원본 매물 번호", "string", false),
          new ImportTargetField(CONTRACT_PROPERTY_ADDRESS, "매물 주소", "string", false),
          new ImportTargetField(CONTRACT_PROPERTY_ADDRESS_DETAIL, "매물 상세주소", "string", false),
          new ImportTargetField(CONTRACT_DEAL_TYPE, "거래유형", "string", true),
          new ImportTargetField(CONTRACT_SIGNED_DATE, "체결일", "date", true),
          new ImportTargetField(CONTRACT_SALE_PRICE, "매매가", "number", false),
          new ImportTargetField(CONTRACT_DEPOSIT, "보증금", "number", false),
          new ImportTargetField(CONTRACT_MONTHLY_RENT, "월세", "number", false),
          new ImportTargetField(CONTRACT_BALANCE_DUE_DATE, "잔금 예정일", "date", false),
          new ImportTargetField(CONTRACT_LEASE_START, "임대 시작일", "date", false),
          new ImportTargetField(CONTRACT_LEASE_END, "임대 만기일", "date", false),
          new ImportTargetField(CONTRACT_ENDED, "종료 여부", "boolean", false),
          new ImportTargetField(CONTRACT_ENDED_DATE, "실제 종료일", "date", false),
          new ImportTargetField(CONTRACT_SELLER_NAME, "매도인·임대인", "string", true),
          new ImportTargetField(CONTRACT_SELLER_PHONE, "매도인·임대인 연락처", "string", false),
          new ImportTargetField(CONTRACT_SELLER_SOURCE_ID, "매도인·임대인 원본 고객 번호", "string", false),
          new ImportTargetField(CONTRACT_BUYER_NAME, "매수인·임차인", "string", true),
          new ImportTargetField(CONTRACT_BUYER_PHONE, "매수인·임차인 연락처", "string", false),
          new ImportTargetField(CONTRACT_BUYER_SOURCE_ID, "매수인·임차인 원본 고객 번호", "string", false),
          new ImportTargetField(CONTRACT_MEMO, "계약 메모", "string", false));

  private static final Set<String> SOURCE_IDS =
      Set.of(
          CUSTOMER_SOURCE_ID,
          PROPERTY_SOURCE_ID,
          CONTRACT_SOURCE_ID,
          CONTRACT_PROPERTY_SOURCE_ID,
          CONTRACT_SELLER_SOURCE_ID,
          CONTRACT_BUYER_SOURCE_ID);

  private static final Set<String> MONEY =
      Set.of(
          MAINTENANCE_FEE_AMOUNT,
          CUSTOMER_DEMAND_PRICE_MIN,
          CUSTOMER_DEMAND_PRICE_MAX,
          CUSTOMER_DEMAND_DEPOSIT_MIN,
          CUSTOMER_DEMAND_DEPOSIT_MAX,
          CUSTOMER_DEMAND_RENT_MIN,
          CUSTOMER_DEMAND_RENT_MAX,
          PROPERTY_SALE_PRICE,
          PROPERTY_DEPOSIT,
          PROPERTY_MONTHLY_RENT,
          CONTRACT_SALE_PRICE,
          CONTRACT_DEPOSIT,
          CONTRACT_MONTHLY_RENT);

  private static final Set<String> PHONES =
      Set.of(CUSTOMER_PHONE, CUSTOMER_SECONDARY_PHONE, CONTRACT_SELLER_PHONE, CONTRACT_BUYER_PHONE);

  private static final Set<String> NAMES =
      Set.of(
          CUSTOMER_NAME,
          PROPERTY_NAME,
          PROPERTY_MANAGER_NAME,
          CONTRACT_SELLER_NAME,
          CONTRACT_BUYER_NAME);

  private static final Set<String> PROPERTY_DEAL =
      Set.of(
          PROPERTY_BUILDING_NAME,
          PROPERTY_DEAL_TYPE,
          PROPERTY_SALE_PRICE,
          PROPERTY_DEPOSIT,
          PROPERTY_MONTHLY_RENT,
          PROPERTY_MANAGER_NAME);

  static final List<String> PROPERTY_OFFER =
      List.of(PROPERTY_DEAL_TYPE, PROPERTY_SALE_PRICE, PROPERTY_DEPOSIT, PROPERTY_MONTHLY_RENT);

  private ImportTargetFields() {}

  static boolean isConfirmable(ImportTargetType type, String field) {
    return type == ImportTargetType.CONTRACT && isConfirmable(field);
  }

  static boolean isConfirmable(String field) {
    return CONTRACT_ENDED.equals(field) || CONTRACT_ENDED_DATE.equals(field);
  }

  static boolean isCustomerDemand(String field) {
    return CUSTOMER_ROLE.equals(field) || CUSTOMER_DEMAND.contains(field);
  }

  static boolean isPropertyDeal(String field) {
    return PROPERTY_DEAL.contains(field);
  }

  static boolean isPropertyOffer(String field) {
    return field != null && PROPERTY_OFFER.contains(field);
  }

  public static boolean isSourceId(String field) {
    return field != null && SOURCE_IDS.contains(field);
  }

  public static boolean isMoney(String field) {
    return field != null && MONEY.contains(field);
  }

  public static boolean isPhone(String field) {
    return field != null && PHONES.contains(field);
  }

  public static boolean isName(String field) {
    return field != null && NAMES.contains(field);
  }

  public static List<ImportTargetField> forType(ImportTargetType type) {
    return switch (type) {
      case CUSTOMER -> CUSTOMER;
      case PROPERTY ->
          PropertyInputParser.accepts("buildingName") ? PROPERTY_WITH_BUILDING : PROPERTY;
      case CONTRACT -> CONTRACT;
    };
  }

  public static Optional<ImportTargetField> find(ImportTargetType type, String field) {
    return forType(type).stream().filter(item -> item.field().equals(field)).findFirst();
  }

  public static String sourceIdField(ImportTargetType type) {
    return switch (type) {
      case CUSTOMER -> CUSTOMER_SOURCE_ID;
      case PROPERTY -> PROPERTY_SOURCE_ID;
      case CONTRACT -> CONTRACT_SOURCE_ID;
    };
  }

  /** 원본 번호가 비어 있는 줄에 붙이는 번호다. 같은 이전 건의 같은 줄은 다시 처리해도 같은 번호가 나온다. */
  public static String autoSourceId(long batchId, int rowNumber) {
    return AUTO_SOURCE_ID_PREFIX + batchId + "-" + rowNumber;
  }

  public static List<String> excludeReasons() {
    return EXCLUDE_REASONS;
  }

  public static boolean isExtraInfo(String targetField) {
    return EXTRA_INFO.equals(targetField);
  }

  public static boolean isExcluded(String targetField) {
    return targetField != null && targetField.startsWith(EXCLUDED_PREFIX);
  }

  public static String excludedReason(String targetField) {
    return isExcluded(targetField) ? targetField.substring(EXCLUDED_PREFIX.length()) : null;
  }

  public static boolean isValidExcluded(String targetField) {
    return isExcluded(targetField) && EXCLUDE_REASONS.contains(excludedReason(targetField));
  }

  public static boolean isIdentityChecked(String field) {
    return isSourceId(field) || isMoney(field);
  }

  public static boolean isFreeTextField(String field) {
    return CUSTOMER_MEMO.equals(field)
        || PROPERTY_MEMO.equals(field)
        || PROPERTY_DESCRIPTION.equals(field)
        || MAINTENANCE_FEE_ITEMS.equals(field)
        || PROPERTY_ADDRESS_DETAIL.equals(field)
        || CONTRACT_MEMO.equals(field)
        || CONTRACT_PROPERTY_ADDRESS_DETAIL.equals(field);
  }

  public static boolean allowsMultipleColumns(String field) {
    return MULTI_COLUMN_FIELDS.contains(field);
  }

  public static String extraInfoField(ImportTargetType type) {
    return switch (type) {
      case CUSTOMER -> CUSTOMER_MEMO;
      case PROPERTY -> PROPERTY_MEMO;
      case CONTRACT -> CONTRACT_MEMO;
    };
  }

  public static String nameField(ImportTargetType type) {
    return switch (type) {
      case CUSTOMER -> CUSTOMER_NAME;
      case PROPERTY -> PROPERTY_NAME;
      case CONTRACT -> CONTRACT_BUYER_NAME;
    };
  }
}
