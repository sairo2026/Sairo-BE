package com.sairo.be.domain.customer.repository;

import com.sairo.be.global.support.BoundedCount;
import com.sairo.be.global.support.KeywordPageProbe;
import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.RecentRecords;
import com.sairo.be.global.support.Seek;
import com.sairo.be.global.support.SharedTaskVisibility;
import com.sairo.be.global.support.VersionedId;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class CustomerReadRepository {

  private static final String MERGE_CLOSURE =
      "WITH RECURSIVE closure(root_id, member_id) AS (SELECT DISTINCT l.primary_customer_id,"
          + " l.primary_customer_id FROM customer_merge_log l WHERE l.office_id = :officeId AND"
          + " NOT EXISTS (SELECT 1 FROM customer_merge_log p WHERE p.merged_customer_id ="
          + " l.primary_customer_id) UNION ALL"
          + " SELECT cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON"
          + " l.primary_customer_id = cl.member_id JOIN customer member ON member.id ="
          + " l.merged_customer_id AND member.office_id = :officeId) ";

  private static final String CLOSURE_OF_IDS =
      "WITH RECURSIVE closure(root_id, member_id) AS (SELECT c.id, c.id FROM customer c WHERE"
          + " c.id IN (:ids) AND c.office_id = :officeId AND NOT EXISTS (SELECT 1 FROM"
          + " customer_merge_log l WHERE l.merged_customer_id = c.id) UNION ALL SELECT"
          + " cl.root_id, l.merged_customer_id FROM closure cl JOIN customer_merge_log l ON"
          + " l.primary_customer_id = cl.member_id JOIN customer member ON member.id ="
          + " l.merged_customer_id AND member.office_id = :officeId) ";

  private static final long MATERIALIZED_PAGE_LIMIT = 50_000;

  // OTHER 판정은 역할이 있는 병합 멤버에서 위로 찾아간다. 다른 사무소를 경유한 이력은 그 지점에서 끊는다.
  private static final String OTHER_ROLE_CLOSURE =
      """
      WITH RECURSIVE role_ancestors(customer_id) AS (
        SELECT l.primary_customer_id
        FROM customer_merge_log l
        WHERE l.office_id = :officeId AND l.merged_office_id = :officeId AND l.merged_role_relation
        UNION
        SELECT l.primary_customer_id FROM role_ancestors a
        JOIN customer_merge_log l ON l.merged_customer_id = a.customer_id
          AND l.office_id = :officeId
      ), merged_role_roots AS MATERIALIZED (
        SELECT a.customer_id AS root_id FROM role_ancestors a
        WHERE NOT EXISTS (
          SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = a.customer_id
        )
      ), merged_ids AS MATERIALIZED (SELECT merged_customer_id FROM customer_merge_log)
      """;
  private static final String OTHER_MERGED_ROOT_EXCLUSION =
      " AND NOT EXISTS (SELECT 1 FROM merged_role_roots r WHERE r.root_id = c.id)";

  private static final String VISIBLE_NAME_HITS =
      """
      SELECT r.id FROM customer_exact_search_row r
      WHERE r.office_id = :officeId AND NOT r.archived AND NOT r.merged_member
        AND r.name_folded LIKE :kw ESCAPE '\\'
      """;

  private final JdbcClient jdbcClient;
  private static final long SLICE_MATERIALIZED_LIMIT = 5_000;
  private static final long NARROW_OTHER_LIMIT = 20_000;
  private static final String NARROW_OTHER = "narrowOther";
  private static final long SMALL_OFFICE_LIMIT = 20_000;
  private static final String SMALL_OFFICE = "smallOffice";
  private static final long SORT_FALLBACK_LIMIT = 100_000;
  private static final int MAX_PHONE_DIGITS = 30;
  private static final String NORMALIZED_PHONE_CLAUSE =
      " OR regexp_replace(coalesce(%s.phone, ''), '\\D', '', 'g') LIKE :kwDigits"
          + " OR regexp_replace(coalesce(%s.secondary_phone, ''), '\\D', '', 'g') LIKE :kwDigits";

  private static final long PREFIX_BUDGET = 2_000;
  private static final long PREFIX_FIRST_STAGE = 500;

  private final long materializedPageLimit;
  private final long narrowOtherLimit;
  private final long smallOfficeLimit;
  private final long prefixBudget;
  private final long sortFallbackLimit;

  @Autowired
  public CustomerReadRepository(JdbcClient jdbcClient, Environment environment) {
    this(
        jdbcClient,
        MATERIALIZED_PAGE_LIMIT,
        NARROW_OTHER_LIMIT,
        SMALL_OFFICE_LIMIT,
        environment.getProperty("sairo.customer.keyword-prefix-budget", Long.class, PREFIX_BUDGET));
  }

  public CustomerReadRepository(JdbcClient jdbcClient) {
    this(jdbcClient, MATERIALIZED_PAGE_LIMIT);
  }

  CustomerReadRepository(JdbcClient jdbcClient, long materializedPageLimit) {
    this(jdbcClient, materializedPageLimit, NARROW_OTHER_LIMIT);
  }

  CustomerReadRepository(JdbcClient jdbcClient, long materializedPageLimit, long narrowOtherLimit) {
    this(jdbcClient, materializedPageLimit, narrowOtherLimit, SMALL_OFFICE_LIMIT);
  }

  CustomerReadRepository(
      JdbcClient jdbcClient,
      long materializedPageLimit,
      long narrowOtherLimit,
      long smallOfficeLimit) {
    this(jdbcClient, materializedPageLimit, narrowOtherLimit, smallOfficeLimit, PREFIX_BUDGET);
  }

  CustomerReadRepository(
      JdbcClient jdbcClient,
      long materializedPageLimit,
      long narrowOtherLimit,
      long smallOfficeLimit,
      long prefixBudget) {
    this(
        jdbcClient,
        materializedPageLimit,
        narrowOtherLimit,
        smallOfficeLimit,
        prefixBudget,
        SORT_FALLBACK_LIMIT);
  }

  CustomerReadRepository(
      JdbcClient jdbcClient,
      long materializedPageLimit,
      long narrowOtherLimit,
      long smallOfficeLimit,
      long prefixBudget,
      long sortFallbackLimit) {
    this.sortFallbackLimit = sortFallbackLimit;
    this.jdbcClient = jdbcClient;
    this.materializedPageLimit = materializedPageLimit;
    this.narrowOtherLimit = narrowOtherLimit;
    this.smallOfficeLimit = smallOfficeLimit;
    this.prefixBudget = prefixBudget;
  }

  private static boolean otherRole(ListFilter filter) {
    String role = filter.role();
    return role != null
        && !role.equals("DEMAND")
        && !role.equals("OWNER")
        && !role.equals("OCCUPANT");
  }

  // 키워드 조회는 사무소 전체 병합 묶음을 펼치지 않고, 키워드에 맞는 병합된 고객에서 위로 올라가 대표 고객을 찾는다.
  private String closureWith(ListFilter filter, Map<String, Object> params) {
    return closureWith(filter, params, false);
  }

  private String closureWith(ListFilter filter, Map<String, Object> params, boolean reuseMembers) {
    String closure = otherRole(filter) ? OTHER_ROLE_CLOSURE : MERGE_CLOSURE;
    if (filter.keyword() == null) {
      return closure;
    }
    String digits = filter.keyword().replaceAll("\\D", "");
    if (digits.length() == 1) {
      return oneDigitClosure(filter, params, digits.charAt(0) - '0', closure + ", ");
    }
    if (digits.length() == 2 && filter.keyword().length() >= 3) {
      return digitPairClosure(filter, params, closure + ", ");
    }
    boolean indexPhoneSearch = digits.length() >= 3;
    // 작은 사무소에서는 병합된 고객의 전화·이름만 기본키로 확인한다. 전체 사무소의
    // 공통 키워드 색인을 읽은 뒤 병합 여부를 거르는 비용을 피한다.
    if (filter.role() == null && Boolean.TRUE.equals(params.get(SMALL_OFFICE))) {
      return closure
          + ", member_up(node) AS (SELECT l.primary_customer_id FROM customer_merge_log l"
          + " WHERE l.office_id = :officeId AND l.merged_office_id = :officeId AND (SELECT ("
          + directKeyword(filter, params, "m", indexPhoneSearch)
          + ") FROM customer m WHERE m.id = l.merged_customer_id AND m.office_id = :officeId)"
          + " UNION SELECT l.primary_customer_id FROM member_up u JOIN"
          + " customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = :officeId) ";
    }
    String memberKeyword;
    // OTHER 상한 건수에서 직접 일치는 역할 부분 색인으로 찾지만 병합 후보는 전체 이름 색인을 읽는다.
    boolean narrowOtherCount =
        otherRole(filter)
            && params.containsKey("countProbe")
            && Boolean.TRUE.equals(params.get(NARROW_OTHER));
    if ((reuseMembers || narrowOtherCount)
        && digits.length() >= 4
        && filter.keyword().contains(digits)) {
      // 연속 숫자로 이름 색인의 후보를 좁히고, LIKE 이스케이프 전의 원문 전체를 확인한다.
      // 원문 전화가 일치하면 정규화한 전화에도 같은 연속 숫자가 반드시 남는다.
      params.put("kwDigits", "%" + digits + "%");
      params.put("memberLiteral", filter.keyword().toLowerCase());
      memberKeyword =
          "(lower(m.name) LIKE :kwDigits AND strpos(lower(m.name), :memberLiteral) > 0)"
              + NORMALIZED_PHONE_CLAUSE.replace("%s", "m");
    } else {
      memberKeyword = directKeyword(filter, params, "m", indexPhoneSearch);
    }
    // 병합 멤버를 하나씩 고객 기본키로 읽지 않고 키워드 일치 고객을 색인으로 한 번만 모은 뒤 병합 로그와 맞춘다.
    return closure
        + ", keyword_members AS MATERIALIZED (SELECT m.id"
        + (reuseMembers ? ", m.office_id, m.deleted_at, m.updated_at" : "")
        + " FROM customer m WHERE m.office_id = :officeId AND ("
        + memberKeyword
        + ")), member_up(node) AS (SELECT l.primary_customer_id FROM keyword_members k JOIN"
        + " customer_merge_log l ON l.merged_customer_id = k.id WHERE l.office_id = :officeId"
        + " AND l.merged_office_id = :officeId"
        + (otherRole(filter) ? " AND NOT l.merged_role_relation" : "")
        + " UNION SELECT l.primary_customer_id FROM member_up u JOIN"
        + " customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = :officeId) ";
  }

  public record ListFilter(String keyword, String role, boolean archived, ListSort sort) {}

  public record ListRow(
      long customerId,
      long officeId,
      String name,
      boolean corporation,
      String phone,
      Instant deletedAt,
      Instant createdAt,
      Instant updatedAt,
      long version) {}

  public record RoleFlags(boolean demand, boolean owner, boolean occupant) {}

  public record RelatedProperty(
      long propertyId,
      String propertyName,
      String role,
      LocalDate startDate,
      LocalDate endDate,
      Long linkId,
      Long interestId,
      String note,
      boolean confirmed) {}

  public record ConditionRow(
      long conditionId,
      long customerId,
      String dealType,
      Long categoryId,
      Long priceMin,
      Long priceMax,
      Long depositMin,
      Long depositMax,
      Long rentMin,
      Long rentMax,
      BigDecimal areaMin,
      BigDecimal areaMax,
      LocalDate moveInDate,
      Instant createdAt,
      Instant endedAt,
      String endReason) {}

  public record RegionRow(long regionId, long conditionId, String regionName) {}

  public record ContractRow(
      long contractId,
      long propertyId,
      String propertyName,
      String dealType,
      String contractStatus,
      LocalDate signedDate,
      LocalDate leaseStartDate,
      LocalDate leaseEndDate) {}

  public record ConsultationRow(
      long consultationId,
      long customerId,
      String consultationType,
      Instant occurredAt,
      String content,
      long authorMembershipId,
      String authorName,
      boolean authorWithdrawn,
      Integer authorAliasNo,
      int revisionCount,
      Instant createdAt,
      Instant updatedAt,
      long version,
      String contactMethod) {}

  public record VisitRow(
      long coordinationId,
      String status,
      LocalDate periodStartDate,
      LocalDate periodEndDate,
      int candidatePropertyCount,
      boolean directlyRecorded) {}

  public record TaskRow(
      long taskId, String title, LocalDate dueDate, String status, String taskKind) {}

  public record DuplicateRow(
      long customerId,
      String name,
      boolean corporation,
      String phone,
      Instant deletedAt,
      long managingMembershipId) {}

  public record CandidateRow(
      long propertyId,
      String name,
      String dealType,
      Long depositAmount,
      Long salePrice,
      Long monthlyRentAmount) {}

  public long finalCustomerId(long officeId, long customerId) {
    return findFinalCustomerId(officeId, customerId)
        .orElseThrow(() -> new IllegalStateException("사무소 내 최종 병합 고객을 확인할 수 없습니다."));
  }

  public Optional<Long> findFinalCustomerId(long officeId, long customerId) {
    return jdbcClient
        .sql(
            """
            WITH RECURSIVE chain(id) AS (
                SELECT c.id FROM customer c WHERE c.id = :id AND c.office_id = :officeId
                UNION
                SELECT target.id FROM chain
                JOIN customer_merge_log edge ON edge.merged_customer_id = chain.id
                JOIN customer target ON target.id = edge.primary_customer_id
                    AND target.office_id = :officeId
            )
            SELECT id FROM chain
            WHERE NOT EXISTS (
                SELECT 1 FROM customer_merge_log edge
                JOIN customer target ON target.id = edge.primary_customer_id
                    AND target.office_id = :officeId
                WHERE edge.merged_customer_id = chain.id)
            """)
        .param("officeId", officeId)
        .param("id", customerId)
        .query(Long.class)
        .optional();
  }

  public boolean isMerged(long customerId) {
    return Boolean.TRUE.equals(
        jdbcClient
            .sql("SELECT EXISTS (SELECT 1 FROM customer_merge_log WHERE merged_customer_id = :id)")
            .param("id", customerId)
            .query(Boolean.class)
            .single());
  }

  static final String MERGED_SET =
      """
      WITH RECURSIVE members(id) AS (
          SELECT c.id FROM customer c WHERE c.id = :id AND c.office_id = :officeId
          UNION
          SELECT child.id FROM members
          JOIN customer_merge_log edge ON edge.primary_customer_id = members.id
          JOIN customer child ON child.id = edge.merged_customer_id
              AND child.office_id = :officeId
      )
      """;

  public List<Long> mergedSet(long officeId, long finalCustomerId) {
    return jdbcClient
        .sql(MERGED_SET + "SELECT id FROM members ORDER BY id")
        .param("officeId", officeId)
        .param("id", finalCustomerId)
        .query(Long.class)
        .list();
  }

  public List<ListRow> findListRows(
      long officeId, ListFilter filter, LocalDate today, int limit, long offset) {
    Map<String, Object> params = new HashMap<>();
    String where = listWhere(officeId, filter, params);
    params.put("limit", limit);
    params.put("offset", offset);
    return jdbcClient
        .sql(
            closureWith(filter, params)
                + "SELECT c.id, c.office_id, c.name, c.is_corporation, c.phone, c.deleted_at,"
                + " c.created_at, c.updated_at, c.version FROM customer c"
                + where
                + " ORDER BY "
                + (filter.sort() == null
                    ? "c.updated_at DESC, c.id DESC"
                    : filter.sort().orderBy("c.id"))
                + " LIMIT :limit OFFSET :offset")
        .params(params)
        .query((rs, rowNum) -> mapListRow(rs))
        .list();
  }

  public record CustomerPage(List<ListRow> rows, long total) {}

  public List<ListRow> findOtherRoleKeywordSlice(
      long officeId, ListFilter filter, int limit, long offset) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("limit", limit);
    params.put("offset", offset);
    String order =
        filter.sort() == null ? "c.updated_at DESC, c.id DESC" : filter.sort().orderBy("c.id");
    List<ListRow> prefix = prefixPage(filter, params, limit, offset);
    if (prefix != null) {
      return prefix;
    }
    String matches =
        keywordBranches(filter, params, KeywordPageProbe.sortColumns("c", filter.sort()));
    // OTHER는 정렬 인덱스를 따라가면 일치와 관계 제외 조건을 모두 통과할 때까지 넓게 읽을 수 있다.
    return jdbcClient
        .sql(
            closureWith(filter, params)
                + ", page AS MATERIALIZED (SELECT c.id FROM ("
                + matches
                + ") c ORDER BY "
                + order
                + " LIMIT :limit OFFSET :offset) SELECT c.id, c.office_id, c.name,"
                + " c.is_corporation, c.phone, c.deleted_at, c.created_at, c.updated_at, c.version"
                + " FROM page JOIN customer c ON c.id = page.id WHERE c.office_id = :officeId ORDER"
                + " BY "
                + order)
        .params(params)
        .query((rs, rowNum) -> mapListRow(rs))
        .list();
  }

  public void useCustomPlans() {
    KeywordPageProbe.useCustomPlans(jdbcClient);
  }

  public void useKeywordListPlans() {
    KeywordPageProbe.useKeywordListPlans(jdbcClient);
  }

  public void prepareJobCount(long timeoutMillis, String marker) {
    KeywordPageProbe.prepareExactCount(jdbcClient, timeoutMillis, marker);
  }

  public CustomerPage findKeywordPage(long officeId, ListFilter filter, int limit, long offset) {
    return keywordPage(officeId, filter, limit, offset, materializedPageLimit, true);
  }

  public List<ListRow> findKeywordSlice(long officeId, ListFilter filter, int limit, long offset) {
    return keywordPage(
            officeId,
            filter,
            limit,
            offset,
            Math.min(materializedPageLimit, SLICE_MATERIALIZED_LIMIT),
            false)
        .rows();
  }

  public CustomerPage findKeywordPageBounded(
      long officeId, ListFilter filter, int limit, long offset) {
    return findKeywordPageBounded(officeId, filter, limit, offset, materializedPageLimit);
  }

  public CustomerPage findKeywordPageBounded(
      long officeId, ListFilter filter, int limit, long offset, long probeLimit) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    boolean prefixFirstEligible = prefixFirstEligible(filter, limit, offset);
    // 역할 없는 후보가 적으면 전화 조각을 먼저 세고 같은 검색을 다시 할 필요가 없다.
    // 기존 hits에서 건수와 페이지를 함께 읽고, 10,001건부터는 정렬된 전체 후보에서 쪽을 찾는다.
    if (prefixFirstEligible
        && probeLimit >= BoundedCount.MAX_LIMIT
        && otherRole(filter)
        && supportsExactDigitPair(filter)
        && digitPairIsAdjacent(filter)
        && narrowOther(filter, params)) {
      return keywordPage(
          officeId,
          filter,
          limit,
          offset,
          BoundedCount.MAX_LIMIT,
          false,
          false,
          null,
          false,
          params);
    }
    if (prefixFirstEligible) {
      long total = keywordTotalBounded(officeId, filter);
      if (total > prefixBudget) {
        List<ListRow> rows = prefixRows(officeId, filter, limit, offset);
        if (rows != null) {
          return new CustomerPage(rows, total);
        }
      }
    }
    return keywordPage(
        officeId,
        filter,
        limit,
        offset,
        probeLimit,
        false,
        false,
        null,
        prefixFirstEligible,
        params);
  }

  // 일치가 많은 키워드는 정렬 앞부분 예산 걷기로 쪽을 채우고, 총건수는 상한까지만 센다.
  private boolean prefixFirstEligible(ListFilter filter, int limit, long offset) {
    return prefixBudget > 0
        && filter.keyword() != null
        && (filter.role() == null || otherRole(filter))
        && filter.sort() == null
        && !filter.archived()
        && offset + limit <= prefixBudget;
  }

  private List<ListRow> prefixRows(long officeId, ListFilter filter, int limit, long offset) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("limit", limit);
    params.put("offset", offset);
    return prefixPage(filter, params, limit, offset);
  }

  private long keywordTotalBounded(long officeId, ListFilter filter) {
    if (supportsExactDigitPair(filter)) {
      return countDigitPairBounded(officeId, filter, BoundedCount.MAX_LIMIT);
    }
    return countListBounded(officeId, filter, BoundedCount.MAX_LIMIT);
  }

  private long countDigitPairBounded(long officeId, ListFilter filter, long limit) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("countProbe", limit + 1);
    String prefix = otherRole(filter) ? OTHER_ROLE_CLOSURE + ", " : "WITH RECURSIVE ";
    String sql =
        digitPairClosure(filter, params, prefix)
            + cappedSum(digitPairCountParts(filter, params, limit + 1));
    Long count =
        KeywordPageProbe.withoutSeqScan(
            jdbcClient, () -> jdbcClient.sql(sql).params(params).query(Long.class).single());
    return count == null ? 0 : count;
  }

  public List<ListRow> findSeekRows(
      long officeId, ListFilter filter, LocalDate today, int limit, Seek seek) {
    if (filter.keyword() != null) {
      if (prefixFirstEligible(filter, limit, 0)
          && seek.sort().column().equals("c.updated_at")
          && seek.sort().descending()) {
        Map<String, Object> seekParams = new HashMap<>();
        seekParams.put("officeId", officeId);
        seekParams.put("offset", 0L);
        seekParams.put("limit", limit);
        seek.bind(seekParams);
        List<ListRow> prefix = prefixPage(filter, seekParams, limit, 0, seek);
        if (prefix != null) return prefix;
      }
      return keywordPage(
              officeId,
              filter,
              limit,
              0,
              Math.min(materializedPageLimit, SLICE_MATERIALIZED_LIMIT),
              false,
              false,
              seek)
          .rows();
    }
    Map<String, Object> params = new HashMap<>();
    String where = listWhere(officeId, filter, params) + seek.predicate("c.id");
    seek.bind(params);
    params.put("limit", limit);
    return jdbcClient
        .sql(
            closureWith(filter, params)
                + "SELECT c.id, c.office_id, c.name, c.is_corporation, c.phone, c.deleted_at,"
                + " c.created_at, c.updated_at, c.version FROM customer c"
                + where
                + " ORDER BY "
                + seek.orderBy("c.id")
                + " LIMIT :limit")
        .params(params)
        .query((rs, rowNum) -> mapListRow(rs))
        .list();
  }

  private CustomerPage keywordPage(
      long officeId,
      ListFilter filter,
      int limit,
      long offset,
      long materializedLimit,
      boolean exactTotal) {
    return keywordPage(
        officeId, filter, limit, offset, materializedLimit, exactTotal, !exactTotal, null);
  }

  private CustomerPage keywordPage(
      long officeId,
      ListFilter filter,
      int limit,
      long offset,
      long materializedLimit,
      boolean exactTotal,
      boolean usePrefix,
      Seek seek) {
    return keywordPage(
        officeId,
        filter,
        limit,
        offset,
        materializedLimit,
        exactTotal,
        usePrefix,
        seek,
        false,
        new HashMap<>());
  }

  private CustomerPage keywordPage(
      long officeId,
      ListFilter filter,
      int limit,
      long offset,
      long materializedLimit,
      boolean exactTotal,
      boolean usePrefix,
      Seek seek,
      boolean prefixTried,
      Map<String, Object> params) {
    params.put("officeId", officeId);
    params.put("limit", limit);
    params.put("offset", offset);
    params.put("probe", materializedLimit + 1);
    String order =
        seek != null
            ? seek.orderBy("c.id")
            : filter.sort() == null
                ? "c.updated_at DESC, c.id DESC"
                : filter.sort().orderBy("c.id");
    String seekAnd = seek == null ? "" : seek.predicate("c.id");
    String seekWhere = seek == null ? "" : " WHERE TRUE" + seekAnd;
    if (seek != null) {
      seek.bind(params);
    }
    int digit = singleKeywordDigit(filter.keyword());
    if (exactTotal && filter.role() == null && filter.sort() == null && digit >= 0) {
      String where = listWhere(officeId, filter, params);
      // 넓은 한 자리 검색의 일치 행을 임시 표에 전부 기록하지 않는다.
      // 정확 건수와 기본 정렬의 쪽 ID는 한 SQL 문장의 같은 스냅샷에서 읽는다.
      KeywordPageProbe page =
          jdbcClient
              .sql(
                  oneDigitClosure(filter, params, digit, "WITH RECURSIVE ")
                      + "SELECT ("
                      + oneDigitCountSql(filter, params)
                      + ") AS total, ARRAY(SELECT c.id FROM customer c"
                      + where
                      + " ORDER BY "
                      + order
                      + " LIMIT :limit OFFSET :offset) AS ids")
              .params(params)
              .query((rs, rowNum) -> KeywordPageProbe.read(rs))
              .single();
      return new CustomerPage(rows(officeId, page.ids(), order), page.total());
    }
    if (exactTotal
        && filter.sort() == null
        && filter.role() == null
        && supportsExactDigitPair(filter)) {
      return exactDigitPairPage(officeId, filter, params, order, materializedLimit);
    }
    String columns = KeywordPageProbe.sortColumns("c", filter.sort());
    // 대형 사무소에서 숫자 세 자리 검색은 조각 상한을 넘기기 쉽다. 네 자리 이상인 기본
    // 조회에서만 병합 후보를 직접 일치에도 재사용한다. 삭제 여부는 대표를 고를 때만 거른다.
    boolean defaultProbe =
        !exactTotal
            && seek == null
            && filter.role() == null
            && filter.sort() == null
            && !filter.archived();
    String probeDigits = defaultProbe ? filter.keyword().replaceAll("\\D", "") : "";
    boolean reuseMembers = probeDigits.length() >= 4 && !smallOffice(params);
    // 중소 사무소의 연속 숫자 검색은 좁은 투영에서 바로 후보를 찾는다.
    // 두 차례의 선행 조회에서 병합·전화 정규화를 거듭하지 않는다.
    boolean projected = !reuseMembers && contiguousDigits(filter, probeDigits);
    if (usePrefix && !projected) {
      List<ListRow> prefix = prefixPage(filter, params, limit, offset);
      if (prefix != null) {
        return new CustomerPage(prefix, prefix.size());
      }
      prefixTried = prefixFirstEligible(filter, limit, offset);
    }
    String branches =
        exactTotal
            ? keywordBranches(filter, params, columns)
            : probeBranches(filter, params, columns, "probe", reuseMembers, probeDigits);
    // 일치 행이 상한 이하면 한 번의 조회로 총건수와 쪽을 얻고, 넘으면 총건수와 정렬 색인 조회로 나눈다.
    // 정확한 총건수가 필요하면 일치 행을 한 번만 모아 세고, 상한을 넘을 때의 정렬 색인 조회도 같은 문장에서 한다.
    boolean indexedOrder = filter.sort() == null || !filter.sort().column().equals("c.created_at");
    String pageIds =
        exactTotal && indexedOrder
            ? "CASE WHEN n.total <= :materialized THEN ARRAY(SELECT id FROM page) ELSE"
                + " ARRAY(SELECT c.id FROM customer c"
                + orderedWalkWhere(officeId, filter, params)
                + " ORDER BY "
                + order
                + " LIMIT :limit OFFSET :offset) END"
            : "ARRAY(SELECT id FROM page)";
    params.put("materialized", materializedLimit);
    String probeSql =
        closureWith(filter, params, reuseMembers)
            + ", hits AS MATERIALIZED ("
            + branches
            + (exactTotal ? "" : " LIMIT :probe")
            + "), page AS (SELECT c.id FROM hits c"
            + seekWhere
            + " ORDER BY "
            + order
            + " LIMIT :limit OFFSET :offset), n AS (SELECT count(*) AS total FROM hits) SELECT"
            + " n.total AS total, "
            + pageIds
            + " AS ids FROM n";
    java.util.function.Supplier<KeywordPageProbe> readProbe =
        () ->
            jdbcClient
                .sql(probeSql)
                .params(params)
                .query((rs, rowNum) -> KeywordPageProbe.read(rs))
                .single();
    KeywordPageProbe probe =
        exactTotal ? readProbe.get() : KeywordPageProbe.withoutSeqScan(jdbcClient, readProbe);
    long total = probe.total();
    List<Long> ids = probe.ids();
    if (!exactTotal && total > materializedLimit) {
      // 생성일에는 정렬 색인이 없어 사무소 고객 전체를 거르게 되므로 일치 분기를 모은 뒤 정렬한다.
      // 정렬 앞부분을 예산만큼 걸어도 쪽을 못 채웠으면 일치 행이 정렬 뒤쪽에 몰려 있을 수 있다.
      // 일치 행이 상한 이하이면 일치 분기를 한 번 모아 정렬하고, 넘으면 정렬 색인을 걷는다.
      boolean prefixFailed = indexedOrder && prefixTried && offset + limit <= prefixBudget;
      boolean sorted = false;
      if (prefixFailed) {
        params.put("sortCap", sortFallbackLimit + 1);
        KeywordPageProbe collected =
            jdbcClient
                .sql(
                    closureWith(filter, params)
                        + ", sort_hits AS MATERIALIZED ("
                        + keywordBranches(filter, params, columns)
                        + " LIMIT :sortCap), n AS (SELECT count(*) AS total FROM sort_hits)"
                        + " SELECT n.total AS total, ARRAY(SELECT c.id FROM sort_hits c ORDER BY "
                        + order
                        + " LIMIT :limit OFFSET :offset) AS ids FROM n")
                .params(params)
                .query((rs, rowNum) -> KeywordPageProbe.read(rs))
                .single();
        if (collected.total() <= sortFallbackLimit) {
          ids = collected.ids();
          sorted = true;
        }
      }
      if (!sorted) {
        boolean walk = indexedOrder;
        String source =
            walk
                ? "SELECT c.id FROM customer c"
                    + orderedWalkWhere(officeId, filter, params)
                    + seekAnd
                : "SELECT c.id FROM ("
                    + keywordBranches(filter, params, columns)
                    + ") c"
                    + seekWhere;
        ids =
            jdbcClient
                .sql(
                    closureWith(filter, params)
                        + source
                        + " ORDER BY "
                        + order
                        + " LIMIT :limit OFFSET :offset")
                .params(params)
                .query(Long.class)
                .list();
      }
    }
    return new CustomerPage(rows(officeId, ids, order), total);
  }

  private CustomerPage exactDigitPairPage(
      long officeId,
      ListFilter filter,
      Map<String, Object> params,
      String order,
      long materializedLimit) {
    params.put("materialized", materializedLimit);
    params.put("prefixBudget", prefixBudget);
    String closure = digitPairClosure(filter, params, "WITH RECURSIVE ");
    String count = digitPairCountSql(filter, params);
    String ordered = "SELECT c.id FROM customer c" + listWhere(officeId, filter, params, false);
    String roots = mergedMemberRoots(filter, params);
    String textMatches =
        digitPairIsAdjacent(filter)
            ? VISIBLE_NAME_HITS
            : """
            SELECT c.id FROM customer c
            WHERE c.office_id = :officeId AND c.deleted_at IS NULL AND (%s)
            """
                .formatted(textKeyword("c"));
    String matches =
        """
        SELECT c.id, c.updated_at FROM customer c JOIN (
            SELECT p.customer_id AS id FROM customer_exact_phone_pair p
            WHERE p.office_id = :officeId AND p.pair = CAST(:digitPair AS smallint)
              AND NOT p.archived AND NOT p.merged_member
            UNION
            %s
            UNION
            %s
        ) hits ON hits.id = c.id
        """
                .formatted(textMatches, roots)
            + baseWhere(filter);
    String window = " ORDER BY " + order + " LIMIT :limit OFFSET :offset";
    // 정렬된 범위에서 필요한 행만 읽도록 병합 여부를 행별로 확인한다.
    String recent =
        """
        SELECT c.id FROM (
          SELECT c.id, c.updated_at, c.name, c.phone, c.secondary_phone
          FROM customer c WHERE c.office_id = :officeId AND c.deleted_at IS NULL
          ORDER BY %s LIMIT :prefixBudget
        ) c WHERE ((%s) OR c.id IN (%s))
          AND NOT EXISTS (
            SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id OFFSET 0)
        """
            .formatted(order, directKeyword(filter, params, "c", false), roots);
    // 넓은 두 자리 연락처 검색은 일치 행 전체를 임시 표에 쓰지 않고 개별 건수로 모은다.
    // 같은 스냅샷의 정렬 앞부분에서 페이지를 채우면 일치 ID 전체를 정렬할 필요가 없다.
    KeywordPageProbe page =
        jdbcClient
            .sql(
                closure
                    + """
                    , n AS MATERIALIZED (SELECT %s AS total),
                    recent AS MATERIALIZED (
                      SELECT CASE WHEN n.total > :prefixBudget AND n.total <= :materialized
                        AND :limit <= :prefixBudget AND :offset <= :prefixBudget - :limit
                        THEN ARRAY(%s) END AS ids
                      FROM n
                    )
                    SELECT n.total, CASE WHEN cardinality(recent.ids) = :limit THEN recent.ids
                      WHEN n.total <= :materialized THEN ARRAY(SELECT c.id FROM (%s) c%s)
                      ELSE ARRAY(%s) END AS ids
                    FROM n CROSS JOIN recent
                    """
                        .formatted(count, recent + window, matches, window, ordered + window))
            .params(params)
            .query((rs, rowNum) -> KeywordPageProbe.read(rs))
            .single();
    return new CustomerPage(rows(officeId, page.ids(), order), page.total());
  }

  private List<ListRow> rows(long officeId, List<Long> ids, String order) {
    if (ids.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            "SELECT c.id, c.office_id, c.name, c.is_corporation, c.phone, c.deleted_at,"
                + " c.created_at, c.updated_at, c.version FROM customer c WHERE c.id IN (:ids)"
                + " AND c.office_id = :officeId ORDER BY "
                + order)
        .param("ids", ids)
        .param("officeId", officeId)
        .query((rs, rowNum) -> mapListRow(rs))
        .list();
  }

  List<Long> prefixSlice(long officeId, ListFilter filter, int limit, long offset) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("limit", limit);
    params.put("offset", offset);
    List<ListRow> prefix = prefixPage(filter, params, limit, offset);
    return prefix == null ? null : prefix.stream().map(ListRow::customerId).toList();
  }

  private List<ListRow> prefixPage(
      ListFilter filter, Map<String, Object> params, int limit, long offset) {
    return prefixPage(filter, params, limit, offset, null);
  }

  private List<ListRow> prefixPage(
      ListFilter filter, Map<String, Object> params, int limit, long offset, Seek seek) {
    long need = offset + limit;
    if (prefixBudget > PREFIX_FIRST_STAGE && need <= PREFIX_FIRST_STAGE) {
      List<ListRow> first = prefixPage(filter, params, limit, offset, PREFIX_FIRST_STAGE, seek);
      if (first != null) {
        return first;
      }
    }
    return prefixPage(filter, params, limit, offset, prefixBudget, seek);
  }

  private List<ListRow> prefixPage(
      ListFilter filter,
      Map<String, Object> params,
      int limit,
      long offset,
      long budget,
      Seek seek) {
    long need = offset + limit;
    boolean other = otherRole(filter);
    if (budget <= 0
        || (filter.role() != null && !other)
        || filter.sort() != null
        || filter.archived()
        || need > budget) {
      return null;
    }
    // 커서 조건은 예산을 적용하기 전 후보에만 건다. 연결된 고객까지 같은 경계로 자르면
    // 병합된 사람의 이름이나 번호로 찾은 대표 고객이 사라질 수 있다.
    String boundary = seek == null ? "" : seek.predicate("c.id");
    String direction = seek != null && seek.reverse() ? " ASC" : " DESC";
    String with = other ? OTHER_ROLE_CLOSURE + ", " : "WITH RECURSIVE ";
    String rootRole = other ? OTHER_MERGED_ROOT_EXCLUSION : "";
    String memberOffice = other ? " AND l.office_id = :officeId" : "";
    Map<String, Object> prefixParams = new HashMap<>(params);
    prefixParams.put("prefixBudget", budget);
    prefixParams.put("need", need);
    // 기본 정렬 앞부분에서 쪽을 다 채우거나 사무소 고객을 다 읽으면 그 결과가 전체에서 고른 쪽과 같다.
    // 색인 정렬로 앞부분을 먼저 제한한다. 병합·역할 필터에서 빠진 행은 읽기 종료의 증거가 아니다.
    // 정렬 앞부분의 대표 ID로 첫 병합 이력을 함께 읽고 실제 멤버에서만 연결 탐색을 이어간다.
    return jdbcClient
        .sql(
            with
                + "ordered_prefix AS MATERIALIZED (SELECT c.id, c.updated_at, c.name, c.phone,"
                + " c.secondary_phone FROM customer c WHERE c.office_id = :officeId AND"
                + " c.deleted_at IS NULL"
                + (other ? " AND NOT c.has_role_relation" : "")
                + boundary
                + " ORDER BY c.updated_at"
                + direction
                + ", c.id"
                + direction
                + " LIMIT :prefixBudget), prefix AS MATERIALIZED (SELECT c.* FROM ordered_prefix c"
                + " WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l"
                + " WHERE l.merged_customer_id = c.id)"
                + rootRole
                + "), prefix_closure(root_id, member_id) AS (SELECT l.primary_customer_id,"
                + " l.merged_customer_id FROM customer_merge_log l WHERE l.primary_customer_id"
                + " = ANY (ARRAY(SELECT p.id FROM prefix p)) AND l.merged_office_id = :officeId"
                + memberOffice
                + " UNION ALL SELECT pc.root_id, edge.merged_customer_id FROM prefix_closure pc"
                + " CROSS JOIN LATERAL (SELECT l.merged_customer_id FROM customer_merge_log l"
                + " WHERE l.primary_customer_id = pc.member_id AND l.merged_office_id = :officeId"
                + memberOffice
                + " OFFSET 0) edge), matched AS MATERIALIZED"
                + " (SELECT c.id, c.updated_at FROM prefix c WHERE ("
                + directKeyword(filter, prefixParams, "c", false)
                + ") OR c.id IN (SELECT pc.root_id FROM prefix_closure pc WHERE (SELECT ("
                + directKeyword(filter, prefixParams, "m", false)
                + ") FROM customer m WHERE m.id = pc.member_id AND m.office_id = :officeId))),"
                + " proof AS (SELECT (SELECT count(*) FROM ordered_prefix) < :prefixBudget OR"
                + " (SELECT count(*) FROM matched) >= :need AS enough)"
                + " SELECT c.id, c.office_id, c.name, c.is_corporation, c.phone, c.deleted_at,"
                + " c.created_at, c.updated_at, c.version, proof.enough FROM proof"
                + " LEFT JOIN LATERAL (SELECT m.id FROM matched m WHERE proof.enough"
                + " ORDER BY m.updated_at"
                + direction
                + ", m.id"
                + direction
                + " LIMIT :limit OFFSET :offset) page ON true"
                + " LEFT JOIN customer c ON c.id = page.id AND c.office_id = :officeId"
                + " ORDER BY c.updated_at"
                + direction
                + ", c.id"
                + direction)
        .params(prefixParams)
        .query(
            rs -> {
              if (!rs.next() || !rs.getBoolean("enough")) {
                return Optional.<List<ListRow>>empty();
              }
              List<ListRow> result = new ArrayList<>();
              do {
                if (rs.getObject(1) != null) {
                  result.add(mapListRow(rs));
                }
              } while (rs.next());
              return Optional.of(result);
            })
        .orElse(null);
  }

  private static ListRow mapListRow(ResultSet rs) throws SQLException {
    return new ListRow(
        rs.getLong(1),
        rs.getLong(2),
        rs.getString(3),
        rs.getBoolean(4),
        rs.getString(5),
        instant(rs, 6),
        instant(rs, 7),
        instant(rs, 8),
        rs.getLong(9));
  }

  public long countList(long officeId, ListFilter filter) {
    Map<String, Object> params = new HashMap<>();
    if (filter.keyword() != null) {
      params.put("officeId", officeId);
      int digit = singleKeywordDigit(filter.keyword());
      if (filter.role() == null && digit >= 0) {
        return jdbcClient
            .sql(
                oneDigitClosure(filter, params, digit, "WITH RECURSIVE ")
                    + "SELECT "
                    + oneDigitCountSql(filter, params))
            .params(params)
            .query(Long.class)
            .single();
      }
      if (supportsExactDigitPair(filter)) {
        String prefix = otherRole(filter) ? OTHER_ROLE_CLOSURE + ", " : "WITH RECURSIVE ";
        return jdbcClient
            .sql(
                digitPairClosure(filter, params, prefix)
                    + "SELECT "
                    + digitPairCountSql(filter, params))
            .params(params)
            .query(Long.class)
            .single();
      }
      return countKeywordRows(filter, params);
    }
    String where = listWhere(officeId, filter, params);
    Long count =
        jdbcClient
            .sql(closureWith(filter, params) + "SELECT count(*) FROM customer c" + where)
            .params(params)
            .query(Long.class)
            .single();
    return count == null ? 0 : count;
  }

  public List<VersionedId> findTargets(long officeId, ListFilter filter, int limit) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("countProbe", limit);
    String hits =
        filter.keyword() == null
            ? "SELECT c.id, c.version FROM customer c" + listWhere(officeId, filter, params)
            : probeBranches(filter, params, "c.id, c.version", "countProbe", false, "");
    Supplier<List<VersionedId>> read =
        () ->
            jdbcClient
                .sql(
                    closureWith(filter, params)
                        + "SELECT hit.id, hit.version FROM ("
                        + hits
                        + " LIMIT :countProbe) hit ORDER BY hit.id")
                .params(params)
                .query((rs, rowNum) -> new VersionedId(rs.getLong(1), rs.getLong(2)))
                .list();
    return filter.keyword() == null
        ? read.get()
        : KeywordPageProbe.withoutSeqScan(jdbcClient, read);
  }

  public long countListBounded(long officeId, ListFilter filter, long limit) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("countProbe", limit + 1);
    String hits;
    boolean reuseMembers = false;
    if (filter.keyword() == null) {
      hits = "SELECT c.id FROM customer c" + listWhere(officeId, filter, params);
    } else if (filter.role() == null
        && !filter.archived()
        && singleKeywordDigit(filter.keyword()) >= 0
        && smallOffice(params)) {
      // 작은 사무소에서 한 자리 검색의 직접 일치는 정확 건수와 같은 투영으로 센다.
      // 원본 고객을 모두 읽고 행마다 병합 여부를 조회하지 않는다. 병합 대표와 상한은 그대로다.
      hits =
          "(SELECT c.id FROM customer_exact_search_row c WHERE c.office_id = :officeId"
              + " AND NOT c.archived AND NOT c.merged_member AND "
              + oneDigitMatch("c")
              + " LIMIT :countProbe) UNION ALL ("
              + mergedBranch(filter, params, "c.id")
              + ")";
    } else {
      String digits =
          filter.role() == null && !filter.archived() ? filter.keyword().replaceAll("\\D", "") : "";
      // 목록과 같이 대형 사무소의 좁은 숫자 검색 결과를 병합 대표와 직접 일치에 공유한다.
      reuseMembers = digits.length() >= 4 && !smallOffice(params);
      hits = probeBranches(filter, params, "c.id", "countProbe", reuseMembers, digits);
    }
    String closure = closureWith(filter, params, reuseMembers);
    java.util.function.Supplier<Long> readCount =
        () ->
            jdbcClient
                .sql(closure + "SELECT count(*) FROM (" + hits + " LIMIT :countProbe) bounded_hits")
                .params(params)
                .query(Long.class)
                .single();
    Long count =
        filter.keyword() == null
            ? readCount.get()
            : KeywordPageProbe.withoutSeqScan(jdbcClient, readCount);
    return count == null ? 0 : count;
  }

  private long countKeywordRows(ListFilter filter, Map<String, Object> params) {
    String countSql = keywordCountSql(filter, params);
    Long count =
        jdbcClient
            .sql(closureWith(filter, params) + "SELECT " + countSql)
            .params(params)
            .query(Long.class)
            .single();
    return count == null ? 0 : count;
  }

  private String keywordCountSql(ListFilter filter, Map<String, Object> params) {
    return "(SELECT count(*) FROM ("
        + directBranch(filter, params, "c.id")
        + ") direct_hits) + (SELECT count(*) FROM ("
        + mergedBranch(filter, params, "c.id")
        + ") merged_hits)";
  }

  private static boolean supportsExactDigitPair(ListFilter filter) {
    return (filter.role() == null || otherRole(filter))
        && !filter.archived()
        && filter.keyword().length() >= 3
        && filter.keyword().replaceAll("\\D", "").length() == 2;
  }

  private static String digitPairClosure(
      ListFilter filter, Map<String, Object> params, String prefix) {
    String digits = filter.keyword().replaceAll("\\D", "");
    params.put("digitPair", Integer.parseInt(digits));
    params.put("kw", "%" + escapeLike(filter.keyword().toLowerCase()) + "%");
    // 검색어의 두 숫자가 붙어 있으면 원문 전화 일치도 같은 정규화 조각에 포함된다.
    String rawPhoneMatches =
        digitPairIsAdjacent(filter)
            ? ""
            : """
            UNION
            SELECT m.id
            FROM customer_merge_log l
            JOIN customer m ON m.id = l.merged_customer_id AND m.office_id = :officeId
            WHERE l.office_id = :officeId AND l.merged_office_id = :officeId
              AND lower(coalesce(m.phone, '')) LIKE :kw ESCAPE '\\'
            """;
    return prefix
        + """
        matching_members(id) AS (
            SELECT p.customer_id
            FROM customer_exact_phone_pair p
            WHERE p.office_id = :officeId AND p.pair = CAST(:digitPair AS smallint)
              AND p.merged_member
            UNION
            SELECT r.id
            FROM customer_exact_search_row r
            WHERE r.office_id = :officeId AND r.merged_member AND r.name_folded LIKE :kw ESCAPE '\\'
            %s
        ), member_up(node) AS (
            SELECT l.primary_customer_id
            FROM matching_members m
            JOIN customer_merge_log l ON l.merged_customer_id = m.id
            WHERE l.office_id = :officeId AND l.merged_office_id = :officeId %s
            UNION
            SELECT l.primary_customer_id
            FROM member_up u
            JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = :officeId
        )
        """
            .formatted(rawPhoneMatches, otherRole(filter) ? "AND NOT l.merged_role_relation" : "");
  }

  private String digitPairCountSql(ListFilter filter, Map<String, Object> params) {
    return digitPairCountSql(filter, params, null);
  }

  private String digitPairCountSql(ListFilter filter, Map<String, Object> params, Long cap) {
    return String.join(" + ", digitPairCountParts(filter, params, cap));
  }

  // 앞 항이 이미 상한 이상이면 뒤 항은 실행하지 않도록 항마다 따로 센다. 합이 상한을 넘는지만 중요하다.
  private static String cappedSum(List<String> parts) {
    StringBuilder from = new StringBuilder("(SELECT " + parts.get(0) + " AS n) p0");
    StringBuilder sum = new StringBuilder("p0.n");
    for (int i = 1; i < parts.size(); i++) {
      from.append(", LATERAL (SELECT CASE WHEN ")
          .append(sum)
          .append(" >= :countProbe THEN 0 ELSE ")
          .append(parts.get(i))
          .append(" END AS n) p")
          .append(i);
      sum.append(" + p").append(i).append(".n");
    }
    return "SELECT LEAST(" + sum + ", :countProbe) FROM " + from;
  }

  private List<String> digitPairCountParts(
      ListFilter filter, Map<String, Object> params, Long cap) {
    String rootDirectMatch = directKeyword(filter, params, "c", false);
    String role = roleOf(filter);
    List<String> parts = new ArrayList<>(directDigitPairCountParts(filter, role, cap));
    parts.add(
        """
        (SELECT count(*) FROM (%s) roots
           CROSS JOIN LATERAL (
             SELECT 1 FROM customer c
             WHERE c.id = roots.node AND c.office_id = :officeId AND c.deleted_at IS NULL
               AND (%s) IS NOT TRUE%s
             OFFSET 0
           ) matching_root)
        """
            .formatted(mergedMemberRoots(filter, params), rootDirectMatch, role));
    return parts;
  }

  private List<String> directDigitPairCountParts(ListFilter filter, String role, Long cap) {
    String capLimit = cap == null ? "" : " LIMIT " + cap;
    if (otherRole(filter) && digitPairIsAdjacent(filter)) {
      String other = "SELECT 1 FROM customer c" + indexedOtherDigitPairWhere(filter, role);
      return List.of(
          cap == null
              ? "(SELECT count(*) FROM customer c" + indexedOtherDigitPairWhere(filter, role) + ")"
              : "(SELECT count(*) FROM (" + other + capLimit + ") capped_other)");
    }
    String phoneScope =
        otherRole(filter)
            ? " JOIN customer c ON c.id = p.customer_id AND c.office_id = p.office_id"
                + " AND c.deleted_at IS NULL"
            : "";
    String countText =
        filter.role() == null && digitPairIsAdjacent(filter)
            ? "SELECT count(*) FROM ("
                + VISIBLE_NAME_HITS
                + " AND NOT (r.phone_pair_keys @> ARRAY[CAST(:digitPair AS smallint)])"
                + capLimit
                + ") hits"
            : (cap == null
                    ? """
                    SELECT count(*) FROM customer c%s%s AND (%s)
                      AND NOT (coalesce(c.phone, '') ~ :digitPattern
                               OR coalesce(c.secondary_phone, '') ~ :digitPattern)
                    """
                    : """
                    SELECT count(*) FROM (SELECT 1 FROM customer c%s%s AND (%s)
                      AND NOT (coalesce(c.phone, '') ~ :digitPattern
                               OR coalesce(c.secondary_phone, '') ~ :digitPattern)%s) capped_text
                    """)
                .formatted(baseWhere(filter), role, digitPairText(filter, "c"), capLimit);
    String pairs =
        cap == null
            ? """
            SELECT count(*) FROM customer_exact_phone_pair p%s
             WHERE p.office_id = :officeId AND p.pair = CAST(:digitPair AS smallint)
               AND NOT p.archived AND NOT p.merged_member%s
            """
                .formatted(phoneScope, role)
            : """
            SELECT count(*) FROM (SELECT 1 FROM customer_exact_phone_pair p%s
             WHERE p.office_id = :officeId AND p.pair = CAST(:digitPair AS smallint)
               AND NOT p.archived AND NOT p.merged_member%s%s) capped_pairs
            """
                .formatted(phoneScope, role, capLimit);
    // 전화 조각으로 이미 센 고객을 원문 일치에서 뺀다.
    return List.of("(" + pairs + ")", "(" + countText + ")");
  }

  private String indexedOtherDigitPairWhere(ListFilter filter, String role) {
    // 원문에서 붙은 두 숫자도 전화 조각에 포함된다. 기존 부분 색인으로 일치 후보를 찾는다.
    return """
    %s%s
    AND (%s OR customer_phone_digit_pairs(c.phone) @> ARRAY[CAST(:digitPair AS smallint)]
            OR customer_phone_digit_pairs(c.secondary_phone) @> ARRAY[CAST(:digitPair AS smallint)])
    """
        .formatted(baseWhere(filter), role, digitPairText(filter, "c"));
  }

  private static String digitPairText(ListFilter filter, String alias) {
    return digitPairIsAdjacent(filter)
        ? "lower(" + alias + ".name) LIKE :kw ESCAPE '\\'"
        : textKeyword(alias);
  }

  private static boolean digitPairIsAdjacent(ListFilter filter) {
    return filter.keyword().contains(filter.keyword().replaceAll("\\D", ""));
  }

  private static int singleKeywordDigit(String keyword) {
    if (keyword == null) {
      return -1;
    }
    String digits = keyword.replaceAll("\\D", "");
    return digits.length() == 1 ? digits.charAt(0) - '0' : -1;
  }

  private static String oneDigitMatch(String alias) {
    return "(("
        + alias
        + ".phone_digit_bits & :digitBit) <> 0 OR "
        + alias
        + ".name_folded LIKE :kw ESCAPE '\\')";
  }

  private static String oneDigitClosure(
      ListFilter filter, Map<String, Object> params, int digit, String prefix) {
    params.put("digitBit", 1 << digit);
    params.put("kw", "%" + escapeLike(filter.keyword().toLowerCase()) + "%");
    params.put("archived", filter.archived());
    // 전화 원문에 검색 문자열이 있으면 그 문자열의 한 자리 숫자도 있다.
    // 원본의 전화번호 두 개는 숫자별 포함 여부로 대조해도 기존 조건과 일치한다.
    return prefix
        + """
        member_up(node) AS (
            SELECT l.primary_customer_id
            FROM customer_exact_search_row c
            JOIN customer_merge_log l
              ON l.merged_customer_id = c.id AND l.merged_office_id = c.office_id
             AND l.office_id = :officeId
            WHERE c.office_id = :officeId AND c.merged_member AND %s %s
            UNION
            SELECT l.primary_customer_id
            FROM member_up u
            JOIN customer_merge_log l ON l.merged_customer_id = u.node AND l.office_id = :officeId
        )
        """
            .formatted(
                oneDigitMatch("c"), otherRole(filter) ? "AND NOT l.merged_role_relation" : "");
  }

  private String oneDigitCountSql(ListFilter filter, Map<String, Object> params) {
    return """
    (SELECT count(*) FROM customer_exact_search_row c
            WHERE c.office_id = :officeId AND c.archived = :archived
              AND NOT c.merged_member AND %s)
         + (SELECT count(*) FROM (%s) roots
            CROSS JOIN LATERAL (
                SELECT 1 FROM customer_exact_search_row c
                WHERE c.id = roots.node AND c.office_id = :officeId
                  AND c.archived = :archived AND NOT %s
                OFFSET 0
            ) matching_root)
    """
        .formatted(oneDigitMatch("c"), mergedMemberRoots(filter, params), oneDigitMatch("c"));
  }

  private String listWhere(long officeId, ListFilter filter, Map<String, Object> params) {
    return listWhere(officeId, filter, params, true);
  }

  private String orderedWalkWhere(long officeId, ListFilter filter, Map<String, Object> params) {
    return listWhere(officeId, filter, params, !digitPairKeyword(filter));
  }

  private static boolean digitPairKeyword(ListFilter filter) {
    return filter.keyword() != null
        && filter.keyword().replaceAll("\\D", "").length() == 2
        && filter.keyword().length() >= 3;
  }

  private String listWhere(
      long officeId, ListFilter filter, Map<String, Object> params, boolean indexedKeyword) {
    params.put("officeId", officeId);
    StringBuilder where =
        new StringBuilder(
            " WHERE c.office_id = :officeId AND NOT EXISTS (SELECT 1 FROM customer_merge_log l"
                + " WHERE l.merged_customer_id = c.id)");
    where.append(filter.archived() ? " AND c.deleted_at IS NOT NULL" : " AND c.deleted_at IS NULL");
    if (filter.keyword() != null) {
      where.append(" AND (");
      where.append(directKeyword(filter, params, "c", indexedKeyword));
      where.append(" OR c.id IN (").append(mergedMemberRoots(filter, params)).append("))");
    }
    if (filter.role() != null) {
      where.append(roleClause(filter.role()));
    }
    return where.toString();
  }

  private String baseWhere(ListFilter filter) {
    String notMerged =
        otherRole(filter)
            ? " AND c.id NOT IN (SELECT merged_customer_id FROM merged_ids)"
            : " AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id ="
                + " c.id)";
    return " WHERE c.office_id = :officeId"
        + notMerged
        + (filter.archived() ? " AND c.deleted_at IS NOT NULL" : " AND c.deleted_at IS NULL");
  }

  private String keywordBranches(ListFilter filter, Map<String, Object> params, String columns) {
    return directBranch(filter, params, columns)
        + " UNION ALL "
        + mergedBranch(filter, params, columns);
  }

  private String probeBranches(
      ListFilter filter,
      Map<String, Object> params,
      String columns,
      String limitParam,
      boolean reuseMembers,
      String probeDigits) {
    String direct;
    if (reuseMembers) {
      direct = "SELECT " + columns + " FROM keyword_members c" + baseWhere(filter);
    } else if (contiguousDigits(filter, probeDigits)) {
      direct = smallOfficeDigitProbe(filter, params, columns, probeDigits);
    } else {
      direct = directBranch(filter, params, columns);
    }
    return "("
        + direct
        + " LIMIT :"
        + limitParam
        + ") UNION ALL ("
        + mergedBranch(filter, params, columns)
        + ")";
  }

  private static boolean contiguousDigits(ListFilter filter, String digits) {
    return digits.length() >= 4 && filter.keyword().contains(digits);
  }

  // 숫자가 붙어 있으면 전화 원문 일치도 첫·끝 두 자리 조각을 모두 포함한다.
  // 조각은 서로 다른 번호에 있을 수도 있어, 후보만 좁히고 원본에서 다시 판정한다.
  private String smallOfficeDigitProbe(
      ListFilter filter, Map<String, Object> params, String columns, String digits) {
    int bits = 0;
    for (int i = 0; i < digits.length(); i++) {
      bits |= 1 << (digits.charAt(i) - '0');
    }
    params.put("requiredBits", bits);
    params.put("probeDigits", digits);
    params.put("firstPair", Integer.parseInt(digits.substring(0, 2)));
    params.put("lastPair", Integer.parseInt(digits.substring(digits.length() - 2)));
    return """
    SELECT %s FROM (
      SELECT r.id FROM customer_exact_search_row r
      WHERE r.office_id = :officeId AND NOT r.archived
        AND (strpos(r.name_folded, :probeDigits) > 0 OR r.phone_pair_keys IS NULL
             OR ((r.phone_digit_bits & :requiredBits) = :requiredBits
                 AND CAST(:firstPair AS smallint) = ANY(r.phone_pair_keys)
                 AND CAST(:lastPair AS smallint) = ANY(r.phone_pair_keys)))
      OFFSET 0
    ) candidates CROSS JOIN LATERAL (
      SELECT m.* FROM customer m WHERE m.id = candidates.id AND m.office_id = :officeId OFFSET 0
    ) c
    %s AND (%s)
    """
        .formatted(columns, baseWhere(filter), directKeyword(filter, params, "c", false));
  }

  private String directBranch(ListFilter filter, Map<String, Object> params, String columns) {
    // 소수의 OTHER 후보를 부분 색인으로 읽을 때 행마다 모든 전화 조각을 생성하지 않는다.
    // 넓은 범위는 기존 GIN 검색을 유지한다.
    boolean narrow = narrowOther(filter, params);
    if (!narrow
        && otherRole(filter)
        && supportsExactDigitPair(filter)
        && digitPairIsAdjacent(filter)) {
      return "SELECT "
          + columns
          + " FROM customer c"
          + indexedOtherDigitPairWhere(filter, roleOf(filter));
    }
    // 활성 OTHER 후보가 사무소 기준을 넘으면 활성 고객 전체도 그 기준을 넘는다.
    boolean provenLarge =
        narrowOtherLimit >= smallOfficeLimit && Boolean.FALSE.equals(params.get(NARROW_OTHER));
    boolean small = !narrow && !provenLarge && smallOffice(params);
    // 고객이 적은 사무소는 모든 사무소에 걸친 부분 문자열 색인을 훑지 않고 그 사무소 행만 읽어 거른다.
    String source =
        small
            ? " FROM (SELECT * FROM customer c WHERE c.office_id = :officeId AND c.deleted_at IS"
                + (filter.archived() ? " NOT NULL" : " NULL")
                + " OFFSET 0) c"
            : " FROM customer c";
    return "SELECT "
        + columns
        + source
        + baseWhere(filter)
        + " AND ("
        + directKeyword(filter, params, "c", !narrow && !small)
        + ")"
        + roleOf(filter);
  }

  private boolean smallOffice(Map<String, Object> params) {
    if (params.get(SMALL_OFFICE) instanceof Boolean known) {
      return known;
    }
    Long officeRows =
        jdbcClient
            .sql(
                summaryOrProbe(
                    "active_count",
                    "active_delta",
                    "SELECT count(*) FROM (SELECT 1 FROM customer c WHERE c.office_id = :officeId"
                        + " AND c.deleted_at IS NULL LIMIT :probe) office_rows"))
            .param("officeId", params.get("officeId"))
            .param("probe", smallOfficeLimit + 1)
            .query(Long.class)
            .single();
    boolean small = officeRows != null && officeRows <= smallOfficeLimit;
    params.put(SMALL_OFFICE, small);
    return small;
  }

  // 요약이 유효하면 사무소별 요약과 아직 합치지 않은 변동분만 읽고, 아니면 기존 탐침으로 센다.
  private static String summaryOrProbe(String countColumn, String deltaColumn, String probeSql) {
    return "SELECT CASE WHEN (SELECT valid FROM customer_summary_state) THEN"
        + " GREATEST(0, LEAST(:probe, (SELECT coalesce(max(s."
        + countColumn
        + "), 0) FROM customer_summary_count s WHERE s.office_id = :officeId)"
        + " + (SELECT coalesce(sum(d."
        + deltaColumn
        + "), 0) FROM customer_summary_delta d WHERE d.office_id = :officeId)))"
        + " ELSE ("
        + probeSql
        + ") END";
  }

  private boolean narrowOther(ListFilter filter, Map<String, Object> params) {
    if (!otherRole(filter) || filter.keyword() == null || filter.archived()) {
      return false;
    }
    if (params.get(NARROW_OTHER) instanceof Boolean known) {
      return known;
    }
    Long withoutRelation =
        jdbcClient
            .sql(
                summaryOrProbe(
                    "no_relation_count",
                    "no_relation_delta",
                    "SELECT count(*) FROM (SELECT 1 FROM customer c WHERE c.office_id = :officeId"
                        + " AND NOT c.has_role_relation AND c.deleted_at IS NULL LIMIT :probe)"
                        + " without_relation"))
            .param("officeId", params.get("officeId"))
            .param("probe", narrowOtherLimit + 1)
            .query(Long.class)
            .single();
    boolean narrow = withoutRelation != null && withoutRelation <= narrowOtherLimit;
    params.put(NARROW_OTHER, narrow);
    return narrow;
  }

  private String mergedBranch(ListFilter filter, Map<String, Object> params, String columns) {
    String notDirectMatch = " AND (" + directKeyword(filter, params, "c", false) + ") IS NOT TRUE";
    String roots = mergedMemberRoots(filter, params);
    if (otherRole(filter) || (filter.role() == null && params.containsKey("countProbe"))) {
      // 검색으로 이미 찾은 병합 대표만 읽는다. 직접 검색용 부분 색인으로 사무소 전체를 읽지 않는다.
      return "SELECT "
          + columns
          + " FROM ("
          + roots
          + ") roots CROSS JOIN LATERAL ("
          + "SELECT c.* FROM customer c WHERE c.id = roots.node AND c.office_id = :officeId"
          + (filter.archived() ? " AND c.deleted_at IS NOT NULL" : " AND c.deleted_at IS NULL")
          + notDirectMatch
          + roleOf(filter)
          + " OFFSET 0) c";
    }
    return "SELECT "
        + columns
        + " FROM customer c"
        + baseWhere(filter)
        + notDirectMatch
        + " AND c.id IN ("
        + roots
        + ")"
        + roleOf(filter);
  }

  private static String roleOf(ListFilter filter) {
    return filter.role() == null ? "" : roleClause(filter.role());
  }

  private String mergedMemberRoots(ListFilter filter, Map<String, Object> params) {
    return "SELECT u.node FROM member_up u WHERE NOT EXISTS (SELECT 1"
        + " FROM customer_merge_log x WHERE x.merged_customer_id = u.node)";
  }

  private String directKeyword(
      ListFilter filter, Map<String, Object> params, String alias, boolean indexed) {
    params.put("kw", "%" + escapeLike(filter.keyword().toLowerCase()) + "%");
    String digits = filter.keyword().replaceAll("\\D", "");
    String phoneClause = "";
    if (digits.length() == 1) {
      params.put("singleDigit", digits);
      phoneClause =
          " OR strpos(coalesce(%s.phone, ''), :singleDigit) > 0"
              + " OR strpos(coalesce(%s.secondary_phone, ''), :singleDigit) > 0";
    } else if (indexed && digits.length() == 2 && filter.keyword().length() >= 3) {
      params.put("digitPair", Integer.parseInt(digits));
      phoneClause =
          " OR customer_phone_digit_pairs(%s.phone) @> ARRAY[CAST(:digitPair AS smallint)]"
              + " OR customer_phone_digit_pairs(%s.secondary_phone) @>"
              + " ARRAY[CAST(:digitPair AS smallint)]";
    } else if (!indexed && !digits.isEmpty() && digits.length() <= MAX_PHONE_DIGITS) {
      // 전화번호에서 숫자 사이의 비숫자를 건너뛰면 숫자만 남긴 부분 검색과 결과가 같다.
      params.put("digitPattern", String.join("\\D*", digits.split("")));
      phoneClause =
          " OR coalesce(%s.phone, '') ~ :digitPattern"
              + " OR coalesce(%s.secondary_phone, '') ~ :digitPattern";
    } else if (!digits.isEmpty()) {
      params.put("kwDigits", "%" + digits + "%");
      phoneClause = NORMALIZED_PHONE_CLAUSE;
    }
    String text = textKeyword(alias);
    return digits.length() == 1
        ? phoneClause.substring(" OR ".length()).replace("%s", alias) + " OR " + text
        : text + phoneClause.replace("%s", alias);
  }

  private static String textKeyword(String alias) {
    return ("lower(%s.name) LIKE :kw ESCAPE '\\' OR lower(coalesce(%s.phone, '')) LIKE :kw ESCAPE"
            + " '\\'")
        .replace("%s", alias);
  }

  private static String roleClause(String role) {
    String demand =
        "c.id IN (SELECT d.customer_id FROM customer_demand_condition d JOIN customer dc ON dc.id ="
            + " d.customer_id WHERE dc.office_id = :officeId AND d.deleted_at IS NULL UNION ALL"
            + " SELECT cl.root_id FROM closure cl JOIN customer_demand_condition d"
            + " ON d.customer_id = cl.member_id AND d.deleted_at IS NULL)";
    String occupant = partyRole("OCCUPANT");
    return switch (role) {
      case "DEMAND" -> " AND " + demand;
      case "OWNER" -> " AND " + indexedOwnerRole();
      case "OCCUPANT" -> " AND " + occupant;
      default -> " AND NOT c.has_role_relation" + OTHER_MERGED_ROOT_EXCLUSION;
    };
  }

  private static String partyRole(String role) {
    return "c.id IN (SELECT oo.customer_id FROM property_owner_occupant oo WHERE oo.office_id ="
        + " :officeId AND oo.role = '"
        + role
        + "' UNION ALL SELECT cl.root_id FROM closure cl JOIN property_owner_occupant oo ON"
        + " oo.customer_id = cl.member_id WHERE oo.role = '"
        + role
        + "')";
  }

  private static String indexedOwnerRole() {
    return "(EXISTS (SELECT 1 FROM property_owner_occupant oo WHERE oo.customer_id = c.id"
        + " AND oo.office_id = :officeId AND oo.role = 'OWNER') OR c.id IN (SELECT cl.root_id"
        + " FROM closure cl JOIN property_owner_occupant oo ON oo.customer_id = cl.member_id"
        + " WHERE cl.member_id <> cl.root_id AND oo.office_id = :officeId AND oo.role = 'OWNER'))";
  }

  public Map<Long, RoleFlags> findRoles(long officeId, Collection<Long> customerIds) {
    Map<Long, RoleFlags> roles = new LinkedHashMap<>();
    if (customerIds.isEmpty()) {
      return roles;
    }
    jdbcClient
        .sql(
            CLOSURE_OF_IDS
                + "SELECT c.id, EXISTS (SELECT 1 FROM closure cl JOIN customer_demand_condition d"
                + " ON d.customer_id = cl.member_id AND d.deleted_at IS NULL"
                + " WHERE cl.root_id = c.id), EXISTS (SELECT 1"
                + " FROM closure cl JOIN property_owner_occupant oo ON oo.customer_id ="
                + " cl.member_id WHERE cl.root_id = c.id AND oo.role = 'OWNER'), EXISTS (SELECT 1"
                + " FROM closure cl JOIN property_owner_occupant oo ON oo.customer_id ="
                + " cl.member_id WHERE cl.root_id = c.id AND oo.role = 'OCCUPANT') FROM customer c"
                + " WHERE c.id IN (:ids)")
        .param("officeId", officeId)
        .param("ids", customerIds)
        .query(
            (rs, rowNum) ->
                Map.entry(
                    rs.getLong(1),
                    new RoleFlags(rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4))))
        .list()
        .forEach(entry -> roles.put(entry.getKey(), entry.getValue()));
    return roles;
  }

  public RoleFlags findRoles(Collection<Long> memberIds) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM customer_demand_condition WHERE customer_id IN (:ids) AND"
                + " deleted_at IS NULL), EXISTS (SELECT 1 FROM property_owner_occupant WHERE"
                + " customer_id IN (:ids) AND role = 'OWNER'), EXISTS (SELECT 1 FROM"
                + " property_owner_occupant WHERE customer_id IN (:ids) AND role = 'OCCUPANT')")
        .param("ids", memberIds)
        .query((rs, rowNum) -> new RoleFlags(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3)))
        .single();
  }

  public record ContactDates(Instant lastContactAt, LocalDate nextContactOn) {}

  public Map<Long, ContactDates> findContactDates(
      long officeId, Collection<Long> customerIds, Long sharedViewer) {
    Map<Long, ContactDates> dates = new LinkedHashMap<>();
    customerIds.forEach(id -> dates.put(id, new ContactDates(null, null)));
    if (customerIds.isEmpty()) {
      return dates;
    }
    Map<String, Object> params = new HashMap<>(Map.of("officeId", officeId, "ids", customerIds));
    if (sharedViewer != null) {
      params.put("taskViewer", sharedViewer);
    }
    jdbcClient
        .sql(
            CLOSURE_OF_IDS
                + "SELECT c.id, (SELECT max(k.occurred_at) FROM closure cl CROSS JOIN LATERAL"
                + " (SELECT x.occurred_at FROM customer_consultation x WHERE x.customer_id ="
                + " cl.member_id ORDER BY x.occurred_at DESC, x.id DESC LIMIT 1) k WHERE"
                + " cl.root_id = c.id) AS last_contact, (SELECT min(n.due_date) FROM closure cl"
                + " CROSS JOIN LATERAL (SELECT t.due_date FROM task t WHERE t.related_customer_id ="
                + " cl.member_id AND t.office_id = :officeId AND t.task_kind = 'RECONTACT' AND"
                + " t.status = 'TODO'"
                + SharedTaskVisibility.condition(sharedViewer)
                + " ORDER BY t.due_date LIMIT 1) n WHERE cl.root_id = c.id) AS next_contact FROM"
                + " customer c WHERE c.id IN (:ids)")
        .params(params)
        .query(
            (rs, rowNum) -> {
              Timestamp last = rs.getTimestamp("last_contact");
              return Map.entry(
                  rs.getLong("id"),
                  new ContactDates(
                      last == null ? null : last.toInstant(),
                      rs.getObject("next_contact", LocalDate.class)));
            })
        .list()
        .forEach(entry -> dates.put(entry.getKey(), entry.getValue()));
    return dates;
  }

  public List<RelatedProperty> findRelatedProperties(Collection<Long> customerIds) {
    List<RelatedProperty> rows = new ArrayList<>();
    rows.addAll(
        jdbcClient
            .sql(
                "SELECT oo.property_id, p.name, oo.role, oo.start_date, oo.end_date, oo.id,"
                    + " (oo.confirmed_at IS NOT NULL) FROM property_owner_occupant oo JOIN"
                    + " property p ON p.id = oo.property_id WHERE oo.customer_id IN (:ids)")
            .param("ids", customerIds)
            .query(
                (rs, rowNum) ->
                    new RelatedProperty(
                        rs.getLong(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getObject(4, LocalDate.class),
                        rs.getObject(5, LocalDate.class),
                        rs.getLong(6),
                        null,
                        null,
                        rs.getBoolean(7)))
            .list());
    rows.addAll(
        jdbcClient
            .sql(
                "SELECT i.property_id, p.name, i.start_date, i.end_date, i.id, i.note FROM"
                    + " customer_property_interest i JOIN property p ON p.id = i.property_id WHERE"
                    + " i.customer_id IN (:ids)")
            .param("ids", customerIds)
            .query(
                (rs, rowNum) ->
                    new RelatedProperty(
                        rs.getLong(1),
                        rs.getString(2),
                        "INTEREST",
                        rs.getObject(3, LocalDate.class),
                        rs.getObject(4, LocalDate.class),
                        null,
                        rs.getLong(5),
                        rs.getString(6),
                        false))
            .list());
    rows.sort(
        (a, b) -> {
          int byStart = b.startDate().compareTo(a.startDate());
          if (byStart != 0) {
            return byStart;
          }
          long aId = a.linkId() != null ? a.linkId() : a.interestId();
          long bId = b.linkId() != null ? b.linkId() : b.interestId();
          return Long.compare(bId, aId);
        });
    return rows;
  }

  public List<ConditionRow> findConditions(Collection<Long> customerIds) {
    return jdbcClient
        .sql(
            "SELECT id, customer_id, deal_type, category_id, price_min, price_max, deposit_min,"
                + " deposit_max, rent_min, rent_max, area_min, area_max, move_in_date, created_at,"
                + " ended_at, end_reason FROM customer_demand_condition"
                + " WHERE customer_id IN (:ids) AND deleted_at IS NULL ORDER BY id")
        .param("ids", customerIds)
        .query(this::mapCondition)
        .list();
  }

  public java.util.Optional<ConditionRow> findCondition(long conditionId) {
    return jdbcClient
        .sql(
            "SELECT id, customer_id, deal_type, category_id, price_min, price_max,"
                + " deposit_min, deposit_max, rent_min, rent_max, area_min, area_max,"
                + " move_in_date, created_at, ended_at, end_reason FROM customer_demand_condition"
                + " WHERE id = :id AND deleted_at IS NULL")
        .param("id", conditionId)
        .query(this::mapCondition)
        .optional();
  }

  private ConditionRow mapCondition(ResultSet rs, int rowNum) throws SQLException {
    return new ConditionRow(
        rs.getLong(1),
        rs.getLong(2),
        rs.getString(3),
        (Long) rs.getObject(4),
        (Long) rs.getObject(5),
        (Long) rs.getObject(6),
        (Long) rs.getObject(7),
        (Long) rs.getObject(8),
        (Long) rs.getObject(9),
        (Long) rs.getObject(10),
        rs.getBigDecimal(11),
        rs.getBigDecimal(12),
        rs.getObject(13, LocalDate.class),
        instant(rs, 14),
        instant(rs, 15),
        rs.getString(16));
  }

  public List<RegionRow> findRegions(Collection<Long> conditionIds) {
    if (conditionIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            "SELECT id, demand_condition_id, region_name FROM customer_demand_region WHERE"
                + " demand_condition_id IN (:ids) ORDER BY id")
        .param("ids", conditionIds)
        .query((rs, rowNum) -> new RegionRow(rs.getLong(1), rs.getLong(2), rs.getString(3)))
        .list();
  }

  public void replaceRegions(long conditionId, List<String> regions) {
    jdbcClient
        .sql("DELETE FROM customer_demand_region WHERE demand_condition_id = :id")
        .param("id", conditionId)
        .update();
    for (String region : regions) {
      jdbcClient
          .sql(
              "INSERT INTO customer_demand_region (demand_condition_id, region_name) VALUES (:id,"
                  + " :name)")
          .param("id", conditionId)
          .param("name", region)
          .update();
    }
  }

  public List<ContractRow> findContracts(long officeId, Collection<Long> customerIds) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT ON (c.id) c.id, c.property_id, p.name, c.deal_type,"
                + " c.contract_status, c.signed_date, c.lease_start_date, c.lease_end_date FROM"
                + " contract_party cp JOIN contract c ON c.id = cp.contract_id JOIN property p ON"
                + " p.id = c.property_id WHERE cp.customer_id IN (:ids) AND cp.removed_at IS NULL"
                + " AND c.office_id = :officeId ORDER BY c.id")
        .param("ids", customerIds)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) ->
                new ContractRow(
                    rs.getLong(1),
                    rs.getLong(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getObject(6, LocalDate.class),
                    rs.getObject(7, LocalDate.class),
                    rs.getObject(8, LocalDate.class)))
        .list();
  }

  public List<ConsultationRow> findConsultations(Collection<Long> customerIds) {
    return jdbcClient
        .sql(
            "SELECT cc.id, cc.customer_id, cc.consultation_type, cc.occurred_at, cc.content,"
                + " cc.author_membership_id, u.name, (u.account_status = 'WITHDRAWN'),"
                + " m.withdrawn_alias_no, (SELECT count(*) FROM customer_consultation_revision r"
                + " WHERE r.consultation_id = cc.id), cc.created_at, cc.updated_at, cc.version,"
                + " cc.contact_method FROM customer_consultation cc JOIN office_membership m ON"
                + " m.id ="
                + " cc.author_membership_id JOIN app_user u ON u.id = m.user_id WHERE"
                + " cc.customer_id IN (:ids) ORDER BY cc.occurred_at DESC, cc.id DESC")
        .param("ids", customerIds)
        .query(this::mapConsultation)
        .list();
  }

  public ConsultationRow mapConsultation(ResultSet rs, int rowNum) throws SQLException {
    return new ConsultationRow(
        rs.getLong(1),
        rs.getLong(2),
        rs.getString(3),
        instant(rs, 4),
        rs.getString(5),
        rs.getLong(6),
        rs.getString(7),
        rs.getBoolean(8),
        (Integer) rs.getObject(9),
        rs.getInt(10),
        instant(rs, 11),
        instant(rs, 12),
        rs.getLong(13),
        rs.getString(14));
  }

  public List<VisitRow> findVisits(long officeId, Collection<Long> customerIds) {
    return jdbcClient
        .sql(
            "SELECT vc.id, vc.status, vc.period_start_date, vc.period_end_date, (SELECT count(*)"
                + " FROM visit_candidate_property cp WHERE cp.coordination_id = vc.id),"
                + " vc.record_origin IS NOT NULL FROM visit_coordination vc WHERE vc.id IN (SELECT"
                + " own.id FROM visit_coordination own WHERE own.customer_id IN (:ids) UNION SELECT"
                + " m.coordination_id FROM visit_coordination_companion m WHERE m.customer_id IN"
                + " (:ids)) AND vc.office_id = :officeId ORDER BY vc.id DESC")
        .param("ids", customerIds)
        .param("officeId", officeId)
        .query(
            (rs, rowNum) ->
                new VisitRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getObject(3, LocalDate.class),
                    rs.getObject(4, LocalDate.class),
                    rs.getInt(5),
                    rs.getBoolean(6)))
        .list();
  }

  public List<TaskRow> findTasks(long officeId, Collection<Long> customerIds, Long sharedViewer) {
    Map<String, Object> params = new HashMap<>(Map.of("ids", customerIds, "officeId", officeId));
    if (sharedViewer != null) {
      params.put("taskViewer", sharedViewer);
    }
    return jdbcClient
        .sql(
            "SELECT t.id, t.title, t.due_date, t.status, t.task_kind FROM task t WHERE"
                + " t.related_customer_id IN (:ids) AND t.office_id = :officeId AND t.status <>"
                + " 'CANCELLED'"
                + SharedTaskVisibility.condition(sharedViewer)
                + " ORDER BY t.due_date, t.id")
        .params(params)
        .query(
            (rs, rowNum) ->
                new TaskRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getObject(3, LocalDate.class),
                    rs.getString(4),
                    rs.getString(5)))
        .list();
  }

  public boolean isDeletable(Collection<Long> customerIds) {
    List<String> checks =
        List.of(
            "property_owner_occupant",
            "customer_property_interest",
            "customer_demand_condition",
            "customer_consultation",
            "visit_coordination",
            "contract_party",
            "task");
    for (String table : checks) {
      String column = table.equals("task") ? "related_customer_id" : "customer_id";
      Boolean found =
          jdbcClient
              .sql("SELECT EXISTS (SELECT 1 FROM " + table + " WHERE " + column + " IN (:ids))")
              .param("ids", customerIds)
              .query(Boolean.class)
              .single();
      if (Boolean.TRUE.equals(found)) {
        return false;
      }
    }
    return !Boolean.TRUE.equals(
        jdbcClient
            .sql(
                "SELECT EXISTS (SELECT 1 FROM customer_merge_log WHERE primary_customer_id IN"
                    + " (:ids) OR merged_customer_id IN (:ids))")
            .param("ids", customerIds)
            .query(Boolean.class)
            .single());
  }

  public void deleteCustomerRows(long customerId) {
    jdbcClient
        .sql("DELETE FROM entity_lifecycle_event WHERE customer_id = :id")
        .param("id", customerId)
        .update();
    jdbcClient
        .sql("DELETE FROM customer WHERE id = :id RETURNING office_id")
        .param("id", customerId)
        .query(Long.class)
        .optional()
        .ifPresent(office -> RecentRecords.forget(jdbcClient, "CUSTOMER", office, customerId));
  }

  public List<DuplicateRow> findDuplicates(long officeId, String name, String phone) {
    String digits = phone.replaceAll("\\D", "");
    String same =
        "lower(regexp_replace(m.name, '\\s+', '', 'g')) = :name AND"
            + " (regexp_replace(coalesce(m.phone, ''), '\\D', '', 'g') = :digits OR"
            + " regexp_replace(coalesce(m.secondary_phone, ''), '\\D', '', 'g') = :digits)";
    return jdbcClient
        .sql(
            MERGE_CLOSURE
                + "SELECT DISTINCT c.id, c.name, c.is_corporation, c.phone, c.deleted_at,"
                + " c.managing_membership_id FROM customer c WHERE c.office_id = :officeId AND NOT"
                + " EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id)"
                + " AND c.id IN (SELECT m.id FROM customer m WHERE m.office_id = :officeId AND "
                + same
                + " UNION SELECT cl.root_id FROM closure cl JOIN customer m ON m.id = cl.member_id"
                + " WHERE m.id <> cl.root_id AND "
                + same
                + ") ORDER BY c.id")
        .param("officeId", officeId)
        .param("name", name.replaceAll("\\s+", "").toLowerCase())
        .param("digits", digits)
        .query(
            (rs, rowNum) ->
                new DuplicateRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getBoolean(3),
                    rs.getString(4),
                    instant(rs, 5),
                    rs.getLong(6)))
        .list();
  }

  public List<CandidateRow> findCandidateProperties(
      long officeId, ConditionRow condition, List<String> regions) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("dealType", condition.dealType());
    StringBuilder sql =
        new StringBuilder(
            "SELECT p.id, p.name, o.deal_type, o.deposit_amount, o.sale_price,"
                + " o.monthly_rent_amount FROM property p JOIN property_offer o ON o.property_id"
                + " = p.id WHERE p.office_id = :officeId AND p.deleted_at IS NULL AND o.status IN"
                + " ('AVAILABLE','NEGOTIATING') AND o.deal_type = :dealType");
    if (condition.categoryId() != null) {
      params.put("categoryId", condition.categoryId());
      sql.append(" AND p.category_id = :categoryId");
    }
    rangeClause(sql, params, "o.sale_price", "price", condition.priceMin(), condition.priceMax());
    rangeClause(
        sql, params, "o.deposit_amount", "deposit", condition.depositMin(), condition.depositMax());
    rangeClause(
        sql, params, "o.monthly_rent_amount", "rent", condition.rentMin(), condition.rentMax());
    if (condition.areaMin() != null) {
      params.put("areaMin", condition.areaMin());
      sql.append(" AND p.exclusive_area_sqm >= :areaMin");
    }
    if (condition.areaMax() != null) {
      params.put("areaMax", condition.areaMax());
      sql.append(" AND p.exclusive_area_sqm <= :areaMax");
    }
    if (!regions.isEmpty()) {
      sql.append(" AND (");
      for (int i = 0; i < regions.size(); i++) {
        params.put("region" + i, "%" + escapeLike(regions.get(i).toLowerCase()) + "%");
        sql.append(i == 0 ? "" : " OR ")
            .append("lower(coalesce(p.address, '')) LIKE :region")
            .append(i)
            .append(" ESCAPE '\\'");
      }
      sql.append(")");
    }
    params.put("conditionId", condition.conditionId());
    sql.append(
        " AND NOT EXISTS (SELECT FROM demand_match_exclusion x WHERE x.demand_condition_id ="
            + " :conditionId AND x.property_id = p.id AND x.restored_at IS NULL)");
    sql.append(" ORDER BY p.updated_at DESC, p.id DESC LIMIT 200");
    return jdbcClient
        .sql(sql.toString())
        .params(params)
        .query(
            (rs, rowNum) ->
                new CandidateRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    (Long) rs.getObject(4),
                    (Long) rs.getObject(5),
                    (Long) rs.getObject(6)))
        .list();
  }

  private static void rangeClause(
      StringBuilder sql,
      Map<String, Object> params,
      String column,
      String key,
      Long min,
      Long max) {
    if (min != null) {
      params.put(key + "Min", min);
      sql.append(" AND ").append(column).append(" >= :").append(key).append("Min");
    }
    if (max != null) {
      params.put(key + "Max", max);
      sql.append(" AND ").append(column).append(" <= :").append(key).append("Max");
    }
  }

  public record RevisionRow(
      Instant previousOccurredAt,
      String previousContent,
      String previousConsultationType,
      String correctedBy,
      boolean correctorWithdrawn,
      Integer correctorAliasNo,
      Instant correctedAt,
      String correctionReason,
      String previousContactMethod) {}

  public List<Long> firstInquiryIds(Collection<Long> customerIds) {
    return jdbcClient
        .sql(
            "SELECT id FROM customer_consultation WHERE customer_id IN (:ids) AND"
                + " consultation_type = 'FIRST_INQUIRY' ORDER BY id")
        .param("ids", customerIds)
        .query(Long.class)
        .list();
  }

  public java.util.Optional<Long> findConsultationCustomerId(long consultationId, long officeId) {
    return jdbcClient
        .sql(
            "SELECT cc.customer_id FROM customer_consultation cc JOIN customer c ON c.id ="
                + " cc.customer_id WHERE cc.id = :id AND c.office_id = :officeId")
        .param("id", consultationId)
        .param("officeId", officeId)
        .query(Long.class)
        .optional();
  }

  private static String visitsOf(String customers) {
    return "SELECT id FROM visit_coordination WHERE customer_id IN (:"
        + customers
        + ") UNION SELECT coordination_id FROM visit_coordination_companion WHERE customer_id IN (:"
        + customers
        + ")";
  }

  public boolean hasScheduleOverlap(Collection<Long> first, Collection<Long> second) {
    return Boolean.TRUE.equals(
        jdbcClient
            .sql(
                "SELECT EXISTS (SELECT 1 FROM visit_schedule_item x JOIN visit_coordination cx ON"
                    + " cx.id = x.coordination_id JOIN visit_schedule_item y ON y.id <> x.id JOIN"
                    + " visit_coordination cy ON cy.id = y.coordination_id WHERE cx.id IN ("
                    + visitsOf("first")
                    + ") AND cy.id IN ("
                    + visitsOf("second")
                    + ") AND x.result = 'SCHEDULED' AND"
                    + " y.result = 'SCHEDULED' AND x.scheduled_start_at IS NOT NULL AND"
                    + " y.scheduled_start_at IS NOT NULL AND x.scheduled_end_at IS NOT NULL AND"
                    + " y.scheduled_end_at IS NOT NULL AND x.coordination_id <> y.coordination_id"
                    + " AND x.scheduled_start_at < GREATEST(y.scheduled_end_at, y.travel_ends_at)"
                    + " AND y.scheduled_start_at < GREATEST(x.scheduled_end_at,"
                    + " x.travel_ends_at))")
            .param("first", first)
            .param("second", second)
            .query(Boolean.class)
            .single());
  }

  public List<RevisionRow> findRevisions(long consultationId) {
    return jdbcClient
        .sql(
            "SELECT r.previous_occurred_at, r.previous_content, r.previous_consultation_type,"
                + " u.name, (u.account_status = 'WITHDRAWN'), m.withdrawn_alias_no,"
                + " r.corrected_at, r.correction_reason, r.previous_contact_method"
                + " FROM customer_consultation_revision r"
                + " JOIN office_membership m ON m.id = r.corrected_by_membership_id JOIN app_user u"
                + " ON u.id = m.user_id WHERE r.consultation_id = :id ORDER BY r.id")
        .param("id", consultationId)
        .query(
            (rs, rowNum) ->
                new RevisionRow(
                    instant(rs, 1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getBoolean(5),
                    (Integer) rs.getObject(6),
                    instant(rs, 7),
                    rs.getString(8),
                    rs.getString(9)))
        .list();
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  private static Instant instant(ResultSet rs, int column) throws SQLException {
    OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
    return value == null ? null : value.toInstant();
  }
}
