package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.BuildingLookup.Candidate;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Candidates;
import com.sairo.be.domain.property.service.BuildingUpstreamHttp.Raw;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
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
public class BuildingAddressSearchClient {

  private static final Logger log = LoggerFactory.getLogger(BuildingAddressSearchClient.class);
  private static final int RESULT_LIMIT = 10;
  private static final Pattern SAFE_CODE = Pattern.compile("[0-9A-Za-z_-]{1,12}");

  private final BuildingLookupSettings settings;
  private final RestClient restClient;

  @Autowired
  public BuildingAddressSearchClient(BuildingLookupSettings settings) {
    this(settings, settings.newRestClient());
  }

  BuildingAddressSearchClient(BuildingLookupSettings settings, RestClient restClient) {
    this.settings = settings;
    this.restClient = restClient;
  }

  public BuildingUpstream<List<Candidate>> search(String keyword, BooleanSupplier permit) {
    return search(keyword, 0, permit).flatMap(result -> BuildingUpstream.ok(result.items()));
  }

  public BuildingUpstream<Candidates> search(String keyword, int page, BooleanSupplier permit) {
    if (!permit.getAsBoolean()) {
      return BuildingUpstream.limited();
    }
    Map<String, String> params = BuildingUpstreamHttp.params();
    params.put("confmKey", settings.jusoSearchKey());
    params.put("currentPage", Integer.toString(page + 1));
    params.put("countPerPage", Integer.toString(RESULT_LIMIT));
    params.put("keyword", keyword);
    params.put("resultType", "json");
    Raw raw;
    try {
      raw =
          BuildingUpstreamHttp.get(
              restClient,
              BuildingUpstreamHttp.uri(settings.jusoBaseUrl(), "/addrLinkApi.do", params));
    } catch (RuntimeException ex) {
      log.warn("도로명주소 검색 호출 실패 ({})", ex.getClass().getSimpleName());
      return BuildingUpstream.unavailable();
    }
    JsonNode root;
    try {
      root = BuildingUpstreamHttp.parse(raw.body());
    } catch (JacksonException ex) {
      log.warn("도로명주소 검색 응답 해석 실패 (HTTP {})", raw.status());
      return raw.status() == 429 ? BuildingUpstream.limited() : BuildingUpstream.unavailable();
    }
    JsonNode results = root.path("results");
    String code = BuildingUpstreamHttp.text(results.path("common"), "errorCode");
    if (raw.status() == 429) {
      return BuildingUpstream.limited();
    }
    if (raw.status() != 200 || !"0".equals(code)) {
      log.warn("도로명주소 검색 응답 거부 (HTTP {}, 코드 {})", raw.status(), safeCode(code));
      return BuildingUpstream.unavailable();
    }
    JsonNode juso = results.path("juso");
    if (!juso.isArray()) {
      log.warn("도로명주소 검색 응답에 결과 배열이 없음");
      return BuildingUpstream.unavailable();
    }
    JsonNode common = results.path("common");
    String totalText = BuildingUpstreamHttp.text(common, "totalCount");
    long total =
        totalText != null && totalText.matches("[0-9]{1,9}") ? Long.parseLong(totalText) : -1;
    long offset = (long) page * RESULT_LIMIT;
    if (total < 0
        || !Integer.toString(page + 1).equals(BuildingUpstreamHttp.text(common, "currentPage"))
        || !Integer.toString(RESULT_LIMIT).equals(BuildingUpstreamHttp.text(common, "countPerPage"))
        || juso.size() != Math.min(RESULT_LIMIT, Math.max(0, total - offset))) {
      log.warn("도로명주소 검색 응답의 페이지와 총건수 또는 결과가 맞지 않음");
      return BuildingUpstream.unavailable();
    }
    if (juso.isEmpty()) {
      return BuildingUpstream.empty();
    }
    Map<String, Candidate> candidates = new LinkedHashMap<>();
    for (JsonNode item : juso) {
      Candidate candidate = candidate(item);
      if (candidate == null) {
        continue;
      }
      Candidate existing = candidates.putIfAbsent(candidate.buildingKey(), candidate);
      if ((existing != null && !existing.equals(candidate)) || lotConflicts(candidate)) {
        log.warn("도로명주소 검색 응답의 건물 식별값과 지번 주소가 서로 맞지 않음");
        return BuildingUpstream.unavailable();
      }
    }
    if (candidates.isEmpty() && offset + juso.size() >= total) {
      log.warn("도로명주소 검색 응답의 항목이 모두 사용할 수 없는 형식");
      return BuildingUpstream.unavailable();
    }
    return BuildingUpstream.ok(
        Candidates.ok(new ArrayList<>(candidates.values()), page, offset + juso.size() < total));
  }

  private static boolean lotConflicts(Candidate candidate) {
    var shown = BuildingParcel.trailingLot(candidate.jibunAddress());
    if (shown.isEmpty()) {
      return true;
    }
    String key = candidate.buildingKey();
    int bun = Integer.parseInt(key.substring(11, 15));
    int ji = Integer.parseInt(key.substring(15, 19));
    return bun != shown.get()[0] || ji != shown.get()[1];
  }

  private static Candidate candidate(JsonNode item) {
    String buildingKey = BuildingUpstreamHttp.text(item, "bdMgtSn");
    String admCd = BuildingUpstreamHttp.text(item, "admCd");
    if (buildingKey == null
        || admCd == null
        || admCd.length() != 10
        || !buildingKey.startsWith(admCd)
        || BuildingParcel.fromBuildingKey(buildingKey).isEmpty()) {
      return null;
    }
    String road = BuildingUpstreamHttp.text(item, "roadAddrPart1");
    if (road == null) {
      road = BuildingUpstreamHttp.text(item, "roadAddr");
    }
    String jibun = BuildingUpstreamHttp.text(item, "jibunAddr");
    if (road == null && jibun == null) {
      return null;
    }
    return new Candidate(buildingKey, road, jibun, BuildingUpstreamHttp.text(item, "bdNm"));
  }

  private static String safeCode(String code) {
    return code != null && SAFE_CODE.matcher(code).matches() ? code : "?";
  }
}
