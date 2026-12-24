package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class ImportTargetFields {

  public static final String CUSTOMER_SOURCE_ID = "customerSourceId";
  public static final String CUSTOMER_NAME = "customerName";
  public static final String CUSTOMER_IS_CORPORATION = "customerIsCorporation";
  public static final String CUSTOMER_PHONE = "customerPhone";
  public static final String CUSTOMER_SECONDARY_PHONE = "customerSecondaryPhone";
  public static final String CUSTOMER_EMAIL = "customerEmail";
  public static final String CUSTOMER_MEMO = "customerMemo";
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

  public static final String AUTO_SOURCE_ID_PREFIX = "SAIRO-AUTO-";

  public static final String EXTRA_INFO = "EXTRA_INFO";
  public static final String COLUMN_CORRECTION_PREFIX = "extra:";
  public static final String EXCLUDED_PREFIX = "EXCLUDED:";
  public static final String EXTRA_INFO_HEADING = "[이전 자료 원본 열]";
  public static final String EXCLUDE_EMPTY = "EMPTY";
  public static final String EXCLUDE_DUPLICATE = "DUPLICATE";

  public static boolean isExportOnlyHeader(int index, java.util.List<String> sheetHeaders) {
    if (sheetHeaders == null
        || sheetHeaders.size() < 3
        || index < 0
        || index >= sheetHeaders.size()) {
      return false;
    }
    int size = sheetHeaders.size();
    return "원본 행 번호".equals(sheetHeaders.get(0).strip())
        && baseName(sheetHeaders.get(size - 2)).equals("실패 원인")
        && baseName(sheetHeaders.get(size - 1)).equals("고치는 방법")
        && (index == 0 || index >= size - 2);
  }

  private static String baseName(String header) {
    return header.strip().replaceFirst("\\s*\\(\\d+\\)$", "");
  }

  public static final String EXCLUDE_NOT_NEEDED = "NOT_NEEDED";
  public static final String EXCLUDE_SENSITIVE = "SENSITIVE";

  private static final List<String> EXCLUDE_REASONS =
      List.of(EXCLUDE_EMPTY, EXCLUDE_DUPLICATE, EXCLUDE_NOT_NEEDED, EXCLUDE_SENSITIVE);

  private static final Set<String> MULTI_COLUMN_FIELDS =
      Set.of(CUSTOMER_MEMO, PROPERTY_MEMO, PROPERTY_DESCRIPTION);

  private static final List<ImportTargetField> CUSTOMER =
      List.of(
          new ImportTargetField(CUSTOMER_SOURCE_ID, "원본 고객 ID", "string", false),
          new ImportTargetField(CUSTOMER_NAME, "고객명", "string", true),
          new ImportTargetField(CUSTOMER_IS_CORPORATION, "법인 여부", "boolean", false),
          new ImportTargetField(CUSTOMER_PHONE, "연락처", "string", false),
          new ImportTargetField(CUSTOMER_SECONDARY_PHONE, "보조 연락처", "string", false),
          new ImportTargetField(CUSTOMER_EMAIL, "이메일", "string", false),
          new ImportTargetField(CUSTOMER_MEMO, "고객 메모", "string", false));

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
          new ImportTargetField(PROPERTY_MEMO, "매물 메모", "string", false));

  private ImportTargetFields() {}

  public static List<ImportTargetField> forType(ImportTargetType type) {
    return switch (type) {
      case CUSTOMER -> CUSTOMER;
      case PROPERTY -> PROPERTY;
      case CONTRACT -> List.of();
    };
  }

  public static Optional<ImportTargetField> find(ImportTargetType type, String field) {
    return forType(type).stream().filter(item -> item.field().equals(field)).findFirst();
  }

  public static String sourceIdField(ImportTargetType type) {
    return switch (type) {
      case CUSTOMER -> CUSTOMER_SOURCE_ID;
      case PROPERTY -> PROPERTY_SOURCE_ID;
      case CONTRACT -> null;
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
    return CUSTOMER_SOURCE_ID.equals(field)
        || PROPERTY_SOURCE_ID.equals(field)
        || MAINTENANCE_FEE_AMOUNT.equals(field);
  }

  public static boolean isFreeTextField(String field) {
    return CUSTOMER_MEMO.equals(field)
        || PROPERTY_MEMO.equals(field)
        || PROPERTY_DESCRIPTION.equals(field)
        || MAINTENANCE_FEE_ITEMS.equals(field)
        || PROPERTY_ADDRESS_DETAIL.equals(field);
  }

  public static boolean allowsMultipleColumns(String field) {
    return MULTI_COLUMN_FIELDS.contains(field);
  }

  public static String extraInfoField(ImportTargetType type) {
    return switch (type) {
      case CUSTOMER -> CUSTOMER_MEMO;
      case PROPERTY -> PROPERTY_MEMO;
      case CONTRACT -> null;
    };
  }

  public static String nameField(ImportTargetType type) {
    return switch (type) {
      case CUSTOMER -> CUSTOMER_NAME;
      case PROPERTY -> PROPERTY_NAME;
      case CONTRACT -> null;
    };
  }
}
