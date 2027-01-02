package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.service.NormalizedRow.RowWarning;
import com.sairo.be.domain.migration.service.NormalizedRow.Severity;
import com.sairo.be.domain.migration.service.NormalizedRow.UnitConversion;
import com.sairo.be.global.support.InputRules;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

final class CustomerDemandReader {

  interface NumberReader {
    Object read(
        String field,
        String raw,
        String column,
        List<RowWarning> warnings,
        List<ImportExtraValue> dropped);
  }

  private record Pair(String min, String max, String minKey, String maxKey, Set<String> deals) {}

  private static final String SALE = "SALE";
  private static final String JEONSE = "JEONSE";
  private static final String MONTHLY = "MONTHLY";
  private static final int REGION_MAX = 20;
  private static final int REGION_LENGTH = 100;
  private static final BigDecimal SMALLEST_WON = new BigDecimal("100000");

  private static final List<Pair> MONEY =
      List.of(
          new Pair(
              ImportTargetFields.CUSTOMER_DEMAND_PRICE_MIN,
              ImportTargetFields.CUSTOMER_DEMAND_PRICE_MAX,
              "priceMin",
              "priceMax",
              Set.of(SALE)),
          new Pair(
              ImportTargetFields.CUSTOMER_DEMAND_DEPOSIT_MIN,
              ImportTargetFields.CUSTOMER_DEMAND_DEPOSIT_MAX,
              "depositMin",
              "depositMax",
              Set.of(JEONSE, MONTHLY)),
          new Pair(
              ImportTargetFields.CUSTOMER_DEMAND_RENT_MIN,
              ImportTargetFields.CUSTOMER_DEMAND_RENT_MAX,
              "rentMin",
              "rentMax",
              Set.of(MONTHLY)));
  private static final Pair AREA =
      new Pair(
          ImportTargetFields.CUSTOMER_DEMAND_AREA_MIN,
          ImportTargetFields.CUSTOMER_DEMAND_AREA_MAX,
          "areaMin",
          "areaMax",
          Set.of(SALE, JEONSE, MONTHLY));

  private static final Pattern SEPARATOR = Pattern.compile("[,/·+&\\s]+");
  private static final Pattern REGION_SEPARATOR = Pattern.compile("[,/·;\\n]+");
  private static final Pattern NOT_A_REGION =
      Pattern.compile(".*\\d{6}.*|무관|상관\\s*없음|없음|미정|협의|전체", Pattern.DOTALL);
  private static final Pattern ROLE_SUFFIX = Pattern.compile("(희망)?(고객|손님|인|자)?$");
  private static final Pattern RANGE = Pattern.compile("\\s*[~∼～〜–—]\\s*|(?<=\\S)\\s*-\\s*(?=\\S)");
  private static final Pattern LIMIT = Pattern.compile("(최대|최소)?\\s*(.+?)\\s*(이하|까지|이내|이상|부터)?");
  private static final Pattern BARE = Pattern.compile("[\\d,.]+");
  private static final Pattern WITH_UNIT = Pattern.compile("[\\d,.]+\\s*(억원?|만원?|원|평|㎡|m2|m²)");
  private static final Pattern MONEY_HEADER = Pattern.compile("[원만]|krw", Pattern.CASE_INSENSITIVE);

  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private final Map<String, Object> values;
  private final Map<String, String> raw;
  private final Map<String, String> columns;
  private final List<UnitConversion> conversions;
  private final List<RowWarning> warnings;
  private final List<ImportExtraValue> dropped;
  private final NumberReader numbers;

  private CustomerDemandReader(
      Map<String, Object> values,
      Map<String, String> raw,
      Map<String, String> columns,
      List<UnitConversion> conversions,
      List<RowWarning> warnings,
      List<ImportExtraValue> dropped,
      NumberReader numbers) {
    this.values = values;
    this.raw = raw;
    this.columns = columns;
    this.conversions = conversions;
    this.warnings = warnings;
    this.dropped = dropped;
    this.numbers = numbers;
  }

  static void read(
      Map<String, Object> values,
      Map<String, String> raw,
      Map<String, String> columns,
      List<UnitConversion> conversions,
      List<RowWarning> warnings,
      List<ImportExtraValue> dropped,
      NumberReader numbers) {
    new CustomerDemandReader(values, raw, columns, conversions, warnings, dropped, numbers).read();
  }

  static List<ObjectNode> bodies(Map<String, Object> values) {
    if (!(values.get(ImportTargetFields.CUSTOMER_DEMAND_DEAL_TYPE) instanceof String deals)) {
      return List.of();
    }
    List<ObjectNode> bodies = new ArrayList<>();
    for (String deal : deals.split(",")) {
      ObjectNode body = MAPPER.createObjectNode();
      body.put("dealType", deal);
      for (Pair pair : MONEY) {
        if (pair.deals().contains(deal)) {
          putAmount(body, pair.minKey(), values.get(pair.min()));
          putAmount(body, pair.maxKey(), values.get(pair.max()));
        }
      }
      putArea(body, AREA.minKey(), values.get(AREA.min()));
      putArea(body, AREA.maxKey(), values.get(AREA.max()));
      if (values.get(ImportTargetFields.CUSTOMER_DEMAND_REGION) instanceof String regions) {
        ArrayNode names = body.putArray("regions");
        Arrays.stream(regions.split(", ")).forEach(names::add);
      }
      bodies.add(body);
    }
    return bodies;
  }

  private static void putAmount(ObjectNode body, String key, Object value) {
    if (value instanceof Long amount) {
      body.put(key, amount);
    }
  }

  private static void putArea(ObjectNode body, String key, Object value) {
    if (value instanceof BigDecimal area) {
      body.put(key, area);
    }
  }

  private void read() {
    Set<String> roles = roles();
    if (roles == null) {
      ImportTargetFields.CUSTOMER_DEMAND.forEach(this::keep);
      return;
    }
    boolean owner = roles.contains("SELLER") || roles.contains("LANDLORD");
    if (owner) {
      keep(ImportTargetFields.CUSTOMER_ROLE);
      warn(
          "CUSTOMER_ROLE_NEEDS_PROPERTY",
          ImportTargetFields.CUSTOMER_ROLE,
          "내놓는 고객은 매물을 연결해야 소유자로 표시됩니다. 적힌 구분은 메모에 남깁니다.");
      if (hasCondition()) {
        reject(
            "CUSTOMER_DEMAND_SIDE_UNCLEAR",
            ImportTargetFields.CUSTOMER_ROLE,
            "내놓는 고객의 조건이라 희망 조건으로 저장하지 않고 메모에 남깁니다.");
        return;
      }
    }
    Set<String> deals = deals();
    if (deals == null) {
      reject(
          "CUSTOMER_DEMAND_UNCLEAR",
          ImportTargetFields.CUSTOMER_DEMAND_DEAL_TYPE,
          "희망 거래유형을 매매, 전세, 월세로 읽을 수 없어 희망 조건을 메모에만 남깁니다.");
      return;
    }
    Set<String> allowed = new LinkedHashSet<>();
    if (roles.contains("BUYER")) {
      allowed.add(SALE);
    }
    if (roles.contains("TENANT")) {
      allowed.addAll(List.of(JEONSE, MONTHLY));
    }
    if (!allowed.isEmpty() && !allowed.containsAll(deals)) {
      keep(ImportTargetFields.CUSTOMER_ROLE);
      reject(
          "CUSTOMER_DEMAND_CONFLICT",
          ImportTargetFields.CUSTOMER_DEMAND_DEAL_TYPE,
          "고객 구분과 희망 거래유형이 서로 달라 희망 조건을 메모에만 남깁니다.");
      return;
    }
    if (deals.isEmpty() && allowed.equals(Set.of(SALE))) {
      deals = allowed;
    }
    if (deals.isEmpty()) {
      if (!allowed.isEmpty() || hasCondition()) {
        if (!allowed.isEmpty() && !owner) {
          keep(ImportTargetFields.CUSTOMER_ROLE);
        }
        reject(
            "CUSTOMER_DEMAND_DEAL_REQUIRED",
            ImportTargetFields.CUSTOMER_DEMAND_DEAL_TYPE,
            "희망 거래유형이 없어 희망 조건을 만들지 않았습니다. 적힌 값은 메모에 남깁니다.");
      }
      return;
    }
    values.put(ImportTargetFields.CUSTOMER_DEMAND_DEAL_TYPE, String.join(",", deals));
    regions();
    for (Pair pair : MONEY) {
      if (given(pair)) {
        long fitting = deals.stream().filter(pair.deals()::contains).count();
        if (fitting == 1) {
          range(pair, true);
        } else {
          unclear(pair, "이 금액이 어느 거래유형의 조건인지 알 수 없어 메모에 남깁니다.");
        }
      }
    }
    if (given(AREA)) {
      range(AREA, false);
    }
  }

  private Set<String> roles() {
    String text = raw(ImportTargetFields.CUSTOMER_ROLE);
    Set<String> roles = new LinkedHashSet<>();
    if (text == null) {
      return roles;
    }
    for (String word : SEPARATOR.split(text.strip())) {
      String role =
          switch (ROLE_SUFFIX.matcher(word).replaceFirst("")) {
            case "매수" -> "BUYER";
            case "매도" -> "SELLER";
            case "임차" -> "TENANT";
            case "임대" -> "LANDLORD";
            default -> null;
          };
      if (role == null) {
        keep(ImportTargetFields.CUSTOMER_ROLE);
        warn(
            "CUSTOMER_ROLE_UNCLEAR",
            ImportTargetFields.CUSTOMER_ROLE,
            "고객 구분을 매수, 매도, 임대, 임차로 읽을 수 없어 메모에 남깁니다.");
        return null;
      }
      roles.add(role);
    }
    values.put(ImportTargetFields.CUSTOMER_ROLE, String.join(",", roles));
    return roles;
  }

  private Set<String> deals() {
    Set<String> deals = new LinkedHashSet<>();
    String text = raw(ImportTargetFields.CUSTOMER_DEMAND_DEAL_TYPE);
    if (text == null) {
      return deals;
    }
    String split = text.strip().toLowerCase().replaceAll("전\\s*[·/,]?\\s*월세", "전세 월세");
    for (String word : SEPARATOR.split(split)) {
      switch (word) {
        case "매매", "sale" -> deals.add(SALE);
        case "전세", "jeonse" -> deals.add(JEONSE);
        case "월세", "반전세", "monthly" -> deals.add(MONTHLY);
        default -> {
          return null;
        }
      }
    }
    return deals;
  }

  private void regions() {
    String text = raw(ImportTargetFields.CUSTOMER_DEMAND_REGION);
    if (text == null) {
      return;
    }
    Set<String> names = new LinkedHashSet<>();
    boolean readable = true;
    for (String part : REGION_SEPARATOR.split(text)) {
      String name = part.strip();
      if (name.isEmpty()) {
        continue;
      }
      readable &=
          InputRules.length(name) <= REGION_LENGTH
              && !InputRules.containsHtml(name)
              && !NOT_A_REGION.matcher(name).matches();
      names.add(name);
    }
    if (!readable || names.isEmpty() || names.size() > REGION_MAX) {
      keep(ImportTargetFields.CUSTOMER_DEMAND_REGION);
      warn(
          "CUSTOMER_DEMAND_UNCLEAR",
          ImportTargetFields.CUSTOMER_DEMAND_REGION,
          "희망 지역으로 읽을 수 없어 메모에 남깁니다.");
      return;
    }
    values.put(ImportTargetFields.CUSTOMER_DEMAND_REGION, String.join(", ", names));
  }

  private void range(Pair pair, boolean money) {
    int converted = conversions.size();
    List<ImportExtraValue> rounded = new ArrayList<>();
    Object[] bounds = new Object[2];
    boolean readable =
        read(pair.min(), 0, money, bounds, rounded) && read(pair.max(), 1, money, bounds, rounded);
    if (!readable || (bounds[0] != null && bounds[1] != null && compare(bounds) > 0)) {
      conversions.subList(converted, conversions.size()).clear();
      unclear(pair, "최소와 최대로 읽을 수 없어 메모에 남깁니다.");
      return;
    }
    values.put(pair.min(), bounds[0]);
    values.put(pair.max(), bounds[1]);
    dropped.addAll(rounded);
  }

  private static int compare(Object[] bounds) {
    return new BigDecimal(bounds[0].toString()).compareTo(new BigDecimal(bounds[1].toString()));
  }

  private boolean read(
      String field, int side, boolean money, Object[] bounds, List<ImportExtraValue> rounded) {
    String text = raw(field);
    if (text == null || zero(text)) {
      return true;
    }
    String[] parts = RANGE.split(text.strip(), -1);
    if (parts.length > 2) {
      return false;
    }
    if (parts.length == 1) {
      Matcher limit = LIMIT.matcher(parts[0]);
      if (!limit.matches()) {
        return false;
      }
      Integer before = side(limit.group(1));
      Integer after = side(limit.group(3));
      if (before != null && after != null && !before.equals(after)) {
        return false;
      }
      int target = before != null ? before : after != null ? after : side;
      return put(field, limit.group(2), target, money, bounds, rounded);
    }
    String low = parts[0];
    String high = parts[1];
    if (low.isEmpty() || high.isEmpty()) {
      return low.isEmpty() != high.isEmpty()
          && put(field, low + high, low.isEmpty() ? 1 : 0, money, bounds, rounded);
    }
    Matcher unit = WITH_UNIT.matcher(high);
    boolean lowBare = BARE.matcher(low).matches();
    if (lowBare && unit.matches()) {
      low = low + unit.group(1);
    } else if (lowBare != BARE.matcher(high).matches()) {
      return false;
    }
    return put(field, low, 0, money, bounds, rounded)
        && put(field, high, 1, money, bounds, rounded);
  }

  private static Integer side(String word) {
    if (word == null) {
      return null;
    }
    return switch (word) {
      case "최소", "이상", "부터" -> 0;
      default -> 1;
    };
  }

  private boolean put(
      String field,
      String text,
      int side,
      boolean money,
      Object[] bounds,
      List<ImportExtraValue> rounded) {
    String column = columns.get(field);
    if (bounds[side] != null || (money && unitMissing(text, column))) {
      return false;
    }
    List<RowWarning> found = new ArrayList<>();
    bounds[side] = numbers.read(field, text, column, found, rounded);
    return bounds[side] != null
        && found.stream().noneMatch(warning -> warning.severity() == Severity.ERROR);
  }

  private static boolean unitMissing(String text, String column) {
    if (!BARE.matcher(text).matches() || (column != null && MONEY_HEADER.matcher(column).find())) {
      return false;
    }
    String digits = text.replace(",", "");
    return !digits.matches("\\d+(\\.\\d+)?") || new BigDecimal(digits).compareTo(SMALLEST_WON) < 0;
  }

  private static boolean zero(String text) {
    return text.strip().matches("0+(\\.0+)?\\s*(만?원)?");
  }

  private boolean given(Pair pair) {
    return raw(pair.min()) != null || raw(pair.max()) != null;
  }

  private boolean hasCondition() {
    return ImportTargetFields.CUSTOMER_DEMAND.stream().anyMatch(field -> raw(field) != null);
  }

  private void unclear(Pair pair, String message) {
    keep(pair.min());
    keep(pair.max());
    warn("CUSTOMER_DEMAND_UNCLEAR", raw(pair.min()) == null ? pair.max() : pair.min(), message);
  }

  private void reject(String code, String field, String message) {
    ImportTargetFields.CUSTOMER_DEMAND.forEach(this::keep);
    warn(code, field, message);
  }

  private void keep(String field) {
    String text = raw(field);
    if (text != null) {
      String column = columns.get(field);
      dropped.add(ImportExtraValue.original(column == null ? field : column, text.strip()));
    }
  }

  private void warn(String code, String field, String message) {
    warnings.add(new RowWarning(code, field, message, Severity.WARNING));
  }

  private String raw(String field) {
    String text = raw.get(field);
    return text == null || text.isBlank() ? null : text;
  }
}
