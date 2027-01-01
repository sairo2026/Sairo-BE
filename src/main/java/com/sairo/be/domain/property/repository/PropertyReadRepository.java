package com.sairo.be.domain.property.repository;

import com.sairo.be.domain.property.entity.AreaType;
import com.sairo.be.domain.property.entity.DealStatus;
import com.sairo.be.domain.property.entity.DealType;
import com.sairo.be.domain.property.entity.RegistrationStage;
import com.sairo.be.global.security.scope.RecordScopeSql;
import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.global.support.KeywordPageProbe;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.Seek;
import com.sairo.be.global.support.VersionedId;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PropertyReadRepository {

  private static final String ACTIVE_OFFER_STATUSES = "('AVAILABLE','NEGOTIATING')";

  private static final String NOT_SIGNED_OFFER =
      """
       AND NOT EXISTS (SELECT 1 FROM contract signed
         WHERE signed.office_id = :officeId AND signed.property_id = o.property_id
           AND signed.deal_type = o.deal_type AND signed.contract_status = 'SIGNED'
           AND signed.duplicate_excluded_at IS NULL)
      """;

  public static final String OPEN_OFFER = "o.status IN " + ACTIVE_OFFER_STATUSES + NOT_SIGNED_OFFER;

  private static final String PROPERTY_COLUMNS =
      "p.id, p.office_id, p.name, p.address, p.address_detail, p.building_name, p.category_id,"
          + " p.registration_stage, p.managing_membership_id, p.occupancy_status,"
          + " p.reference_lease_end_date, p.reference_lease_end_source, p.memo, p.created_at,"
          + " p.updated_at, p.version, p.exclusive_area_sqm, p.common_area_sqm, p.supply_area_sqm,"
          + " p.land_area_sqm, p.gross_floor_area_sqm";

  private static final String LIST_COLUMNS =
      PROPERTY_COLUMNS
          + ", c.name AS category_name, u.name AS manager_name,"
          + " (u.account_status = 'WITHDRAWN') AS manager_withdrawn, m.withdrawn_alias_no";

  private static final String LABEL_JOINS =
      " JOIN property_category c ON c.id = p.category_id"
          + " LEFT JOIN office_membership m ON m.id = p.managing_membership_id"
          + " LEFT JOIN app_user u ON u.id = m.user_id";

  private static final String LIST_JOINS = " FROM property p" + LABEL_JOINS;

  // 세 글자 이상 붙어 있을 때만 이름 부분 문자열 색인으로 연락처 일치 가능성을 먼저 검사한다.
  private static final Pattern NAME_TRIGRAM = Pattern.compile("[\\p{L}\\p{N}]{3}");
  private static final int UNIT_KEY_MIN_LENGTH = 3;
  private static final String ADDRESS_DETAIL_KEY =
      "lower(regexp_replace(coalesce(p.address_detail, ''), '\\s+', '', 'g'))";
  private static final String UNIT_BOUNDARY =
      " AND (lower(coalesce(p.address, '')) LIKE :keyword ESCAPE '\\' OR "
          + UnitSpelling.matches("p.address_detail")
          + " OR "
          + UnitSpelling.matches("p.name")
          + ")";

  private static final long MATERIALIZED_PAGE_LIMIT = 50_000;
  private static final long KEYWORD_SLICE_PREFIX_LIMIT = 256;

  private final JdbcClient jdbcClient;
  private static final long SLICE_MATERIALIZED_LIMIT = 5_000;

  private final long materializedPageLimit;

  @Autowired
  public PropertyReadRepository(JdbcClient jdbcClient) {
    this(jdbcClient, MATERIALIZED_PAGE_LIMIT);
  }

  PropertyReadRepository(JdbcClient jdbcClient, long materializedPageLimit) {
    this.jdbcClient = jdbcClient;
    this.materializedPageLimit = materializedPageLimit;
  }

  public record ListFilter(
      String keyword,
      Long categoryId,
      DealType dealType,
      Long priceMin,
      Long priceMax,
      AreaType areaType,
      BigDecimal areaMin,
      BigDecimal areaMax,
      Long managingMembershipId,
      RegistrationStage registrationStage,
      boolean archived,
      ListSort sort,
      ManualSearch manualSearch,
      DealStatus dealStatus) {

    public ListFilter(
        String keyword,
        Long categoryId,
        DealType dealType,
        Long priceMin,
        Long priceMax,
        AreaType areaType,
        BigDecimal areaMin,
        BigDecimal areaMax,
        Long managingMembershipId,
        RegistrationStage registrationStage,
        boolean archived,
        ListSort sort,
        ManualSearch manualSearch) {
      this(
          keyword,
          categoryId,
          dealType,
          priceMin,
          priceMax,
          areaType,
          areaMin,
          areaMax,
          managingMembershipId,
          registrationStage,
          archived,
          sort,
          manualSearch,
          null);
    }

    public boolean unfiltered() {
      return keyword == null && attributesUnfiltered();
    }

    private boolean attributesUnfiltered() {
      return categoryId == null
          && dealType == null
          && priceMin == null
          && priceMax == null
          && areaMin == null
          && areaMax == null
          && managingMembershipId == null
          && registrationStage == null
          && manualSearch == null
          && dealStatus == null;
    }

    ListFilter withoutKeyword() {
      return new ListFilter(
          null,
          categoryId,
          dealType,
          priceMin,
          priceMax,
          areaType,
          areaMin,
          areaMax,
          managingMembershipId,
          registrationStage,
          archived,
          sort,
          manualSearch,
          dealStatus);
    }

    public ListFilter withoutSort() {
      return new ListFilter(
          keyword,
          categoryId,
          dealType,
          priceMin,
          priceMax,
          areaMin == null && areaMax == null ? null : areaType,
          areaMin == null ? null : areaMin.stripTrailingZeros(),
          areaMax == null ? null : areaMax.stripTrailingZeros(),
          managingMembershipId,
          registrationStage,
          archived,
          null,
          manualSearch,
          dealStatus);
    }
  }

  public enum MoveInType {
    FIXED,
    NEGOTIABLE,
    UNKNOWN
  }

  public record ManualSearch(
      List<String> regionPatterns, MoveInType moveInType, LocalDate moveInBy, boolean visit) {}

  public record ListRow(
      long propertyId,
      long officeId,
      String name,
      String address,
      String addressDetail,
      String buildingName,
      long categoryId,
      String categoryName,
      String registrationStage,
      Long managingMembershipId,
      String managerName,
      boolean managerWithdrawn,
      Integer managerAliasNo,
      String occupancyStatus,
      LocalDate referenceLeaseEndDate,
      String referenceLeaseEndSource,
      String memo,
      Instant createdAt,
      Instant updatedAt,
      long version,
      BigDecimal exclusiveAreaSqm,
      BigDecimal commonAreaSqm,
      BigDecimal supplyAreaSqm,
      BigDecimal landAreaSqm,
      BigDecimal grossFloorAreaSqm) {}

  public record CoverPhotoRow(long propertyId, long photoId) {}

  public record OfferRow(
      long propertyId,
      long offerId,
      String dealType,
      String status,
      Long salePrice,
      Long depositAmount,
      Long monthlyRentAmount,
      Long premiumAmount) {}

  public record OwnerOccupantRow(
      long propertyId,
      long linkId,
      long customerId,
      String customerName,
      String role,
      LocalDate startDate,
      LocalDate endDate,
      String phone) {}

  public record VisitRow(
      long scheduleItemId,
      long coordinationId,
      long customerId,
      String customerName,
      Instant scheduledStartAt,
      String result,
      Instant actualVisitedAt) {}

  public record ContractRow(
      long contractId,
      String dealType,
      String contractStatus,
      LocalDate signedDate,
      LocalDate leaseStartDate,
      LocalDate leaseEndDate) {}

  public record CoordinationRow(long coordinationId, String status, String customerName) {}

  public record DuplicateRow(
      long propertyId,
      String address,
      String addressDetail,
      String categoryName,
      String registrationStage) {}

  public List<ListRow> findListRows(long officeId, ListFilter filter, int limit, long offset) {
    Map<String, Object> params = new HashMap<>();
    String where = whereClause(officeId, filter, params);
    params.put("limit", limit);
    params.put("offset", offset);
    String sql =
        "SELECT "
            + LIST_COLUMNS
            + LIST_JOINS
            + where
            + " ORDER BY "
            + orderBy(filter)
            + " LIMIT :limit OFFSET :offset";
    return jdbcClient.sql(sql).params(params).query(this::mapListRow).list();
  }

  public record PropertyPage(List<ListRow> rows, long total) {}

  public List<ListRow> findVisibleRows(
      long officeId, long visibleTo, ListFilter filter, Seek seek, int limit, long offset) {
    Map<String, Object> params = new HashMap<>();
    String where = visibleWhere(officeId, visibleTo, filter, params);
    params.put("limit", limit);
    params.put("offset", offset);
    if (seek != null) {
      seek.bind(params);
    }
    return jdbcClient
        .sql(
            "SELECT "
                + LIST_COLUMNS
                + LIST_JOINS
                + where
                + (seek == null ? "" : seekPredicate(seek))
                + " ORDER BY "
                + (seek == null ? orderBy(filter) : seek.orderBy("p.id"))
                + " LIMIT :limit OFFSET :offset")
        .params(params)
        .query(this::mapListRow)
        .list();
  }

  public long countVisible(long officeId, long visibleTo, ListFilter filter, long limit) {
    Map<String, Object> params = new HashMap<>();
    String where = visibleWhere(officeId, visibleTo, filter, params);
    params.put("countProbe", limit + 1);
    return jdbcClient
        .sql(
            "SELECT count(*) FROM (SELECT 1 FROM property p"
                + where
                + " LIMIT :countProbe) bounded_hits")
        .params(params)
        .query(Long.class)
        .single();
  }

  private String visibleWhere(
      long officeId, long visibleTo, ListFilter filter, Map<String, Object> params) {
    RecordScopeSql.bind(params, officeId, visibleTo);
    String where =
        whereClause(officeId, filter.withoutKeyword(), params)
            + " AND p.id IN "
            + RecordScopeSql.visibleProperties();
    if (filter.keyword() == null) {
      return where;
    }
    params.put("keyword", "%" + escapeLike(filter.keyword().toLowerCase()) + "%");
    String unitKey = unitKey(filter.keyword());
    if (unitKey != null) {
      params.put("unitKeyword", unitKeyword(unitKey));
    }
    return where
        + " AND ("
        + propertyFieldKeywordMatches(
            "lower(p.name)", "lower(coalesce(p.address, ''))", unitKey != null)
        + " OR EXISTS (SELECT 1 FROM property_owner_occupant oo JOIN customer cu ON cu.id ="
        + " oo.customer_id WHERE oo.property_id = p.id AND oo.office_id = :officeId AND"
        + " lower(cu.name) LIKE :keyword ESCAPE '\\' AND "
        + RecordScopeSql.visibleCustomer("cu.id")
        + "))";
  }

  public List<ListRow> findSliceRows(long officeId, ListFilter filter, int limit, long offset) {
    Map<String, Object> params = new HashMap<>();
    String where = whereClause(officeId, filter, params);
    params.put("limit", limit);
    params.put("offset", offset);
    String order = orderBy(filter);
    if (offset == 0 && filter.unfiltered()) {
      return orderedWindow(where, order, params);
    }
    String sql =
        "WITH page AS MATERIALIZED (SELECT p.id FROM property p"
            + where
            + " ORDER BY "
            + order
            + " LIMIT :limit OFFSET :offset) SELECT "
            + LIST_COLUMNS
            + LIST_JOINS
            + " JOIN page ON page.id = p.id WHERE p.office_id = :officeId ORDER BY "
            + order;
    return jdbcClient.sql(sql).params(params).query(this::mapListRow).list();
  }

  public void useCustomPlans() {
    KeywordPageProbe.useCustomPlans(jdbcClient);
  }

  public void prepareJobCount(long timeoutMillis, String marker) {
    KeywordPageProbe.prepareExactCount(jdbcClient, timeoutMillis, marker);
  }

  public PropertyPage findKeywordPage(long officeId, ListFilter filter, int limit, long offset) {
    return keywordPage(officeId, filter, limit, offset, materializedPageLimit, true, null);
  }

  public PropertyPage findKeywordPageBounded(
      long officeId, ListFilter filter, int limit, long offset) {
    return findKeywordPageBounded(officeId, filter, limit, offset, materializedPageLimit);
  }

  public PropertyPage findKeywordPageBounded(
      long officeId, ListFilter filter, int limit, long offset, long probeLimit) {
    if (filter.keyword() != null
        && !filter.archived()
        && filter.attributesUnfiltered()
        && filter.sort() == null
        && limit > 0
        && offset >= 0
        && offset <= KEYWORD_SLICE_PREFIX_LIMIT - limit) {
      long total = countListBounded(officeId, filter, BoundedCount.MAX_LIMIT);
      if (total > BoundedCount.MAX_LIMIT) {
        return new PropertyPage(
            findLeadingKeywordRows(officeId, filter.keyword(), null, limit, offset), total);
      }
    }
    return keywordPage(officeId, filter, limit, offset, probeLimit, false, null);
  }

  public List<ListRow> findSeekRows(long officeId, ListFilter filter, int limit, Seek seek) {
    if (filter.keyword() != null) {
      return keywordPage(
              officeId,
              filter,
              limit,
              0,
              Math.min(materializedPageLimit, SLICE_MATERIALIZED_LIMIT),
              false,
              seek)
          .rows();
    }
    Map<String, Object> params = new HashMap<>();
    String where = whereClause(officeId, filter, params) + seekPredicate(seek);
    seek.bind(params);
    params.put("limit", limit);
    return orderedWindow(where, seek.orderBy("p.id"), params);
  }

  // 첫 쪽과 커서는 건너뛰는 행이 없다. 정렬 색인으로 읽은 매물을 기본키로 다시 찾지 않고
  // 요청한 수만큼만 잘라 분류와 담당자 이름을 붙인다.
  private List<ListRow> orderedWindow(String where, String order, Map<String, Object> params) {
    String sql =
        "SELECT "
            + LIST_COLUMNS
            + " FROM (SELECT "
            + PROPERTY_COLUMNS
            + " FROM property p"
            + where
            + " ORDER BY "
            + order
            + " LIMIT :limit) p"
            + LABEL_JOINS
            + " ORDER BY "
            + order;
    return jdbcClient.sql(sql).params(params).query(this::mapListRow).list();
  }

  private static String seekPredicate(Seek seek) {
    if (seek.position() == null || !"p.name".equals(seek.sort().column())) {
      return seek.predicate("p.id");
    }
    // 이름을 한 번 비교하고 같은 이름에서만 id를 비교한다. 이름 오름차순도 id는 내림차순이므로
    // 그때만 id 피연산자의 위치를 바꾼다. ORDER BY와 같은 원본 이름과 DB 정렬 규칙을 쓴다.
    boolean before = seek.position().before();
    if (seek.sort().descending()) {
      return before
          ? " AND (p.name, p.id) > (:seekValue, :seekId)"
          : " AND (p.name, p.id) < (:seekValue, :seekId)";
    }
    return before
        ? " AND (p.name, :seekId) < (:seekValue, p.id)"
        : " AND (p.name, :seekId) > (:seekValue, p.id)";
  }

  public List<ListRow> findKeywordSlice(long officeId, ListFilter filter, int limit, long offset) {
    if (filter.keyword() != null
        && !filter.archived()
        && filter.attributesUnfiltered()
        && filter.sort() == null
        && limit > 0
        && offset >= 0
        && offset <= KEYWORD_SLICE_PREFIX_LIMIT - limit) {
      return findLeadingKeywordRows(officeId, filter.keyword(), null, limit, offset);
    }
    return keywordPage(
            officeId,
            filter,
            limit,
            offset,
            Math.min(materializedPageLimit, SLICE_MATERIALIZED_LIMIT),
            false,
            null)
        .rows();
  }

  public List<ListRow> findUnitKeywordSlice(
      long officeId, String keyword, String unitPattern, int limit) {
    return findLeadingKeywordRows(officeId, keyword, unitPattern, limit, 0);
  }

  private List<ListRow> findLeadingKeywordRows(
      long officeId, String keyword, String unitPattern, int limit, long offset) {
    String unitKey = unitKey(keyword);
    boolean withoutDetail = unitKey == null && unitPattern == null;
    String directMatch =
        propertyFieldKeywordMatches(
            "lower(p.name)", "lower(coalesce(p.address, ''))", unitKey != null);
    if (unitPattern != null) {
      directMatch = "(" + directMatch + UNIT_BOUNDARY + ")";
    }
    String recentColumns =
        withoutDetail
            ? "p.id, p.updated_at, p.name, p.address, p.building_name"
            : "p.id, p.updated_at, p.name, p.address, p.building_name, p.address_detail";
    // 정렬 앞부분에 일치가 모자랄 때만 검사한다. 호실은 상세 주소 원본이 필요하다.
    String projectedPage = withoutDetail ? projectedKeywordPage() : "";
    // 앞부분만으로 쪽을 채우지 못하면 직접·관계 일치에서 각자 필요한 순위까지 합친다.
    // 직접 일치는 조건에 맞는 행부터 읽어, 희소 검색이 사무소 정렬 색인 전체를 읽지 않게 한다.
    var statement =
        jdbcClient
            .sql(
                """
                WITH recent AS MATERIALIZED (
                    SELECT %s
                    FROM property p
                    WHERE p.office_id = :officeId AND p.deleted_at IS NULL
                    ORDER BY p.updated_at DESC, p.id DESC LIMIT :prefix
                ), recent_page AS MATERIALIZED (
                    SELECT ARRAY(
                        SELECT p.id FROM recent p
                        WHERE %s OR %s OR (
                          (NOT :checkNames OR EXISTS (
                             SELECT 1 FROM customer cu WHERE cu.office_id = :officeId
                               AND lower(cu.name) LIKE :keyword ESCAPE '\\'))
                          AND EXISTS (
                            SELECT 1 FROM property_owner_occupant oo
                            WHERE oo.property_id = p.id AND oo.office_id = :officeId
                              AND (
                                EXISTS (SELECT 1 FROM customer cu
                                        WHERE cu.id = oo.customer_id AND cu.office_id = :officeId
                                          AND lower(cu.name) LIKE :keyword ESCAPE '\\')
                                OR EXISTS (SELECT 1 FROM customer_merge_log ml
                                           JOIN customer cu ON cu.id = ml.merged_customer_id
                                           WHERE ml.primary_customer_id = oo.customer_id
                                             AND cu.office_id = :officeId
                                             AND lower(cu.name) LIKE :keyword ESCAPE '\\')
                              )
                          )
                        )
                        ORDER BY p.updated_at DESC, p.id DESC LIMIT :limit OFFSET :offset
                    ) AS ids
                ), linked AS MATERIALIZED (
                    SELECT DISTINCT property_id FROM (%s) links
                ), page AS MATERIALIZED (
                    SELECT unnest(CASE WHEN cardinality(ids) = :limit THEN ids
                    %s
                    ELSE ARRAY(
                        SELECT hit.id FROM (
                            (SELECT matched.id, matched.updated_at FROM (
                                 SELECT p.id, p.updated_at FROM property p
                                 WHERE p.office_id = :officeId AND p.deleted_at IS NULL AND %s
                                 OFFSET 0
                             ) matched
                             ORDER BY matched.updated_at DESC, matched.id DESC LIMIT :matchRows)
                            UNION
                            (SELECT p.id, p.updated_at FROM property p
                             JOIN linked related
                               ON related.property_id = p.id
                             WHERE p.office_id = :officeId AND p.deleted_at IS NULL
                             ORDER BY p.updated_at DESC, p.id DESC LIMIT :matchRows)
                        ) hit
                        ORDER BY hit.updated_at DESC, hit.id DESC LIMIT :limit OFFSET :offset
                    ) END) AS id
                    FROM recent_page
                )
                SELECT
                """
                        .formatted(
                            recentColumns,
                            directMatch,
                            buildingMatches("p", unitPattern != null),
                            propertiesByCustomerOrBuilding(unitPattern != null),
                            projectedPage,
                            directMatch)
                    + LIST_COLUMNS
                    + LIST_JOINS
                    + " JOIN page ON page.id = p.id WHERE p.office_id = :officeId"
                    + " ORDER BY p.updated_at DESC, p.id DESC")
            .param("officeId", officeId)
            .param("keyword", "%" + escapeLike(keyword.toLowerCase()) + "%")
            .param("checkNames", NAME_TRIGRAM.matcher(keyword).find())
            .param("prefix", Math.min(KEYWORD_SLICE_PREFIX_LIMIT, offset + 2L * limit))
            .param("limit", limit)
            .param("offset", offset)
            .param("matchRows", offset + limit);
    if (unitKey != null) {
      statement = statement.param("unitKeyword", unitKeyword(unitKey));
    }
    if (unitPattern != null) {
      statement = statement.param("unitPattern", unitPattern);
    }
    return statement.query(this::mapListRow).list();
  }

  // 중소 사무소에서는 같은 트랜잭션에서 갱신하는 이름·주소 투영을 한 번 읽는다.
  // 연락처로 일치한 매물을 합친 뒤 원본 정렬을 적용하며, 건수는 경로 선택에만 쓴다.
  private static String projectedKeywordPage() {
    return """
    WHEN (SELECT active_count FROM property_active_count WHERE office_id = :officeId)
         <= 20000 THEN ARRAY(
        SELECT p.id
        FROM (
            SELECT r.id FROM property_exact_search_row r
            WHERE r.office_id = :officeId
              AND (r.name_folded LIKE :keyword ESCAPE '\\'
                   OR r.address_folded LIKE :keyword ESCAPE '\\')
            UNION
            SELECT property_id FROM linked
        ) hits
        CROSS JOIN LATERAL (
            SELECT id, updated_at FROM property
            WHERE office_id = :officeId AND id = hits.id AND deleted_at IS NULL
            OFFSET 0
        ) p
        ORDER BY p.updated_at DESC, p.id DESC LIMIT :limit OFFSET :offset
    )
    """;
  }

  private PropertyPage keywordPage(
      long officeId,
      ListFilter filter,
      int limit,
      long offset,
      long materializedLimit,
      boolean exactTotal,
      Seek seek) {
    Map<String, Object> params = new HashMap<>();
    String where = whereClause(officeId, filter, params);
    params.put("limit", limit);
    params.put("offset", offset);
    params.put("probe", materializedLimit + 1);
    String order = seek == null ? orderBy(filter) : seek.orderBy("p.id");
    String seekAnd = seek == null ? "" : seekPredicate(seek);
    if (seek != null) {
      seek.bind(params);
    }
    // 일치 행이 상한 이하면 한 번의 조회로 총건수와 쪽을 얻고, 넘으면 총건수와 정렬 색인 조회로 나눈다.
    KeywordPageProbe probe =
        jdbcClient
            .sql(
                "WITH hits AS MATERIALIZED (SELECT "
                    + KeywordPageProbe.sortColumns("p", filter.sort())
                    + " FROM property p"
                    + where
                    + seekAnd
                    + " LIMIT :probe), page AS (SELECT p.id FROM hits p"
                    + " ORDER BY "
                    + order
                    + " LIMIT :limit OFFSET :offset) SELECT (SELECT count(*) FROM hits) AS total,"
                    + " ARRAY(SELECT id FROM page) AS ids")
            .params(params)
            .query((rs, rowNum) -> KeywordPageProbe.read(rs))
            .single();
    long total = probe.total();
    List<Long> ids = probe.ids();
    if (total > materializedLimit) {
      if (exactTotal) {
        total = countMatches(where, params);
        if (total == 0 || offset >= total) {
          return new PropertyPage(List.of(), total);
        }
      }
      ids =
          jdbcClient
              .sql(
                  "SELECT p.id FROM property p"
                      + where
                      + seekAnd
                      + " ORDER BY "
                      + order
                      + " LIMIT :limit OFFSET :offset")
              .params(params)
              .query(Long.class)
              .list();
    }
    if (ids.isEmpty()) {
      return new PropertyPage(List.of(), total);
    }
    List<ListRow> rows =
        jdbcClient
            .sql(
                "SELECT "
                    + LIST_COLUMNS
                    + LIST_JOINS
                    + " WHERE p.office_id = :officeId AND p.id IN (:ids) ORDER BY "
                    + order)
            .param("officeId", officeId)
            .param("ids", ids)
            .query(this::mapListRow)
            .list();
    return new PropertyPage(rows, total);
  }

  private long countMatches(String where, Map<String, Object> params) {
    Long count =
        jdbcClient
            .sql("SELECT count(*) FROM property p" + where)
            .params(params)
            .query(Long.class)
            .single();
    return count == null ? 0 : count;
  }

  private static String orderBy(ListFilter filter) {
    return filter.sort() == null ? "p.updated_at DESC, p.id DESC" : filter.sort().orderBy("p.id");
  }

  public long countList(long officeId, ListFilter filter) {
    if (filter.unfiltered() && !filter.archived()) {
      return jdbcClient
          .sql(
              "SELECT coalesce((SELECT active_count FROM property_active_count"
                  + " WHERE office_id = :officeId), 0)")
          .param("officeId", officeId)
          .query(Long.class)
          .single();
    }
    Map<String, Object> params = new HashMap<>();
    String where = whereClause(officeId, filter, params);
    if (filter.keyword() == null || filter.archived() || !filter.attributesUnfiltered()) {
      return countMatches(where, params);
    }

    if (params.containsKey("unitKeyword")) {
      return jdbcClient
          .sql(
              """
              SELECT count(*) FROM (
                  SELECT p.id FROM property p
                  WHERE p.office_id = :officeId AND p.deleted_at IS NULL
                    AND %s
                  UNION
                  SELECT p.id FROM property p
                  WHERE p.office_id = :officeId AND p.deleted_at IS NULL
                    AND p.id IN (%s)
              ) matched
              """
                  .formatted(
                      propertyFieldKeywordMatches(
                          "lower(p.name)", "lower(coalesce(p.address, ''))", true),
                      propertiesByCustomerOrBuilding(false)))
          .params(params)
          .query(Long.class)
          .single();
    }

    // 사무소 양쪽에 고루 일치할 때만 사본을 스캔한다. 직접 일치하지 않은 매물만 고객 관계로 보정한다.
    String directMatch = propertyFieldKeywordMatches("p.name_folded", "p.address_folded", false);
    return jdbcClient
        .sql(
            """
            WITH samples AS (
                (SELECT 0 AS side, name_folded, address_folded FROM property_exact_search_row
                 WHERE office_id BETWEEN :officeId AND :officeId
                 ORDER BY office_id, id LIMIT 128)
                UNION ALL
                (SELECT 1 AS side, name_folded, address_folded FROM property_exact_search_row
                 WHERE office_id BETWEEN :officeId AND :officeId
                 ORDER BY office_id DESC, id DESC LIMIT 128)
            )
            SELECT CASE WHEN (
                SELECT count(*) FILTER (WHERE side = 0) >= 32
                   AND count(*) FILTER (WHERE side = 1) >= 32
                FROM samples
                WHERE name_folded LIKE :keyword ESCAPE '\\' OR address_folded LIKE :keyword ESCAPE '\\'
            ) THEN (
                SELECT direct.direct_count + CASE WHEN direct.direct_count = direct.all_count THEN 0 ELSE (
                    SELECT count(*)
                    FROM (SELECT DISTINCT property_id FROM (%s) links) related
                    JOIN property_exact_search_row p ON p.id = related.property_id
                    WHERE p.office_id = :officeId AND NOT %s
                ) END
                FROM (
                    SELECT count(*) AS all_count, count(*) FILTER (WHERE %s) AS direct_count
                    FROM property_exact_search_row p
                    WHERE p.office_id = :officeId
                ) direct
            ) ELSE (
                SELECT count(*) FROM (
                    SELECT p.id FROM property p
                    WHERE p.office_id = :officeId AND p.deleted_at IS NULL
                      AND %s
                    UNION
                    SELECT p.id FROM property p
                    WHERE p.office_id = :officeId AND p.deleted_at IS NULL
                      AND p.id IN (%s)
                ) matched
            ) END
            """
                .formatted(
                    propertiesByCustomerOrBuilding(false),
                    directMatch,
                    directMatch,
                    propertyFieldKeywordMatches(
                        "lower(p.name)", "lower(coalesce(p.address, ''))", false),
                    propertiesByCustomerOrBuilding(false)))
        .params(params)
        .query(Long.class)
        .single();
  }

  public long countListBounded(long officeId, ListFilter filter, long limit) {
    Map<String, Object> params = new HashMap<>();
    String where = whereClause(officeId, filter, params);
    params.put("countProbe", limit + 1);
    String sql =
        "SELECT count(*) FROM (SELECT 1 FROM property p"
            + where
            + " LIMIT :countProbe) bounded_hits";
    if (filter.keyword() != null
        && !filter.archived()
        && filter.attributesUnfiltered()
        && !params.containsKey("unitKeyword")) {
      sql = boundedKeywordCount(sql);
    }
    Long count = jdbcClient.sql(sql).params(params).query(Long.class).single();
    return count == null ? 0 : count;
  }

  // 활성 매물 수는 경로 선택에만 쓴다. 이름·주소에서 상한보다 한 건 더 확인해야
  // 원본 조회를 생략한다. 첫 불일치부터는 건물명과 고객 관계까지 포함해 원래 조건으로 센다.
  private static String boundedKeywordCount(String fallback) {
    return """
    WITH probe AS MATERIALIZED (
        SELECT %s AS hit
        FROM property_exact_search_row p
        WHERE p.office_id = :officeId
          AND (SELECT active_count FROM property_active_count
               WHERE office_id = :officeId) >= :countProbe
        LIMIT :countProbe
    )
    SELECT coalesce(
        CASE WHEN NOT EXISTS (SELECT 1 FROM probe WHERE NOT hit)
             THEN (SELECT count(*) FROM probe HAVING count(*) = :countProbe) END,
        (%s))
    """
        .formatted(
            propertyFieldKeywordMatches("p.name_folded", "p.address_folded", false), fallback);
  }

  public List<VersionedId> findTargets(long officeId, ListFilter filter, int limit) {
    Map<String, Object> params = new HashMap<>();
    String where = whereClause(officeId, filter, params);
    params.put("limit", limit);
    return jdbcClient
        .sql(
            "WITH hits AS MATERIALIZED (SELECT p.id, p.version FROM property p"
                + where
                + " LIMIT :limit) SELECT id, version FROM hits ORDER BY id")
        .params(params)
        .query((rs, rowNum) -> new VersionedId(rs.getLong(1), rs.getLong(2)))
        .list();
  }

  private String whereClause(long officeId, ListFilter filter, Map<String, Object> params) {
    StringBuilder where = new StringBuilder(" WHERE p.office_id = :officeId");
    params.put("officeId", officeId);
    where.append(filter.archived() ? " AND p.deleted_at IS NOT NULL" : " AND p.deleted_at IS NULL");
    if (filter.keyword() != null) {
      params.put("keyword", "%" + escapeLike(filter.keyword().toLowerCase()) + "%");
      String unitKey = unitKey(filter.keyword());
      if (unitKey != null) {
        params.put("unitKeyword", unitKeyword(unitKey));
      }
      where
          .append(" AND ")
          .append(
              keywordMatches("lower(p.name)", "lower(coalesce(p.address, ''))", unitKey != null));
    }
    if (filter.categoryId() != null) {
      params.put("categoryId", filter.categoryId());
      where.append(" AND p.category_id = :categoryId");
    }
    if (filter.managingMembershipId() != null) {
      params.put("managingMembershipId", filter.managingMembershipId());
      where.append(" AND p.managing_membership_id = :managingMembershipId");
    }
    if (filter.registrationStage() != null) {
      params.put("registrationStage", filter.registrationStage().name());
      where.append(" AND p.registration_stage = :registrationStage");
    }
    if (filter.areaType() != null) {
      String column = areaColumn(filter.areaType());
      if (filter.areaMin() != null) {
        params.put("areaMin", filter.areaMin());
        where.append(" AND p.").append(column).append(" >= :areaMin");
      }
      if (filter.areaMax() != null) {
        params.put("areaMax", filter.areaMax());
        where.append(" AND p.").append(column).append(" <= :areaMax");
      }
    }
    if (filter.manualSearch() != null) {
      appendManualSearch(where, filter.manualSearch(), params);
    }
    if (filter.manualSearch() != null && filter.manualSearch().visit()) {
      where
          .append(" AND p.registration_stage = 'ACTIVE' AND NOT ")
          .append(PropertyOfferRepository.CLOSED_LISTING);
    }
    if (filter.dealStatus() != null) {
      where.append(dealStatusClause(filter, params));
    }
    if ((filter.manualSearch() != null && !filter.manualSearch().visit())
        || (filter.dealType() != null && filter.dealStatus() == null)) {
      where
          .append(" AND EXISTS (SELECT 1 FROM property_offer o WHERE o.property_id = p.id")
          .append(offerConditions(filter, params))
          .append(')');
    }
    return where.toString();
  }

  private static String keywordMatches(String nameKey, String addressKey, boolean unit) {
    return "("
        + propertyFieldKeywordMatches(nameKey, addressKey, unit)
        + " OR lower(p.building_name) LIKE :keyword ESCAPE '\\'"
        + " OR p.id = ANY(ARRAY("
        + propertiesByCustomer()
        + ")))";
  }

  static String propertyFieldKeywordMatches(String nameKey, String addressKey, boolean unit) {
    if (unit) {
      return ("(%s LIKE :keyword ESCAPE '\\' OR %s LIKE :keyword ESCAPE '\\'"
              + " OR %s LIKE :unitKeyword ESCAPE '\\')")
          .formatted(nameKey, addressKey, ADDRESS_DETAIL_KEY);
    }
    return "(%s LIKE :keyword ESCAPE '\\' OR %s LIKE :keyword ESCAPE '\\')"
        .formatted(nameKey, addressKey);
  }

  static String unitKey(String keyword) {
    if (keyword == null || !hasUnitTerm(keyword)) {
      return null;
    }
    String key = withoutWhitespace(keyword).toLowerCase();
    return key.codePointCount(0, key.length()) < UNIT_KEY_MIN_LENGTH ? null : key;
  }

  private static boolean hasUnitTerm(String keyword) {
    boolean afterDigit = false;
    for (int i = 0; i < keyword.length(); i++) {
      char c = keyword.charAt(i);
      if (c >= '0' && c <= '9') {
        afterDigit = true;
      } else if (!isAsciiWhitespace(c)) {
        if (afterDigit && (c == '동' || c == '호' || c == '층')) {
          return true;
        }
        afterDigit = false;
      }
    }
    return false;
  }

  private static String withoutWhitespace(String keyword) {
    StringBuilder builder = new StringBuilder(keyword.length());
    for (int i = 0; i < keyword.length(); i++) {
      char c = keyword.charAt(i);
      if (!isAsciiWhitespace(c)) {
        builder.append(c);
      }
    }
    return builder.toString();
  }

  private static boolean isAsciiWhitespace(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
  }

  private static String unitKeyword(String unitKey) {
    return "%" + escapeLike(unitKey) + "%";
  }

  private static String buildingMatches(String property, boolean unit) {
    String building = property + ".building_name";
    String named = "lower(" + building + ") LIKE :keyword ESCAPE '\\'";
    return unit ? "(" + named + " AND " + UnitSpelling.matches(building) + ")" : named;
  }

  private static String propertiesByCustomerOrBuilding(boolean unit) {
    return propertiesByCustomer()
        + """
           UNION ALL
           SELECT named.id FROM property named
           WHERE named.office_id = :officeId AND named.building_name IS NOT NULL
             AND %s
        """
            .formatted(buildingMatches("named", unit));
  }

  private static String propertiesByCustomer() {
    return """
       WITH matching_names AS MATERIALIZED (
         SELECT cu.id FROM customer cu
         WHERE cu.office_id = :officeId AND lower(cu.name) LIKE :keyword ESCAPE '\\'
       )
       SELECT link.property_id
       FROM (
         SELECT id FROM matching_names
         UNION
         SELECT ml.primary_customer_id
         FROM matching_names mc
         JOIN customer_merge_log ml ON ml.merged_customer_id = mc.id
       ) matched_customer
       CROSS JOIN LATERAL (
         SELECT oo.property_id FROM property_owner_occupant oo
         WHERE oo.office_id = :officeId AND oo.customer_id = matched_customer.id
         OFFSET 0
       ) link
    """;
  }

  private static void appendManualSearch(
      StringBuilder where, ManualSearch search, Map<String, Object> params) {
    if (!search.regionPatterns().isEmpty()) {
      params.put("regionPatterns", search.regionPatterns());
      where.append(
          " AND btrim(regexp_replace(p.address, '[[:space:]]+', ' ', 'g'))"
              + " LIKE ANY (ARRAY[:regionPatterns])");
    }
    if (search.moveInBy() != null) {
      params.put("moveInBy", search.moveInBy());
      where.append(" AND NOT p.move_in_negotiable AND p.move_in_date <= :moveInBy");
    } else if (search.moveInType() != null) {
      where.append(
          switch (search.moveInType()) {
            case FIXED -> " AND NOT p.move_in_negotiable AND p.move_in_date IS NOT NULL";
            case NEGOTIABLE -> " AND p.move_in_negotiable";
            case UNKNOWN -> " AND NOT p.move_in_negotiable AND p.move_in_date IS NULL";
          });
    }
  }

  private static String dealStatusClause(ListFilter filter, Map<String, Object> params) {
    String offer = " EXISTS (SELECT 1 FROM property_offer o WHERE o.property_id = p.id";
    String priced = dealConditions("o", filter, params);
    if (filter.dealStatus().open()) {
      return " AND"
          + offer
          + " AND o.status = '"
          + filter.dealStatus()
          + "'"
          + NOT_SIGNED_OFFER
          + priced
          + ")";
    }
    String type = filter.dealType() == null ? "" : " AND o.deal_type = :dealType";
    String signed =
        " EXISTS (SELECT 1 FROM contract signed WHERE signed.office_id = :officeId"
            + " AND signed.property_id = p.id AND signed.contract_status = 'SIGNED'"
            + " AND signed.duplicate_excluded_at IS NULL";
    String signedType = filter.dealType() == null ? "" : " AND signed.deal_type = :dealType";
    String closed = " AND NOT" + offer + " AND " + OPEN_OFFER + type + ")";
    if (filter.dealStatus() == DealStatus.WITHDRAWN) {
      return closed
          + " AND NOT"
          + signed
          + signedType
          + ")"
          + " AND NOT"
          + offer
          + " AND o.status = 'COMPLETED'"
          + type
          + ") AND"
          + offer
          + " AND o.status = 'WITHDRAWN'"
          + priced
          + ")";
    }
    return closed
        + " AND ("
        + signed
        + dealConditions("signed", filter, params)
        + ") OR"
        + offer
        + " AND o.status = 'COMPLETED'"
        + priced
        + ") AND NOT"
        + signed
        + signedType
        + "))";
  }

  private static String offerConditions(ListFilter filter, Map<String, Object> params) {
    return " AND o.status IN "
        + ACTIVE_OFFER_STATUSES
        + (filter.manualSearch() == null ? "" : NOT_SIGNED_OFFER)
        + dealConditions("o", filter, params);
  }

  private static String dealConditions(String deal, ListFilter filter, Map<String, Object> params) {
    var conditions = new StringBuilder();
    if (filter.dealType() != null) {
      params.put("dealType", filter.dealType().name());
      conditions.append(" AND ").append(deal).append(".deal_type = :dealType");
      String price = deal + "." + priceColumn(filter.dealType());
      if (filter.priceMin() != null) {
        params.put("priceMin", filter.priceMin());
        conditions.append(" AND ").append(price).append(" >= :priceMin");
      }
      if (filter.priceMax() != null) {
        params.put("priceMax", filter.priceMax());
        conditions.append(" AND ").append(price).append(" <= :priceMax");
      }
    }
    return conditions.toString();
  }

  private static String areaColumn(AreaType areaType) {
    return switch (areaType) {
      case EXCLUSIVE -> "exclusive_area_sqm";
      case COMMON -> "common_area_sqm";
      case SUPPLY -> "supply_area_sqm";
      case LAND -> "land_area_sqm";
      case GROSS_FLOOR -> "gross_floor_area_sqm";
    };
  }

  private static String priceColumn(DealType dealType) {
    return switch (dealType) {
      case SALE -> "sale_price";
      case JEONSE -> "deposit_amount";
      case MONTHLY -> "monthly_rent_amount";
    };
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  private ListRow mapListRow(ResultSet rs, int rowNum) throws SQLException {
    return new ListRow(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getString("name"),
        rs.getString("address"),
        rs.getString("address_detail"),
        rs.getString("building_name"),
        rs.getLong("category_id"),
        rs.getString("category_name"),
        rs.getString("registration_stage"),
        (Long) rs.getObject("managing_membership_id"),
        rs.getString("manager_name"),
        rs.getBoolean("manager_withdrawn"),
        (Integer) rs.getObject("withdrawn_alias_no"),
        rs.getString("occupancy_status"),
        rs.getObject("reference_lease_end_date", LocalDate.class),
        rs.getString("reference_lease_end_source"),
        rs.getString("memo"),
        rs.getObject("created_at", java.time.OffsetDateTime.class).toInstant(),
        rs.getObject("updated_at", java.time.OffsetDateTime.class).toInstant(),
        rs.getLong("version"),
        rs.getBigDecimal("exclusive_area_sqm"),
        rs.getBigDecimal("common_area_sqm"),
        rs.getBigDecimal("supply_area_sqm"),
        rs.getBigDecimal("land_area_sqm"),
        rs.getBigDecimal("gross_floor_area_sqm"));
  }

  public Map<Long, CoverPhotoRow> findCoverPhotos(Collection<Long> propertyIds) {
    if (propertyIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, CoverPhotoRow> covers = new HashMap<>();
    jdbcClient
        .sql(
            "SELECT DISTINCT ON (property_id) property_id, id FROM property_photo"
                + " WHERE property_id IN (:ids) ORDER BY property_id, sort_order, id")
        .param("ids", propertyIds)
        .query((rs, i) -> new CoverPhotoRow(rs.getLong("property_id"), rs.getLong("id")))
        .list()
        .forEach(row -> covers.put(row.propertyId(), row));
    return covers;
  }

  public Map<Long, List<OfferRow>> findActiveOffers(Collection<Long> propertyIds) {
    return groupOffers(propertyIds, " AND o.status IN " + ACTIVE_OFFER_STATUSES, Map.of());
  }

  public Map<Long, List<OfferRow>> findMatchingOffers(
      long officeId, Collection<Long> propertyIds, ListFilter filter) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    return groupOffers(propertyIds, offerConditions(filter, params), params);
  }

  public Map<Long, List<OfferRow>> findOffers(Collection<Long> propertyIds) {
    return groupOffers(propertyIds, "", Map.of());
  }

  private Map<Long, List<OfferRow>> groupOffers(
      Collection<Long> propertyIds, String extra, Map<String, Object> params) {
    Map<Long, List<OfferRow>> grouped = new LinkedHashMap<>();
    if (propertyIds.isEmpty()) {
      return grouped;
    }
    jdbcClient
        .sql(
            "SELECT property_id, id, deal_type, status, sale_price, deposit_amount,"
                + " monthly_rent_amount, premium_amount FROM property_offer o WHERE property_id IN"
                + " (:ids)"
                + extra
                + " ORDER BY id")
        .param("ids", propertyIds)
        .params(params)
        .query(
            (rs, rowNum) ->
                new OfferRow(
                    rs.getLong("property_id"),
                    rs.getLong("id"),
                    rs.getString("deal_type"),
                    rs.getString("status"),
                    (Long) rs.getObject("sale_price"),
                    (Long) rs.getObject("deposit_amount"),
                    (Long) rs.getObject("monthly_rent_amount"),
                    (Long) rs.getObject("premium_amount")))
        .list()
        .forEach(
            row -> grouped.computeIfAbsent(row.propertyId(), key -> new ArrayList<>()).add(row));
    return grouped;
  }

  public Map<Long, List<String>> findCurrentPartyNames(
      Collection<Long> propertyIds, String role, LocalDate today) {
    return findCurrentPartyNames(propertyIds, role, today, 0, null);
  }

  public Map<Long, List<String>> findCurrentPartyNames(
      Collection<Long> propertyIds, String role, LocalDate today, long officeId, Long visibleTo) {
    Map<String, Object> params = new HashMap<>();
    if (visibleTo != null) {
      RecordScopeSql.bind(params, officeId, visibleTo);
    }
    Map<Long, List<String>> grouped = new HashMap<>();
    if (propertyIds.isEmpty()) {
      return grouped;
    }
    jdbcClient
        .sql(
            "SELECT oo.property_id, "
                + RecordScopeSql.customerName("cu.name", "cu.id", visibleTo)
                + " AS name FROM property_owner_occupant oo"
                + " JOIN customer cu ON cu.id = oo.customer_id AND cu.office_id = oo.office_id"
                + " WHERE oo.property_id IN (:ids) AND oo.role = :role AND oo.start_date <= :today"
                + " AND (oo.end_date IS NULL OR oo.end_date >= :today)"
                + " ORDER BY oo.start_date DESC, oo.id")
        .param("ids", propertyIds)
        .param("role", role)
        .param("today", today)
        .params(params)
        .query((rs, rowNum) -> Map.entry(rs.getLong(1), rs.getString(2)))
        .list()
        .forEach(
            entry ->
                grouped
                    .computeIfAbsent(entry.getKey(), key -> new ArrayList<>())
                    .add(entry.getValue()));
    return grouped;
  }

  public Map<Long, LocalDate> findContractLeaseEnds(Collection<Long> propertyIds) {
    Map<Long, LocalDate> ends = new HashMap<>();
    if (propertyIds.isEmpty()) {
      return ends;
    }
    jdbcClient
        .sql(
            "SELECT property_id, max(lease_end_date) AS lease_end_date FROM contract"
                + " WHERE property_id IN (:ids) AND contract_status = 'SIGNED'"
                + " AND deal_type <> 'SALE' AND lease_end_date IS NOT NULL GROUP BY property_id")
        .param("ids", propertyIds)
        .query((rs, rowNum) -> Map.entry(rs.getLong(1), rs.getObject(2, LocalDate.class)))
        .list()
        .forEach(entry -> ends.put(entry.getKey(), entry.getValue()));
    return ends;
  }

  public List<OwnerOccupantRow> findOwnerOccupants(long propertyId) {
    return jdbcClient
        .sql(
            "SELECT oo.property_id, oo.id, oo.customer_id, cu.name, oo.role, oo.start_date,"
                + " oo.end_date, cu.phone FROM property_owner_occupant oo"
                + " JOIN customer cu ON cu.id = oo.customer_id WHERE oo.property_id = :propertyId"
                + " ORDER BY oo.start_date DESC, oo.id DESC")
        .param("propertyId", propertyId)
        .query(
            (rs, rowNum) ->
                new OwnerOccupantRow(
                    rs.getLong(1),
                    rs.getLong(2),
                    rs.getLong(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getObject(6, LocalDate.class),
                    rs.getObject(7, LocalDate.class),
                    rs.getString(8)))
        .list();
  }

  public List<VisitRow> findVisits(long officeId, long propertyId) {
    return jdbcClient
        .sql(
            "SELECT s.id, s.coordination_id, vc.customer_id, cu.name, s.scheduled_start_at,"
                + " s.result, s.actual_visited_at FROM visit_schedule_item s"
                + " JOIN visit_candidate_property cp ON cp.id = s.candidate_property_id"
                + " JOIN visit_coordination vc ON vc.id = s.coordination_id"
                + " JOIN customer cu ON cu.id = vc.customer_id"
                + " WHERE cp.property_id = :propertyId AND vc.office_id = :officeId"
                + " AND s.result <> 'SCHEDULED'"
                + " ORDER BY s.scheduled_start_at DESC NULLS LAST, s.id DESC")
        .param("propertyId", propertyId)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) ->
                new VisitRow(
                    rs.getLong(1),
                    rs.getLong(2),
                    rs.getLong(3),
                    rs.getString(4),
                    instant(rs, 5),
                    rs.getString(6),
                    instant(rs, 7)))
        .list();
  }

  public List<ContractRow> findContracts(long officeId, long propertyId) {
    return jdbcClient
        .sql(
            "SELECT id, deal_type, contract_status, signed_date, lease_start_date,"
                + " lease_end_date FROM contract WHERE property_id = :propertyId"
                + " AND office_id = :officeId ORDER BY updated_at DESC, id DESC")
        .param("propertyId", propertyId)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) ->
                new ContractRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getObject(4, LocalDate.class),
                    rs.getObject(5, LocalDate.class),
                    rs.getObject(6, LocalDate.class)))
        .list();
  }

  public List<CoordinationRow> findActiveCoordinations(long officeId, long propertyId) {
    return jdbcClient
        .sql(
            "SELECT vc.id, vc.status, coalesce(cu.name, '') FROM visit_candidate_property cp"
                + " JOIN visit_coordination vc ON vc.id = cp.coordination_id"
                + " LEFT JOIN customer cu ON cu.id = vc.customer_id AND cu.office_id = vc.office_id"
                + " WHERE cp.property_id = :propertyId AND vc.office_id = :officeId"
                + " AND vc.status NOT IN ('VISIT_COMPLETED','VISIT_INCOMPLETE','CANCELLED')"
                + " ORDER BY vc.id")
        .param("propertyId", propertyId)
        .param("officeId", officeId)
        .query((rs, rowNum) -> new CoordinationRow(rs.getLong(1), rs.getString(2), rs.getString(3)))
        .list();
  }

  public List<DuplicateRow> findDuplicates(
      long officeId,
      String address,
      String addressDetail,
      Long excludePropertyId,
      boolean exactDetail) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("address", normalize(address));
    StringBuilder sql =
        new StringBuilder(
            "SELECT p.id, p.address, p.address_detail, c.name, p.registration_stage"
                + " FROM property p JOIN property_category c ON c.id = p.category_id"
                + " WHERE p.office_id = :officeId AND p.deleted_at IS NULL"
                + " AND lower(regexp_replace(coalesce(p.address, ''), '\\s+', '', 'g'))"
                + " = :address");
    if (exactDetail || (addressDetail != null && !addressDetail.isBlank())) {
      params.put("detail", normalize(addressDetail));
      sql.append(
          " AND lower(regexp_replace(coalesce(p.address_detail, ''), '\\s+', '', 'g'))"
              + " = :detail");
    }
    if (excludePropertyId != null) {
      params.put("excludeId", excludePropertyId);
      sql.append(" AND p.id <> :excludeId");
    }
    sql.append(" ORDER BY p.id");
    return jdbcClient
        .sql(sql.toString())
        .params(params)
        .query(
            (rs, rowNum) ->
                new DuplicateRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5)))
        .list();
  }

  public static String normalize(String value) {
    return value == null ? "" : value.replaceAll("\\s+", "").toLowerCase();
  }

  private static Instant instant(ResultSet rs, int column) throws SQLException {
    java.time.OffsetDateTime value = rs.getObject(column, java.time.OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }
}
