package com.sairo.be.domain.office.service;

import com.sairo.be.domain.office.dto.response.OfficeSearchItemResponse;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.RequestRateLimiter;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class OfficeSearchService {

  public static final int MAX_RESULTS = 10;

  private static final int MIN_NAME_LENGTH = 2;

  private static final int LICENSE_MAX_LENGTH = 30;

  private static final String COLUMNS =
      "SELECT o.id, o.name, o.entity_type, o.registration_authority,"
          + " o.real_estate_license_number, o.address";
  private static final String VERIFIED =
      " FROM office o WHERE EXISTS (SELECT 1 FROM office_registration r WHERE r.resulting_office_id"
          + " = o.id AND r.status = 'APPROVED') AND o.closed_at IS NULL AND o.internal_test_id IS"
          + " NULL AND NOT billing_internal_test_office(o.id)";
  private static final String NAME_MATCH = " AND lower(o.name) LIKE lower(?) ESCAPE '\\'";
  private static final String ADDRESS_FOLDED = "regexp_replace(btrim(o.address), '\\s+', ' ', 'g')";
  private static final String REGION_MATCH =
      " AND (lower(o.registration_authority) LIKE lower(?) ESCAPE '\\'"
          + " OR lower(concat_ws(' ', nullif(btrim(substring("
          + ADDRESS_FOLDED
          + " from ?)), ''), nullif(btrim(substring("
          + ADDRESS_FOLDED
          + " from ?)), ''))) LIKE lower(?) ESCAPE '\\')";
  private static final String NAME_ORDER =
      " ORDER BY (lower(o.name) LIKE lower(?) ESCAPE '\\') DESC, o.name, o.id";

  private record Row(OfficeSearchItemResponse item, long total) {}

  private final JdbcClient jdbcClient;
  private final RequestRateLimiter rateLimiter;

  public OfficeSearchService(JdbcClient jdbcClient, RequestRateLimiter rateLimiter) {
    this.jdbcClient = jdbcClient;
    this.rateLimiter = rateLimiter;
  }

  @Transactional(readOnly = true)
  public PageResponse<OfficeSearchItemResponse> search(
      Long userId,
      String businessRegistrationNumber,
      String licenseNumber,
      String name,
      String region,
      Integer page,
      Integer size) {
    PageQuery pageQuery = pageOf(page, size);
    String businessNumber = businessNumberOf(businessRegistrationNumber);
    String license = licenseNumberOf(licenseNumber);
    if (!businessNumber.isEmpty() || !license.isEmpty()) {
      rateLimiter.hit(OfficeRateLimits.NUMBER_SEARCH_USER, String.valueOf(userId));
      return searchByNumber(businessNumber, license, pageQuery);
    }
    String regionKeyword = regionOf(region);
    String keyword = nameOf(name);
    requireKeyword("name", keyword, regionKeyword.isEmpty() ? MIN_NAME_LENGTH : 1);
    rateLimiter.hit(OfficeRateLimits.SEARCH_USER, String.valueOf(userId));
    return searchByName(keyword, regionKeyword, pageQuery);
  }

  @Transactional(readOnly = true)
  public List<OfficeSearchItemResponse> suggest(Long userId, String q, String region) {
    String keyword = limited("q", q);
    String regionKeyword = limited("region", region);
    requireKeyword("q", keyword, MIN_NAME_LENGTH);
    if (OfficeSearchFormats.looksLikeNumber(keyword)) {
      throw invalid("q", FieldErrorCode.INVALID_FORMAT, "자동완성은 사무소명으로만 검색할 수 있습니다.");
    }
    rateLimiter.hit(OfficeRateLimits.SUGGEST_USER, String.valueOf(userId));
    List<Object> params = new ArrayList<>();
    String where = nameConditions(keyword, regionKeyword, params);
    params.add(prefixPattern(keyword));
    params.add(MAX_RESULTS);
    return jdbcClient
        .sql(COLUMNS + VERIFIED + where + NAME_ORDER + " LIMIT ?")
        .params(params)
        .query((rs, i) -> toItem(rs))
        .list();
  }

  private PageResponse<OfficeSearchItemResponse> searchByNumber(
      String businessNumber, String license, PageQuery pageQuery) {
    StringBuilder where = new StringBuilder();
    List<Object> params = new ArrayList<>();
    if (!businessNumber.isEmpty()) {
      where.append(" AND o.business_registration_number = ?");
      params.add(businessNumber);
    }
    if (!license.isEmpty()) {
      where.append(" AND o.real_estate_license_number = ?");
      params.add(license);
    }
    return page(where.toString(), params, " ORDER BY o.id", List.of(), pageQuery);
  }

  private PageResponse<OfficeSearchItemResponse> searchByName(
      String keyword, String regionKeyword, PageQuery pageQuery) {
    List<Object> params = new ArrayList<>();
    String where = nameConditions(keyword, regionKeyword, params);
    return page(where, params, " ORDER BY o.id", List.of(), pageQuery);
  }

  private PageResponse<OfficeSearchItemResponse> page(
      String where,
      List<Object> params,
      String order,
      List<Object> orderParams,
      PageQuery pageQuery) {
    List<Object> pageParams = new ArrayList<>(params);
    pageParams.addAll(orderParams);
    pageParams.add(pageQuery.size());
    pageParams.add((long) pageQuery.page() * pageQuery.size());
    List<Row> rows =
        jdbcClient
            .sql(
                COLUMNS
                    + ", count(*) OVER () AS total"
                    + VERIFIED
                    + where
                    + order
                    + " LIMIT ? OFFSET ?")
            .params(pageParams)
            .query((rs, i) -> new Row(toItem(rs), rs.getLong("total")))
            .list();
    long total =
        rows.isEmpty() ? countWhenPageIsEmpty(pageQuery, where, params) : rows.get(0).total();
    return PageResponse.of(
        rows.stream().map(Row::item).toList(), pageQuery.page(), pageQuery.size(), total);
  }

  private long countWhenPageIsEmpty(PageQuery pageQuery, String where, List<Object> params) {
    if (pageQuery.page() == 0) {
      return 0L;
    }
    return jdbcClient
        .sql("SELECT count(*)" + VERIFIED + where)
        .params(params)
        .query(Long.class)
        .single();
  }

  private static String nameConditions(String keyword, String regionKeyword, List<Object> params) {
    StringBuilder where = new StringBuilder(NAME_MATCH);
    params.add(containsPattern(keyword));
    appendRegion(where, params, regionKeyword);
    return where.toString();
  }

  private static void appendRegion(StringBuilder where, List<Object> params, String regionKeyword) {
    if (regionKeyword.isEmpty()) {
      return;
    }
    where.append(REGION_MATCH);
    params.add(containsPattern(regionKeyword));
    params.add(OfficeSearchFormats.regionSqlPattern());
    params.add(OfficeSearchFormats.regionParenSqlPattern());
    params.add(containsPattern(regionKeyword.replaceAll("\\s+", " ")));
  }

  private static String businessNumberOf(String raw) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    return OfficeInputRules.businessNumber("businessRegistrationNumber", raw);
  }

  private static String licenseNumberOf(String raw) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    return InputRules.requireText("licenseNumber", raw, 1, LICENSE_MAX_LENGTH);
  }

  private static String regionOf(String raw) {
    if (raw == null) {
      return "";
    }
    String stripped = raw.strip();
    if (OfficeSearchFormats.keywordLength(stripped) > InputRules.NAME_MAX) {
      throw invalid(
          "region", FieldErrorCode.TOO_LONG, "region은(는) " + InputRules.NAME_MAX + "자 이하여야 합니다.");
    }
    return stripped;
  }

  private static String nameOf(String raw) {
    if (raw == null) {
      return "";
    }
    String stripped = raw.strip();
    if (OfficeSearchFormats.keywordLength(stripped) > InputRules.NAME_MAX) {
      throw invalid(
          "name", FieldErrorCode.TOO_LONG, "name은(는) " + InputRules.NAME_MAX + "자 이하여야 합니다.");
    }
    return stripped;
  }

  private static OfficeSearchItemResponse toItem(ResultSet rs) throws SQLException {
    return new OfficeSearchItemResponse(
        rs.getLong("id"),
        rs.getString("name"),
        rs.getString("entity_type"),
        OfficeSearchFormats.regionLabel(rs.getString("address")),
        rs.getString("registration_authority"),
        OfficeSearchFormats.maskLicenseNumber(rs.getString("real_estate_license_number")));
  }

  private static PageQuery pageOf(Integer page, Integer size) {
    boolean small = size != null && size == MAX_RESULTS;
    PageQuery parsed = PageQuery.of(page, small ? null : size);
    return small ? new PageQuery(parsed.page(), MAX_RESULTS) : parsed;
  }

  private static String limited(String field, String raw) {
    String normalized = OfficeSearchFormats.normalizeKeyword(raw);
    if (OfficeSearchFormats.keywordLength(normalized) > OfficeSearchFormats.MAX_INPUT_LENGTH) {
      throw invalid(
          field,
          FieldErrorCode.TOO_LONG,
          field + "은(는) " + OfficeSearchFormats.MAX_INPUT_LENGTH + "자 이하여야 합니다.");
    }
    return normalized;
  }

  private static void requireKeyword(String field, String keyword, int minLength) {
    if (keyword.isEmpty()) {
      throw invalid(field, FieldErrorCode.REQUIRED, "사무소명, 개설등록번호 또는 사업자등록번호 중 하나를 입력해야 합니다.");
    }
    if (OfficeSearchFormats.keywordLength(keyword) < minLength) {
      throw invalid(field, FieldErrorCode.TOO_SHORT, field + "은(는) " + minLength + "자 이상이어야 합니다.");
    }
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }

  private static String containsPattern(String keyword) {
    return "%" + OfficeSearchFormats.escapeLike(keyword) + "%";
  }

  private static String prefixPattern(String keyword) {
    return OfficeSearchFormats.escapeLike(keyword) + "%";
  }
}
