package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.service.BuildingUpstreamHttp.Raw;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Component
public class BuildingRegisterClient {

  private static final Logger log = LoggerFactory.getLogger(BuildingRegisterClient.class);
  private static final int PAGE_SIZE = 100;
  private static final int MAX_PAGES = 5;
  private static final String TITLE_PATH = "/getBrTitleInfo";
  private static final String AREA_PATH = "/getBrExposPubuseAreaInfo";
  private static final Pattern SAFE_CODE = Pattern.compile("[0-9A-Za-z_-]{1,12}");

  public record TitleRow(
      String ledgerKey,
      String buildingName,
      String dongName,
      String ledgerKind,
      String mainAttachCode,
      String mainAttachName,
      String mainPurpose,
      String otherPurpose,
      String approvalDate,
      String roadAddress,
      String jibunAddress,
      BigDecimal landArea,
      BigDecimal grossFloorArea) {}

  public record AreaRow(
      String buildingName,
      String dongName,
      String unitName,
      String floorName,
      String exposPubuseCode,
      String exposPubuseName,
      String mainAttachCode,
      String mainAttachName,
      String mainPurpose,
      String otherPurpose,
      BigDecimal area) {}

  public record Page<R>(List<R> rows, boolean complete) {}

  private final BuildingLookupSettings settings;
  private final RestClient restClient;

  @Autowired
  public BuildingRegisterClient(BuildingLookupSettings settings) {
    this(settings, settings.newRestClient());
  }

  BuildingRegisterClient(BuildingLookupSettings settings, RestClient restClient) {
    this.settings = settings;
    this.restClient = restClient;
  }

  public BuildingUpstream<Page<TitleRow>> titles(BuildingParcel parcel, BooleanSupplier permit) {
    return fetchAll(
        TITLE_PATH,
        parcelParams(parcel),
        BuildingRegisterClient::titleRow,
        row -> row.ledgerKey(),
        permit);
  }

  public BuildingUpstream<Page<AreaRow>> areas(
      BuildingParcel parcel, String dongName, String unitName, BooleanSupplier permit) {
    Map<String, String> params = parcelParams(parcel);
    if (dongName != null && !dongName.isBlank()) {
      params.put("dongNm", dongName);
    }
    if (unitName != null && !unitName.isBlank()) {
      params.put("hoNm", unitName);
    }
    return fetchAll(
        AREA_PATH,
        params,
        BuildingRegisterClient::areaRow,
        BuildingRegisterClient::areaIdentity,
        permit);
  }

  private static Map<String, String> parcelParams(BuildingParcel parcel) {
    Map<String, String> params = BuildingUpstreamHttp.params();
    params.put("sigunguCd", parcel.sigunguCd());
    params.put("bjdongCd", parcel.bjdongCd());
    params.put("platGbCd", parcel.platGbCd());
    params.put("bun", parcel.bun());
    params.put("ji", parcel.ji());
    return params;
  }

  private <R> BuildingUpstream<Page<R>> fetchAll(
      String path,
      Map<String, String> filters,
      Function<JsonNode, R> mapper,
      Function<R, Object> identity,
      BooleanSupplier permit) {
    long deadline = System.nanoTime() + settings.deadlineNanos();
    List<R> rows = new ArrayList<>();
    long total = -1;
    Set<Object> seen = new HashSet<>();
    for (int page = 1; page <= MAX_PAGES; page++) {
      if (System.nanoTime() > deadline) {
        log.warn("건축물대장 조회 시간 초과 (전체 제한)");
        return BuildingUpstream.unavailable();
      }
      if (!permit.getAsBoolean()) {
        return BuildingUpstream.limited();
      }
      Map<String, String> params = BuildingUpstreamHttp.params();
      params.put("serviceKey", settings.buildingHubKey());
      params.putAll(filters);
      params.put("numOfRows", Integer.toString(PAGE_SIZE));
      params.put("pageNo", Integer.toString(page));
      params.put("_type", "json");
      Raw raw;
      try {
        raw =
            BuildingUpstreamHttp.get(
                restClient, BuildingUpstreamHttp.uri(settings.buildingHubBaseUrl(), path, params));
      } catch (RuntimeException ex) {
        log.warn("건축물대장 호출 실패 ({})", ex.getClass().getSimpleName());
        return BuildingUpstream.unavailable();
      }
      JsonNode root;
      try {
        root = BuildingUpstreamHttp.parse(raw.body());
      } catch (JacksonException ex) {
        log.warn("건축물대장 응답 해석 실패 (HTTP {})", raw.status());
        return raw.status() == 429 ? BuildingUpstream.limited() : BuildingUpstream.unavailable();
      }
      BuildingUpstream<Page<R>> failure = failure(raw.status(), root);
      if (failure != null) {
        return failure;
      }
      JsonNode body = root.path("response").path("body");
      long reported = number(body.path("totalCount"));
      if (reported < 0 || (page > 1 && reported != total)) {
        log.warn("건축물대장 응답의 총건수 형식 이상 또는 쪽마다 다름");
        return BuildingUpstream.unavailable();
      }
      total = reported;
      if (number(body.path("pageNo")) != page) {
        log.warn("건축물대장 응답의 쪽 번호가 요청과 다름");
        return BuildingUpstream.unavailable();
      }
      JsonNode items = body.path("items");
      if (total == 0) {
        if (rows.isEmpty() && noItems(items)) {
          return BuildingUpstream.empty();
        }
        log.warn("건축물대장 응답의 총건수가 0인데 항목이 함께 옴");
        return BuildingUpstream.unavailable();
      }
      JsonNode item = items.isObject() ? items.get("item") : null;
      if (item == null) {
        log.warn("건축물대장 응답에 총건수만큼의 항목이 없음");
        return BuildingUpstream.unavailable();
      }
      int before = rows.size();
      List<JsonNode> nodes = new ArrayList<>();
      if (item.isArray()) {
        item.forEach(nodes::add);
      } else {
        nodes.add(item);
      }
      int expected = (int) Math.min(PAGE_SIZE, total - rows.size());
      if (nodes.size() != expected) {
        log.warn("건축물대장 응답의 쪽별 항목 수가 요청한 크기와 맞지 않음");
        return BuildingUpstream.unavailable();
      }
      for (JsonNode node : nodes) {
        R row = node.isObject() && sameParcel(node, filters) ? mapper.apply(node) : null;
        if (row == null) {
          log.warn("건축물대장 응답에 유효하지 않은 항목이 있음");
          return BuildingUpstream.unavailable();
        }
        if (!seen.add(identity.apply(row))) {
          log.warn("건축물대장 응답에 같은 항목이 반복됨");
          return BuildingUpstream.unavailable();
        }
        rows.add(row);
      }
      if (rows.size() == before || rows.size() > total) {
        log.warn("건축물대장 응답의 항목 수가 총건수와 맞지 않음");
        return BuildingUpstream.unavailable();
      }
      if (rows.size() == total) {
        return BuildingUpstream.ok(new Page<>(List.copyOf(rows), true));
      }
    }
    return BuildingUpstream.ok(new Page<>(List.copyOf(rows), false));
  }

  private static final List<String> PARCEL_FIELDS =
      List.of("sigunguCd", "bjdongCd", "platGbCd", "bun", "ji", "platPlc");
  private static final List<String> PARCEL_CODE_FIELDS =
      List.of("sigunguCd", "bjdongCd", "platGbCd", "bun", "ji");
  private static final Pattern DIGITS = Pattern.compile("[0-9]+");

  private static boolean sameParcel(JsonNode node, Map<String, String> filters) {
    if (BuildingUpstreamHttp.wrongType(node, PARCEL_FIELDS.toArray(String[]::new))) {
      return false;
    }
    for (String field : PARCEL_CODE_FIELDS) {
      String actual = BuildingUpstreamHttp.text(node, field);
      String requested = filters.get(field);
      if (actual == null || requested == null || actual.equals(requested)) {
        continue;
      }
      if (!DIGITS.matcher(actual).matches()
          || !DIGITS.matcher(requested).matches()
          || !stripZeros(actual).equals(stripZeros(requested))) {
        return false;
      }
    }
    boolean lotCodes =
        BuildingUpstreamHttp.text(node, "bun") != null
            && BuildingUpstreamHttp.text(node, "ji") != null;
    var addressLot = BuildingParcel.trailingLot(BuildingUpstreamHttp.text(node, "platPlc"));
    if (addressLot.isEmpty()) {
      return lotCodes;
    }
    return addressLot.get()[0] == Integer.parseInt(filters.get("bun"))
        && addressLot.get()[1] == Integer.parseInt(filters.get("ji"));
  }

  private static String stripZeros(String digits) {
    String stripped = digits.replaceFirst("^0+", "");
    return stripped.isEmpty() ? "0" : stripped;
  }

  private static boolean noItems(JsonNode items) {
    if (items == null || items.isMissingNode() || items.isNull()) {
      return false;
    }
    if (items.isString()) {
      return items.asString().isBlank();
    }
    if (items.isArray()) {
      return items.isEmpty();
    }
    if (!items.isObject()) {
      return false;
    }
    if (items.isEmpty()) {
      return true;
    }
    JsonNode item = items.get("item");
    return items.size() == 1
        && item != null
        && ((item.isString() && item.asString().isBlank()) || (item.isArray() && item.isEmpty()));
  }

  private static <R> BuildingUpstream<Page<R>> failure(int status, JsonNode root) {
    JsonNode gateway = root.path("OpenAPI_ServiceResponse").path("cmmMsgHeader");
    if (!gateway.isMissingNode()) {
      String code = safeCode(BuildingUpstreamHttp.text(gateway, "returnReasonCode"));
      log.warn("건축물대장 게이트웨이 오류 (HTTP {}, 코드 {})", status, code);
      return "22".equals(code) ? BuildingUpstream.limited() : BuildingUpstream.unavailable();
    }
    String resultCode =
        safeCode(BuildingUpstreamHttp.text(root.path("response").path("header"), "resultCode"));
    if (status == 429) {
      return BuildingUpstream.limited();
    }
    if (status != 200 || !"00".equals(resultCode)) {
      log.warn("건축물대장 응답 거부 (HTTP {}, 코드 {})", status, resultCode);
      return "22".equals(resultCode) ? BuildingUpstream.limited() : BuildingUpstream.unavailable();
    }
    return null;
  }

  private static String safeCode(String code) {
    return code != null && SAFE_CODE.matcher(code).matches() ? code : "?";
  }

  private static long number(JsonNode node) {
    if (node == null
        || node.isMissingNode()
        || node.isNull()
        || node.isObject()
        || node.isArray()) {
      return -1;
    }
    try {
      long value = Long.parseLong(node.asString().strip());
      return value < 0 ? -1 : value;
    } catch (NumberFormatException ex) {
      return -1;
    }
  }

  private record AreaIdentity(
      String buildingName,
      String dongName,
      String unitName,
      String floorName,
      String kind,
      String attach,
      BigDecimal area) {}

  private static Object areaIdentity(AreaRow row) {
    return new AreaIdentity(
        row.buildingName(),
        row.dongName(),
        row.unitName(),
        row.floorName(),
        BuildingAreaRules.exposPubuse(row.exposPubuseCode(), row.exposPubuseName()),
        BuildingAreaRules.mainAttach(row.mainAttachCode(), row.mainAttachName()),
        row.area());
  }

  private static boolean unreadableNumber(JsonNode node, String name) {
    String text = BuildingUpstreamHttp.text(node, name);
    return text != null && decimal(text) == null;
  }

  private static final String[] TITLE_FIELDS = {
    "mgmBldrgstPk",
    "bldNm",
    "dongNm",
    "regstrKindCdNm",
    "mainAtchGbCd",
    "mainAtchGbCdNm",
    "mainPurpsCdNm",
    "etcPurps",
    "useAprDay",
    "newPlatPlc",
    "platPlc",
    "platArea",
    "totArea"
  };
  private static final String[] AREA_FIELDS = {
    "bldNm",
    "dongNm",
    "hoNm",
    "flrNoNm",
    "exposPubuseGbCd",
    "exposPubuseGbCdNm",
    "mainAtchGbCd",
    "mainAtchGbCdNm",
    "mainPurpsCdNm",
    "etcPurps",
    "area"
  };

  private static TitleRow titleRow(JsonNode node) {
    if (BuildingUpstreamHttp.wrongType(node, TITLE_FIELDS)
        || BuildingUpstreamHttp.text(node, "mgmBldrgstPk") == null
        || (BuildingUpstreamHttp.text(node, "newPlatPlc") == null
            && BuildingUpstreamHttp.text(node, "platPlc") == null)
        || unreadableNumber(node, "platArea")
        || unreadableNumber(node, "totArea")
        || BuildingAreaRules.attachConflict(
            BuildingUpstreamHttp.text(node, "mainAtchGbCd"),
            BuildingUpstreamHttp.text(node, "mainAtchGbCdNm"))) {
      return null;
    }
    return new TitleRow(
        BuildingUpstreamHttp.text(node, "mgmBldrgstPk"),
        BuildingUpstreamHttp.text(node, "bldNm"),
        BuildingUpstreamHttp.text(node, "dongNm"),
        BuildingUpstreamHttp.text(node, "regstrKindCdNm"),
        BuildingUpstreamHttp.text(node, "mainAtchGbCd"),
        BuildingUpstreamHttp.text(node, "mainAtchGbCdNm"),
        BuildingUpstreamHttp.text(node, "mainPurpsCdNm"),
        BuildingUpstreamHttp.text(node, "etcPurps"),
        BuildingUpstreamHttp.text(node, "useAprDay"),
        BuildingUpstreamHttp.text(node, "newPlatPlc"),
        BuildingUpstreamHttp.text(node, "platPlc"),
        decimal(BuildingUpstreamHttp.text(node, "platArea")),
        decimal(BuildingUpstreamHttp.text(node, "totArea")));
  }

  private static AreaRow areaRow(JsonNode node) {
    if (BuildingUpstreamHttp.wrongType(node, AREA_FIELDS)) {
      return null;
    }
    String kind =
        BuildingAreaRules.exposPubuse(
            BuildingUpstreamHttp.text(node, "exposPubuseGbCd"),
            BuildingUpstreamHttp.text(node, "exposPubuseGbCdNm"));
    BigDecimal area = decimal(BuildingUpstreamHttp.text(node, "area"));
    if (kind == null
        || BuildingAreaRules.exposPubuseConflict(
            BuildingUpstreamHttp.text(node, "exposPubuseGbCd"),
            BuildingUpstreamHttp.text(node, "exposPubuseGbCdNm"))
        || BuildingAreaRules.attachConflict(
            BuildingUpstreamHttp.text(node, "mainAtchGbCd"),
            BuildingUpstreamHttp.text(node, "mainAtchGbCdNm"))
        || area == null
        || (BuildingAreaRules.EXCLUSIVE.equals(kind)
            && BuildingUpstreamHttp.text(node, "hoNm") == null)) {
      return null;
    }
    return new AreaRow(
        BuildingUpstreamHttp.text(node, "bldNm"),
        BuildingUpstreamHttp.text(node, "dongNm"),
        BuildingUpstreamHttp.text(node, "hoNm"),
        BuildingUpstreamHttp.text(node, "flrNoNm"),
        BuildingUpstreamHttp.text(node, "exposPubuseGbCd"),
        BuildingUpstreamHttp.text(node, "exposPubuseGbCdNm"),
        BuildingUpstreamHttp.text(node, "mainAtchGbCd"),
        BuildingUpstreamHttp.text(node, "mainAtchGbCdNm"),
        BuildingUpstreamHttp.text(node, "mainPurpsCdNm"),
        BuildingUpstreamHttp.text(node, "etcPurps"),
        area);
  }

  private static final Pattern PLAIN_NUMBER = Pattern.compile("[0-9]+(\\.[0-9]+)?");

  static BigDecimal decimal(String text) {
    if (text == null || text.length() > 32 || !PLAIN_NUMBER.matcher(text).matches()) {
      return null;
    }
    try {
      BigDecimal value = new BigDecimal(text);
      if (value.signum() < 0) {
        return null;
      }
      BigDecimal stripped = value.signum() == 0 ? BigDecimal.ZERO : value.stripTrailingZeros();
      return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    } catch (NumberFormatException ex) {
      return null;
    }
  }
}
