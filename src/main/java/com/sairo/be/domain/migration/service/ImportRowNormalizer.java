package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.customer.service.SensitiveDataDetector;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.service.NormalizedRow.RowWarning;
import com.sairo.be.domain.migration.service.NormalizedRow.Severity;
import com.sairo.be.domain.migration.service.NormalizedRow.UnitConversion;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.PhoneNumbers;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportRowNormalizer {

  public static final String PYEONG_TO_SQM = "PYEONG_TO_SQM";
  public static final String MAN_WON_TO_WON = "MAN_WON_TO_WON";
  public static final String KOREAN_AMOUNT_TO_WON = "KOREAN_AMOUNT_TO_WON";

  private static final String LEADING_ZERO_MESSAGE =
      "앞자리 0이 빠진 휴대전화 번호로 보입니다. 원본과 대조해 전화번호가 맞으면 앞에 0이 있는 올바른 번호로 고쳐 주세요."
          + " 원본 파일에서 앞의 0만 사라진 것이라면 이전 전에는 전화번호 열을 텍스트 서식으로 바꿔 다시 올려도 되고,"
          + " 이전 뒤 실패한 줄이면 값을 고쳐 '실패한 줄 다시 처리'를 눌러 주세요."
          + " 전화번호가 아니면 열 선택을 확인해 주세요.";
  private static final String SENSITIVE_MESSAGE =
      "주민등록번호·카드번호 같은 민감 번호가 감지됐습니다. 이런 번호는 사이로에 올리지 마세요."
          + " 해당 칸의 숫자를 지워 주세요. 이 줄을 고치기 전에는 이전되지 않습니다."
          + " 이전 전이면 파일을 고쳐 다시 올리고, 이전 뒤 실패한 줄이면 '실패한 줄 다시 처리'를 눌러 주세요.";
  private static final String LEADING_ZERO_OR_SENSITIVE_MESSAGE =
      "앞자리 0이 빠진 휴대전화 번호로 보이지만 주민등록번호·카드번호 같은 민감 번호일 수도 있습니다."
          + " 원본과 대조해 전화번호가 맞으면 앞에 0이 있는 올바른 번호로 고치고,"
          + " 전화번호가 아니면 그 숫자를 지워 주세요. 이 줄은 고치기 전에는 이전되지 않습니다.";

  private static final BigDecimal SQM_PER_PYEONG = new BigDecimal("3.305785");
  private static final BigDecimal MAN_WON = BigDecimal.valueOf(10_000);
  private static final BigDecimal AREA_LIMIT = new BigDecimal("9999999999.99");
  private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
  private static final Pattern AREA =
      Pattern.compile("^(-?\\d+(?:\\.\\d+)?)(평|㎡|m2|m²|sqm|py)?$", Pattern.CASE_INSENSITIVE);
  private static final Pattern MONEY = Pattern.compile("^(-?\\d+(?:\\.\\d+)?)(만원|만|원)?$");
  private static final Pattern DATE_PARTS =
      Pattern.compile("^(\\d{4})\\s*[-./년]\\s*(\\d{1,2})\\s*[-./월]\\s*(\\d{1,2})\\s*일?$");
  private static final Pattern DATE_COMPACT = Pattern.compile("^(\\d{4})(\\d{2})(\\d{2})$");
  private static final Pattern PROPERTY_UNIT_SUFFIX =
      Pattern.compile(
          "^(.+[0-9](?:\\h*\\([^()]{1,80}\\))?)[,\\h]+([0-9０-９]{1,6})\\h*동\\h*([0-9０-９]{1,6})\\h*호(?:실)?$");

  private static final Map<String, Integer> MAX_LENGTH =
      Map.ofEntries(
          Map.entry(ImportTargetFields.CUSTOMER_SOURCE_ID, 200),
          Map.entry(ImportTargetFields.PROPERTY_SOURCE_ID, 200),
          Map.entry(ImportTargetFields.CUSTOMER_NAME, 100),
          Map.entry(ImportTargetFields.CUSTOMER_PHONE, 30),
          Map.entry(ImportTargetFields.CUSTOMER_SECONDARY_PHONE, 30),
          Map.entry(ImportTargetFields.CUSTOMER_EMAIL, 254),
          Map.entry(ImportTargetFields.CUSTOMER_MEMO, 10_000),
          Map.entry(ImportTargetFields.PROPERTY_NAME, 100),
          Map.entry(ImportTargetFields.PROPERTY_ADDRESS, 300),
          Map.entry(ImportTargetFields.PROPERTY_ADDRESS_DETAIL, 100),
          Map.entry(ImportTargetFields.MAINTENANCE_FEE_ITEMS, 500),
          Map.entry(ImportTargetFields.PROPERTY_DESCRIPTION, 10_000),
          Map.entry(ImportTargetFields.PROPERTY_MEMO, 10_000),
          Map.entry(ImportTargetFields.PROPERTY_BUILDING_NAME, 100),
          Map.entry(ImportTargetFields.PROPERTY_MANAGER_NAME, 100),
          Map.entry(ImportTargetFields.CONTRACT_SOURCE_ID, 200),
          Map.entry(ImportTargetFields.CONTRACT_PROPERTY_SOURCE_ID, 200),
          Map.entry(ImportTargetFields.CONTRACT_SELLER_SOURCE_ID, 200),
          Map.entry(ImportTargetFields.CONTRACT_BUYER_SOURCE_ID, 200),
          Map.entry(ImportTargetFields.CONTRACT_PROPERTY_ADDRESS, 300),
          Map.entry(ImportTargetFields.CONTRACT_PROPERTY_ADDRESS_DETAIL, 100),
          Map.entry(ImportTargetFields.CONTRACT_SELLER_NAME, 50),
          Map.entry(ImportTargetFields.CONTRACT_BUYER_NAME, 50),
          Map.entry(ImportTargetFields.CONTRACT_SELLER_PHONE, 30),
          Map.entry(ImportTargetFields.CONTRACT_BUYER_PHONE, 30),
          Map.entry(ImportTargetFields.CONTRACT_MEMO, 2_000));

  private static final Set<String> SENSITIVE_CHECKED =
      Set.of(
          ImportTargetFields.PROPERTY_NAME,
          ImportTargetFields.PROPERTY_ADDRESS,
          ImportTargetFields.PROPERTY_BUILDING_NAME,
          ImportTargetFields.PROPERTY_MANAGER_NAME,
          ImportTargetFields.CUSTOMER_NAME,
          ImportTargetFields.CUSTOMER_PHONE,
          ImportTargetFields.CUSTOMER_SECONDARY_PHONE,
          ImportTargetFields.CUSTOMER_EMAIL,
          ImportTargetFields.CUSTOMER_MEMO,
          ImportTargetFields.PROPERTY_MEMO,
          ImportTargetFields.PROPERTY_DESCRIPTION,
          ImportTargetFields.PROPERTY_ADDRESS_DETAIL,
          ImportTargetFields.MAINTENANCE_FEE_ITEMS,
          ImportTargetFields.CONTRACT_PROPERTY_ADDRESS,
          ImportTargetFields.CONTRACT_PROPERTY_ADDRESS_DETAIL,
          ImportTargetFields.CONTRACT_SELLER_NAME,
          ImportTargetFields.CONTRACT_BUYER_NAME,
          ImportTargetFields.CONTRACT_SELLER_PHONE,
          ImportTargetFields.CONTRACT_BUYER_PHONE,
          ImportTargetFields.CONTRACT_MEMO);

  private static final String ORIGINAL_SUFFIX = "(원본값)";

  private static final List<String> DEAL_WORDS = List.of("매매", "전세", "월세");

  private static final Set<String> TRUE_VALUES =
      Set.of("true", "t", "y", "yes", "1", "예", "네", "맞음", "o", "법인", "가능");
  private static final Map<String, String> ENDED_VALUES =
      Map.of(
          "종료", "y", "종료됨", "y", "만료", "y", "끝남", "y", "진행", "n", "진행중", "n", "계약중", "n", "유효",
          "n");
  private static final Set<String> FALSE_VALUES =
      Set.of("false", "f", "n", "no", "0", "아니오", "아니요", "x", "개인", "불가");

  public NormalizedRow normalize(
      ImportTargetType type, Map<String, String> rawByField, Map<String, String> columnByField) {
    return normalize(type, rawByField, columnByField, null);
  }

  public NormalizedRow normalize(
      ImportTargetType type,
      Map<String, String> rawByField,
      Map<String, String> columnByField,
      String autoSourceId) {
    return normalize(type, rawByField, columnByField, autoSourceId, List.of());
  }

  public NormalizedRow normalize(
      ImportTargetType type,
      Map<String, String> rawByField,
      Map<String, String> columnByField,
      String autoSourceId,
      List<ImportExtraValue> extras) {
    return normalize(type, rawByField, columnByField, autoSourceId, extras, null);
  }

  NormalizedRow normalize(
      ImportTargetType type,
      Map<String, String> rawByField,
      Map<String, String> columnByField,
      String autoSourceId,
      List<ImportExtraValue> extras,
      ImportSensitiveColumns.PreviewHeaders headers) {
    Map<String, Object> values = new LinkedHashMap<>();
    List<UnitConversion> conversions = new ArrayList<>();
    List<RowWarning> warnings = new ArrayList<>();
    List<ImportExtraValue> dropped = new ArrayList<>();
    String sourceIdField = ImportTargetFields.sourceIdField(type);
    for (ImportTargetField target : ImportTargetFields.forType(type)) {
      String field = target.field();
      if (!rawByField.containsKey(field)) {
        continue;
      }
      String raw = clean(rawByField.get(field));
      if (raw == null) {
        values.put(field, null);
        if (target.required()) {
          warnings.add(error("REQUIRED_VALUE_MISSING", field, "필수 값이 비어 있습니다."));
        }
        continue;
      }
      if (ImportTargetFields.isIdentityChecked(field)
          && ImportSensitiveColumns.looksLikeSecretFor(
              field, columnByField.get(field), raw, headers)) {
        warnings.add(error("SENSITIVE_DATA_DETECTED", field, SENSITIVE_MESSAGE));
        values.put(field, null);
        continue;
      }
      if (ImportTargetFields.isCustomerDemand(field)) {
        values.put(field, null);
        continue;
      }
      Object value =
          switch (target.type()) {
            case "number" ->
                number(field, raw, columnByField.get(field), conversions, warnings, dropped);
            case "date" -> date(field, raw, warnings, dropped, columnByField.get(field));
            case "boolean" -> bool(field, raw, warnings, dropped, columnByField.get(field));
            default -> text(field, raw, warnings, dropped, columnByField.get(field), headers);
          };
      values.put(field, value);
    }
    if (type == ImportTargetType.CUSTOMER
        && warnings.stream().noneMatch(ImportRowNormalizer::holdsDemandSecret)) {
      CustomerDemandReader.read(
          values,
          rawByField,
          columnByField,
          conversions,
          warnings,
          dropped,
          (field, raw, column, found, rounded) ->
              number(field, raw, column, conversions, found, rounded));
    }
    if (type == ImportTargetType.PROPERTY) {
      splitExplicitPropertyUnit(
          values,
          warnings,
          ImportTargetFields.PROPERTY_ADDRESS,
          ImportTargetFields.PROPERTY_ADDRESS_DETAIL);
      checkOffer(values, warnings);
      setAsideOffer(values, rawByField, columnByField, conversions, warnings, dropped);
    } else if (type == ImportTargetType.CONTRACT) {
      splitExplicitPropertyUnit(
          values,
          warnings,
          ImportTargetFields.CONTRACT_PROPERTY_ADDRESS,
          ImportTargetFields.CONTRACT_PROPERTY_ADDRESS_DETAIL);
      checkContract(values, warnings);
    }
    List<ImportExtraValue> preserved = new ArrayList<>(extras == null ? List.of() : extras);
    preserved.addAll(dropped);
    applyExtras(type, values, preserved, warnings);
    crossCheck(values, warnings);
    Object sourceId = sourceIdField == null ? null : values.get(sourceIdField);
    if (sourceId != null
        && sourceId.toString().startsWith(ImportTargetFields.AUTO_SOURCE_ID_PREFIX)) {
      warnings.add(
          error(
              "RESERVED_SOURCE_ID",
              sourceIdField,
              "'" + ImportTargetFields.AUTO_SOURCE_ID_PREFIX + "'로 시작하는 번호는 사용할 수 없습니다."));
    }
    if (sourceId == null && sourceIdField != null && autoSourceId != null) {
      return new NormalizedRow(values, conversions, warnings, autoSourceId, true);
    }
    return new NormalizedRow(
        values, conversions, warnings, sourceId == null ? null : sourceId.toString());
  }

  private static boolean holdsDemandSecret(RowWarning warning) {
    return "SENSITIVE_DATA_DETECTED".equals(warning.code())
        && ImportTargetFields.isCustomerDemand(warning.field());
  }

  private void applyExtras(
      ImportTargetType type,
      Map<String, Object> values,
      List<ImportExtraValue> extras,
      List<RowWarning> warnings) {
    String memoField = ImportTargetFields.extraInfoField(type);
    if (extras == null || extras.isEmpty() || memoField == null) {
      return;
    }
    boolean blocked = false;
    StringBuilder block = new StringBuilder(ImportTargetFields.EXTRA_INFO_HEADING);
    for (ImportExtraValue extra : extras) {
      String original = extra.value().replace("\r\n", "\n").replace('\r', '\n');
      String value = ImportSensitiveColumns.groupAmount(extra.column(), original);
      if (ImportSensitiveColumns.isSensitiveHeader(extra.column())
          || ImportSensitiveColumns.accountColumnHoldsNumber(extra.column(), original)
          || ImportSensitiveColumns.statusHoldsValue(extra.column(), original)
          || ImportSensitiveColumns.looksLikeIdentityNumber(original)) {
        warnings.add(
            error(
                "EXTRA_INFO_SENSITIVE",
                memoField,
                "'" + extra.column() + "' 열은 주민등록번호·카드·계좌·비밀번호처럼 저장할 수 없는 정보로 보여 보존하지 않습니다."));
        blocked = true;
        continue;
      }
      boolean sensitive =
          extra.origin() == ImportExtraValue.Origin.ORIGINAL_NUMBER
              ? ImportSensitiveColumns.looksLikeIdentityNumber(value)
              : ImportSensitiveColumns.holdsCardNumber(original)
                  || ImportSensitiveColumns.looksSensitiveText(extra.column(), value);
      if (sensitive) {
        warnings.add(
            error(
                "EXTRA_INFO_SENSITIVE",
                memoField,
                "'"
                    + extra.column()
                    + "' 열에서 주민등록번호·카드번호·계좌번호 같은 민감 번호가 감지됐습니다."
                    + " 원본 파일의 해당 칸을 지워 다시 올리거나, 이 열을 '제외'로 바꿔 주세요."));
        blocked = true;
        continue;
      }
      if (InputRules.containsHtml(value)) {
        warnings.add(
            error(
                "EXTRA_INFO_HTML",
                memoField,
                "'" + extra.column() + "' 열에 HTML 태그 문자가 있어 보존할 수 없습니다."));
        blocked = true;
        continue;
      }
      block.append('\n').append(extra.column()).append(": ").append(value.replace("\n", "\n  "));
    }
    if (blocked) {
      return;
    }
    Object base = values.get(memoField);
    if (base != null && !(base instanceof String)) {
      return;
    }
    boolean baseFailed =
        warnings.stream()
            .anyMatch(w -> memoField.equals(w.field()) && w.severity() == Severity.ERROR);
    if (baseFailed) {
      return;
    }
    String combined =
        base == null || ((String) base).isBlank() ? block.toString() : base + "\n\n" + block;
    int max = MAX_LENGTH.getOrDefault(memoField, 10_000);
    if (InputRules.length(combined) > max) {
      warnings.add(
          error(
              "EXTRA_INFO_TOO_LONG",
              memoField,
              "표준 항목에 연결되지 않은 열을 메모에 합치면 "
                  + max
                  + "자를 넘습니다(현재 "
                  + InputRules.length(combined)
                  + "자). 값이 긴 열을 줄이거나 필요 없는 열을 제외해 주세요. 글자를 자르지 않습니다."));
      return;
    }
    values.put(memoField, combined);
  }

  private static void splitExplicitPropertyUnit(
      Map<String, Object> values,
      List<RowWarning> warnings,
      String addressField,
      String detailField) {
    if (values.get(detailField) != null || !(values.get(addressField) instanceof String address)) {
      return;
    }
    Matcher matcher = PROPERTY_UNIT_SUFFIX.matcher(address);
    if (matcher.matches()) {
      String unit =
          Normalizer.normalize(matcher.group(2), Normalizer.Form.NFKC)
              + "동 "
              + Normalizer.normalize(matcher.group(3), Normalizer.Form.NFKC)
              + "호";
      values.put(addressField, matcher.group(1));
      values.put(detailField, unit);
      warnings.add(warning("ADDRESS_UNIT_SEPARATED", detailField, "주소에 적힌 동·호를 상세 주소로 옮겼습니다."));
    }
  }

  private Object text(
      String field,
      String original,
      List<RowWarning> warnings,
      List<ImportExtraValue> dropped,
      String column,
      ImportSensitiveColumns.PreviewHeaders headers) {
    if (ImportTargetFields.OCCUPANCY_STATUS.equals(field)) {
      return occupancy(original, warnings, dropped, column);
    }
    if (ImportTargetFields.CONTRACT_DEAL_TYPE.equals(field)) {
      return dealType(field, original, warnings);
    }
    if (ImportTargetFields.PROPERTY_DEAL_TYPE.equals(field)) {
      return offerDealType(original, warnings);
    }
    int max = MAX_LENGTH.getOrDefault(field, 500);
    String withoutExtension =
        ImportTargetFields.isPhone(field)
            ? PhoneNumbers.numberBeforeExtension(original).orElse(null)
            : null;
    String raw = withoutExtension == null ? original : withoutExtension;
    if (InputRules.containsHtml(raw)) {
      warnings.add(error("HTML_NOT_ALLOWED", field, "HTML은 입력할 수 없습니다."));
      return raw;
    }
    if (InputRules.length(raw) > max) {
      warnings.add(error("VALUE_TOO_LONG", field, max + "자 이하여야 합니다."));
      return raw;
    }
    if (ImportTargetFields.isPhone(field)) {
      if (PhoneNumbers.missingMobileLeadingZero(raw)) {
        boolean mayBeSensitive =
            SensitiveDataDetector.detect(raw) || raw.replaceAll("\\D", "").length() >= 10;
        warnings.add(
            error(
                "PHONE_LEADING_ZERO_MISSING",
                field,
                mayBeSensitive ? LEADING_ZERO_OR_SENSITIVE_MESSAGE : LEADING_ZERO_MESSAGE));
        return raw;
      }
    }
    String ownColumn = ImportSensitiveColumns.isMergedColumn(column) ? null : column;
    String grouped =
        ownColumn == null || !SENSITIVE_CHECKED.contains(field)
            ? raw
            : ImportSensitiveColumns.groupAmount(ownColumn, raw, headers);
    if (SENSITIVE_CHECKED.contains(field)
        && (ImportSensitiveColumns.cellHoldsSecret(
                ownColumn != null ? ownColumn : field, grouped, raw)
            || ImportSensitiveColumns.headerHoldsCode(ownColumn, raw, headers)
            || ImportSensitiveColumns.statusHoldsValue(ownColumn, raw, headers))) {
      warnings.add(error("SENSITIVE_DATA_DETECTED", field, SENSITIVE_MESSAGE));
      return raw;
    }
    if (withoutExtension != null) {
      warnings.add(
          warning(
              "PHONE_EXTENSION_SEPARATED",
              field,
              "내선 번호는 전화번호에 붙이지 않고 원본 값을 메모에 보존합니다. 번호가 맞는지 확인해 주세요."));
      dropped.add(ImportExtraValue.originalNumber(label(column, "전화번호"), original));
    }
    if (ImportTargetFields.isPhone(field)) {
      return PhoneNumbers.normalize(raw)
          .orElseGet(
              () -> {
                if (!PhoneNumbers.isContactNumber(raw)) {
                  warnings.add(error("INVALID_PHONE_FORMAT", field, "전화번호 형식이 올바르지 않습니다."));
                } else if (PhoneNumbers.suspectsLandlineLeadingZero(raw)) {
                  warnings.add(
                      warning(
                          "PHONE_LEADING_ZERO_SUSPECTED",
                          field,
                          "지역번호 앞의 0이 빠졌을 수 있어 그대로 두었습니다. 원본 번호를 확인해 주세요."));
                }
                return raw;
              });
    }
    if (ImportTargetFields.CUSTOMER_EMAIL.equals(field) && !EMAIL.matcher(raw).matches()) {
      warnings.add(error("INVALID_EMAIL_FORMAT", field, "이메일 형식이 올바르지 않습니다."));
    }
    return SENSITIVE_CHECKED.contains(field) ? grouped : raw;
  }

  private Object offerDealType(String raw, List<RowWarning> warnings) {
    String text = raw.replaceAll("\\s+", "");
    long kinds = DEAL_WORDS.stream().filter(text::contains).count();
    if (kinds > 1 || text.contains("전월세")) {
      warnings.add(
          error(
              "MULTIPLE_DEAL_TYPES",
              ImportTargetFields.PROPERTY_DEAL_TYPE,
              "한 줄에 거래유형이 둘 이상 있습니다. 거래유형 하나만 적어 주세요."));
      return null;
    }
    return dealType(ImportTargetFields.PROPERTY_DEAL_TYPE, raw, warnings);
  }

  private Object dealType(String field, String raw, List<RowWarning> warnings) {
    return switch (raw.replaceAll("\\s+", "").toLowerCase(Locale.ROOT)) {
      case "매매", "sale" -> "SALE";
      case "전세", "jeonse" -> "JEONSE";
      case "월세", "반전세", "monthly" -> "MONTHLY";
      default -> {
        warnings.add(error("INVALID_DEAL_TYPE", field, "매매, 전세, 월세 중 하나로 읽을 수 없습니다."));
        yield null;
      }
    };
  }

  private static boolean hasError(List<RowWarning> warnings, String field) {
    return warnings.stream()
        .anyMatch(w -> field.equals(w.field()) && w.severity() == Severity.ERROR);
  }

  private static void checkOffer(Map<String, Object> values, List<RowWarning> warnings) {
    Object dealType = values.get(ImportTargetFields.PROPERTY_DEAL_TYPE);
    if (dealType == null && hasError(warnings, ImportTargetFields.PROPERTY_DEAL_TYPE)) {
      return;
    }
    Set<String> required =
        switch (String.valueOf(dealType)) {
          case "SALE" -> Set.of(ImportTargetFields.PROPERTY_SALE_PRICE);
          case "JEONSE" -> Set.of(ImportTargetFields.PROPERTY_DEPOSIT);
          case "MONTHLY" ->
              Set.of(ImportTargetFields.PROPERTY_DEPOSIT, ImportTargetFields.PROPERTY_MONTHLY_RENT);
          default -> Set.of();
        };
    boolean priced = false;
    for (String field :
        List.of(
            ImportTargetFields.PROPERTY_SALE_PRICE,
            ImportTargetFields.PROPERTY_DEPOSIT,
            ImportTargetFields.PROPERTY_MONTHLY_RENT)) {
      Object value = values.get(field);
      if (required.contains(field)) {
        if (value == null && !hasError(warnings, field)) {
          warnings.add(error("REQUIRED_VALUE_MISSING", field, "이 거래유형에 필요한 값이 비어 있습니다."));
        }
      } else if (value instanceof Number amount) {
        if (amount.longValue() == 0) {
          values.put(field, null);
        } else if (dealType != null) {
          warnings.add(error("DEAL_VALUE_MISMATCH", field, "이 거래유형에는 쓰지 않는 금액입니다."));
        } else {
          priced = true;
        }
      }
    }
    if (priced) {
      warnings.add(
          error(
              "REQUIRED_VALUE_MISSING",
              ImportTargetFields.PROPERTY_DEAL_TYPE,
              "금액을 저장하려면 거래유형이 필요합니다."));
    }
  }

  private static void setAsideOffer(
      Map<String, Object> values,
      Map<String, String> rawByField,
      Map<String, String> columnByField,
      List<UnitConversion> conversions,
      List<RowWarning> warnings,
      List<ImportExtraValue> dropped) {
    List<RowWarning> failed =
        warnings.stream()
            .filter(w -> w.severity() == Severity.ERROR)
            .filter(w -> ImportTargetFields.isPropertyOffer(w.field()))
            .toList();
    if (failed.isEmpty()
        || failed.stream().anyMatch(w -> "SENSITIVE_DATA_DETECTED".equals(w.code()))) {
      return;
    }
    warnings.replaceAll(
        w ->
            failed.contains(w)
                ? warning(w.code(), w.field(), w.message() + " 거래 조건을 비우고 원본 값은 메모에 남깁니다.")
                : w);
    conversions.removeIf(conversion -> ImportTargetFields.isPropertyOffer(conversion.field()));
    for (String field : ImportTargetFields.PROPERTY_OFFER) {
      if (!rawByField.containsKey(field)) {
        continue;
      }
      values.put(field, null);
      String label = label(columnByField.get(field), field);
      dropped.removeIf(extra -> label.equals(extra.column()));
      String raw = clean(rawByField.get(field));
      if (raw != null) {
        dropped.add(
            ImportTargetFields.isMoney(field)
                ? ImportExtraValue.originalNumber(label, raw)
                : ImportExtraValue.original(label, raw));
      }
    }
  }

  static NormalizedRow withoutManager(NormalizedRow row, String name, String code, String message) {
    String memo =
        row.values().get(ImportTargetFields.PROPERTY_MEMO) instanceof String text ? text : "";
    String line = "\n담당자" + ORIGINAL_SUFFIX + ": " + name.replace("\n", "\n  ");
    boolean listed = ("\n" + memo).contains("\n" + ImportTargetFields.EXTRA_INFO_HEADING + "\n");
    String combined =
        memo.isBlank()
            ? ImportTargetFields.EXTRA_INFO_HEADING + line
            : listed ? memo + line : memo + "\n\n" + ImportTargetFields.EXTRA_INFO_HEADING + line;
    int max = MAX_LENGTH.get(ImportTargetFields.PROPERTY_MEMO);
    if (InputRules.length(combined) > max) {
      return row.withIssue(
          error(
              "EXTRA_INFO_TOO_LONG",
              ImportTargetFields.PROPERTY_MEMO,
              "찾지 못한 담당자 이름을 메모에 합치면 " + max + "자를 넘습니다. 메모를 줄여 주세요. 글자를 자르지 않습니다."));
    }
    Map<String, Object> values = new LinkedHashMap<>(row.values());
    values.put(ImportTargetFields.PROPERTY_MEMO, combined);
    return row.withUnresolvedManager(
        values,
        warning(
            code, ImportTargetFields.PROPERTY_MANAGER_NAME, message + " 담당자를 비우고 이름은 메모에 남깁니다."));
  }

  private static void checkContract(Map<String, Object> values, List<RowWarning> warnings) {
    Object dealType = values.get(ImportTargetFields.CONTRACT_DEAL_TYPE);
    if (dealType == null) {
      return;
    }
    boolean sale = dealType.equals("SALE");
    List<String> money =
        List.of(
            ImportTargetFields.CONTRACT_SALE_PRICE,
            ImportTargetFields.CONTRACT_DEPOSIT,
            ImportTargetFields.CONTRACT_MONTHLY_RENT);
    Set<String> required =
        switch (dealType.toString()) {
          case "SALE" -> Set.of(ImportTargetFields.CONTRACT_SALE_PRICE);
          case "JEONSE" ->
              Set.of(
                  ImportTargetFields.CONTRACT_DEPOSIT,
                  ImportTargetFields.CONTRACT_LEASE_START,
                  ImportTargetFields.CONTRACT_LEASE_END);
          default ->
              Set.of(
                  ImportTargetFields.CONTRACT_DEPOSIT,
                  ImportTargetFields.CONTRACT_MONTHLY_RENT,
                  ImportTargetFields.CONTRACT_LEASE_START,
                  ImportTargetFields.CONTRACT_LEASE_END);
        };
    for (String field : required.stream().sorted().toList()) {
      if (values.get(field) == null
          && warnings.stream()
              .noneMatch(w -> field.equals(w.field()) && w.severity() == Severity.ERROR)) {
        warnings.add(error("REQUIRED_VALUE_MISSING", field, "이 거래유형에 필요한 값이 비어 있습니다."));
      }
    }
    for (String field : money) {
      if (required.contains(field) || !(values.get(field) instanceof Number amount)) {
        continue;
      }
      if (amount.longValue() == 0) {
        values.put(field, null);
      } else {
        warnings.add(error("CONTRACT_VALUE_MISMATCH", field, "이 거래유형에는 쓰지 않는 금액입니다."));
      }
    }
    if (sale) {
      for (String field :
          List.of(ImportTargetFields.CONTRACT_LEASE_START, ImportTargetFields.CONTRACT_LEASE_END)) {
        if (values.get(field) != null) {
          warnings.add(error("CONTRACT_VALUE_MISMATCH", field, "매매 계약에는 임대 기간을 쓰지 않습니다."));
        }
      }
    } else if (values.get(ImportTargetFields.CONTRACT_LEASE_START) instanceof LocalDate start
        && values.get(ImportTargetFields.CONTRACT_LEASE_END) instanceof LocalDate end
        && end.isBefore(start)) {
      warnings.add(
          error(
              "LEASE_PERIOD_REVERSED",
              ImportTargetFields.CONTRACT_LEASE_END,
              "임대 만기일이 시작일보다 이릅니다."));
    }
  }

  private Object occupancy(
      String raw, List<RowWarning> warnings, List<ImportExtraValue> dropped, String column) {
    String key = raw.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    return switch (key) {
      case "vacant", "공실", "비어있음" -> "VACANT";
      case "owner_occupied", "자가", "자가거주", "소유자거주", "본인거주" -> "OWNER_OCCUPIED";
      case "tenant_occupied", "임차", "임차인", "세입자", "임차인거주", "세입자거주" -> "TENANT_OCCUPIED";
      case "unknown", "미상", "모름" -> "UNKNOWN";
      default -> {
        warnings.add(
            warning(
                "UNKNOWN_OCCUPANCY_VALUE",
                ImportTargetFields.OCCUPANCY_STATUS,
                "알 수 없는 점유상태 값이라 미상으로 처리하고 원본 값을 메모에 보존합니다."));
        dropped.add(ImportExtraValue.original(label(column, "점유상태"), raw));
        yield "UNKNOWN";
      }
    };
  }

  private Object bool(
      String field,
      String raw,
      List<RowWarning> warnings,
      List<ImportExtraValue> dropped,
      String column) {
    String key = raw.strip().toLowerCase(Locale.ROOT);
    if (ImportTargetFields.CONTRACT_ENDED.equals(field)) {
      key = ENDED_VALUES.getOrDefault(key.replaceAll("\\s+", ""), key);
    }
    if (TRUE_VALUES.contains(key)) {
      return Boolean.TRUE;
    }
    if (FALSE_VALUES.contains(key)) {
      return Boolean.FALSE;
    }
    warnings.add(warning("INVALID_BOOLEAN", field, "참·거짓으로 해석할 수 없어 비워 두고 원본 값을 메모에 보존합니다."));
    dropped.add(ImportExtraValue.original(label(column, field), raw));
    return null;
  }

  private Object date(
      String field,
      String raw,
      List<RowWarning> warnings,
      List<ImportExtraValue> dropped,
      String column) {
    String value = raw.strip();
    Matcher parts = DATE_PARTS.matcher(value);
    Matcher compact = DATE_COMPACT.matcher(value);
    try {
      if (parts.matches()) {
        return LocalDate.of(
            Integer.parseInt(parts.group(1)),
            Integer.parseInt(parts.group(2)),
            Integer.parseInt(parts.group(3)));
      }
      if (compact.matches()) {
        return LocalDate.of(
            Integer.parseInt(compact.group(1)),
            Integer.parseInt(compact.group(2)),
            Integer.parseInt(compact.group(3)));
      }
    } catch (DateTimeException e) {
      warnings.add(error("INVALID_DATE", field, "존재하지 않는 날짜입니다."));
      return null;
    }
    if (value.length() >= 10 && value.charAt(4) == '-' && value.charAt(7) == '-') {
      try {
        LocalDate parsed = LocalDate.parse(value.substring(0, 10));
        if (value.length() > 10) {
          dropped.add(ImportExtraValue.original(label(column, field), value));
        }
        return parsed;
      } catch (DateTimeException e) {
        warnings.add(error("INVALID_DATE", field, "존재하지 않는 날짜입니다."));
        return null;
      }
    }
    warnings.add(error("INVALID_DATE", field, "날짜 형식을 해석할 수 없습니다."));
    return null;
  }

  private static final Pattern DIGIT_GAP = Pattern.compile("\\d\\s+\\d");
  private static final Pattern GROUPED_NUMBER = Pattern.compile("-?\\d{1,3}(,\\d{3})+(\\.\\d+)?");
  private static final Pattern PYEONG_HEADER =
      Pattern.compile("(^|[^a-z])py([^a-z]|$)", Pattern.CASE_INSENSITIVE);

  private static final int MAX_NUMBER_TEXT = 64;
  private static final List<String> NUMBER_UNITS =
      List.of("만원", "평", "㎡", "m2", "m²", "sqm", "py", "만", "원");

  private static boolean validCommas(String raw) {
    if (raw.indexOf(',') < 0) {
      return true;
    }
    if (raw.length() > MAX_NUMBER_TEXT) {
      return false;
    }
    String squeezed = raw.replaceAll("\\s+", "");
    String digits = squeezed;
    String lower = squeezed.toLowerCase(Locale.ROOT);
    for (String unit : NUMBER_UNITS) {
      if (lower.endsWith(unit)) {
        digits = squeezed.substring(0, squeezed.length() - unit.length());
        break;
      }
    }
    return GROUPED_NUMBER.matcher(digits).matches();
  }

  private static final BigDecimal MAX_MONEY = new BigDecimal("10000000000000");

  private Object number(
      String field,
      String raw,
      String column,
      List<UnitConversion> conversions,
      List<RowWarning> warnings,
      List<ImportExtraValue> dropped) {
    boolean money = ImportTargetFields.isMoney(field);
    String trimmed = raw.strip();
    boolean malformed = DIGIT_GAP.matcher(trimmed).find() || !validCommas(trimmed);
    String compact = trimmed.replace(",", "").replaceAll("\\s+", "");
    Matcher matcher = (money ? MONEY : AREA).matcher(compact);
    if (malformed || !matcher.matches()) {
      BigDecimal korean = money ? ImportAmounts.readKorean(trimmed).orElse(null) : null;
      if (korean != null) {
        if (korean.signum() != 0 && ImportAmounts.headerMultiplied(column)) {
          warnings.add(amountUnitUnclear(field));
          return null;
        }
        if (korean.compareTo(MAX_MONEY) > 0) {
          warnings.add(error("OUT_OF_RANGE", field, "금액이 너무 큽니다."));
          return null;
        }
        long won = korean.longValueExact();
        conversions.add(new UnitConversion(field, raw, won, KOREAN_AMOUNT_TO_WON));
        return won;
      }
      warnings.add(error("INVALID_NUMBER", field, "숫자로 해석할 수 없습니다."));
      return null;
    }
    BigDecimal number = new BigDecimal(matcher.group(1));
    String unit = matcher.group(2) == null ? "" : matcher.group(2).toLowerCase(Locale.ROOT);
    String hint = column == null ? "" : column;
    if (money) {
      if (number.signum() != 0
          && (ImportAmounts.headerMultiplied(column)
              || (unit.isEmpty() && ImportAmounts.headerUnitUnclear(column)))) {
        warnings.add(amountUnitUnclear(field));
        return null;
      }
      boolean manWon = unit.startsWith("만") || (unit.isEmpty() && hint.contains("만원"));
      if (manWon) {
        BigDecimal exact = number.multiply(MAN_WON);
        if (belowWon(field, exact, warnings)) {
          return null;
        }
        if (exact.stripTrailingZeros().scale() > 0) {
          dropped.add(ImportExtraValue.originalNumber(label(column, field), raw));
        }
        BigDecimal converted = exact.setScale(0, RoundingMode.HALF_UP);
        if (converted.abs().compareTo(MAX_MONEY) > 0) {
          warnings.add(error("OUT_OF_RANGE", field, "금액이 너무 큽니다."));
          return null;
        }
        conversions.add(new UnitConversion(field, raw, converted.longValueExact(), MAN_WON_TO_WON));
        number = converted;
      }
      if (number.signum() < 0) {
        warnings.add(error("OUT_OF_RANGE", field, "0 이상이어야 합니다."));
        return null;
      }
      if (number.compareTo(MAX_MONEY) > 0) {
        warnings.add(error("OUT_OF_RANGE", field, "금액이 너무 큽니다."));
        return null;
      }
      if (belowWon(field, number, warnings)) {
        return null;
      }
      if (number.stripTrailingZeros().scale() > 0 && !manWon) {
        dropped.add(ImportExtraValue.originalNumber(label(column, field), raw));
      }
      return number.setScale(0, RoundingMode.HALF_UP).longValue();
    }
    boolean pyeong =
        unit.equals("평")
            || unit.equals("py")
            || (unit.isEmpty() && (hint.contains("평") || PYEONG_HEADER.matcher(hint).find()));
    BigDecimal area = number;
    if (pyeong) {
      area = number.multiply(SQM_PER_PYEONG).setScale(2, RoundingMode.HALF_UP);
      conversions.add(new UnitConversion(field, raw, area, PYEONG_TO_SQM));
      int digits = Math.max(number.stripTrailingZeros().scale(), 0);
      BigDecimal restored = area.divide(SQM_PER_PYEONG, digits, RoundingMode.HALF_UP);
      if (restored.compareTo(number.setScale(digits, RoundingMode.HALF_UP)) != 0) {
        dropped.add(ImportExtraValue.originalNumber(label(column, field), raw));
      }
    } else if (number.stripTrailingZeros().scale() > 2) {
      area = number.setScale(2, RoundingMode.HALF_UP);
      warnings.add(warning("AREA_ROUNDED", field, "소수 둘째 자리까지만 저장하고 원본 값을 메모에 보존합니다."));
      dropped.add(ImportExtraValue.originalNumber(label(column, field), raw));
    }
    if (area.signum() <= 0 || area.compareTo(AREA_LIMIT) > 0) {
      warnings.add(error("OUT_OF_RANGE", field, "허용 범위를 벗어난 면적입니다."));
      return null;
    }
    return area.stripTrailingZeros().scale() < 0 ? area.setScale(0) : area;
  }

  private static RowWarning amountUnitUnclear(String field) {
    return error("AMOUNT_UNIT_UNCLEAR", field, "열 이름의 금액 단위를 원이나 만원으로 읽을 수 없어 저장하지 않았습니다.");
  }

  private static boolean belowWon(String field, BigDecimal amount, List<RowWarning> warnings) {
    if (ImportTargetFields.MAINTENANCE_FEE_AMOUNT.equals(field)
        || amount.stripTrailingZeros().scale() <= 0) {
      return false;
    }
    warnings.add(error("AMOUNT_NOT_WHOLE_WON", field, "원 단위로 떨어지지 않는 금액이라 저장하지 않았습니다."));
    return true;
  }

  private void crossCheck(Map<String, Object> values, List<RowWarning> warnings) {
    if (Boolean.TRUE.equals(values.get(ImportTargetFields.MOVE_IN_NEGOTIABLE))
        && values.get(ImportTargetFields.MOVE_IN_DATE) != null) {
      warnings.add(
          error(
              "MOVE_IN_CONFLICT",
              ImportTargetFields.MOVE_IN_DATE,
              "입주일 협의이면 입주 가능일을 함께 쓸 수 없습니다."));
    }
  }

  private static String label(String column, String fallback) {
    return (column == null ? fallback : column) + ORIGINAL_SUFFIX;
  }

  private static String clean(String value) {
    if (value == null) {
      return null;
    }
    String stripped = value.strip();
    return stripped.isEmpty() ? null : stripped;
  }

  private static RowWarning error(String code, String field, String message) {
    return new RowWarning(code, field, message, Severity.ERROR);
  }

  private static RowWarning warning(String code, String field, String message) {
    return new RowWarning(code, field, message, Severity.WARNING);
  }
}
