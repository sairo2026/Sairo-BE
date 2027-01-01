package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.customer.repository.DemandMatchRepository;
import com.sairo.be.domain.customer.repository.FieldSearchRepository;
import com.sairo.be.domain.customer.service.DemandMatchService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.HeldTable;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.TableReads;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class DemandMatchIntegrationTest extends CustomerIntegrationTestBase {

  private static final int MATCH_SCAN_ROWS = 10_000;

  private static final int WINDOW = 2_000;

  @Autowired private PlatformTransactionManager transactions;
  @Autowired private DemandMatchRepository matchRepository;
  @Autowired private DemandMatchService matchService;
  @Autowired private FieldSearchRepository searchRepository;
  @Autowired private CustomerReadRepository customerReadRepository;

  private TestData.Staff owner;
  private Cookie cookie;
  private long office;
  private long manager;

  @BeforeEach
  void setUp() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    office = owner.office().getId();
    manager = owner.membership().getId();
  }

  private long property(String name, String address, String area, String moveIn) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
                + " managing_membership_id, registration_stage, exclusive_area_sqm, move_in_date)"
                + " VALUES (?, ?, ?, ?, 'VACANT', ?, 'ACTIVE', ?, ?) RETURNING id",
            Long.class,
            office,
            categoryIdOf("OFFICETEL"),
            name,
            address,
            manager,
            area == null ? null : new BigDecimal(area),
            moveIn == null ? null : LocalDate.parse(moveIn));
    return id == null ? -1 : id;
  }

  private long condition(long customer, String body) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs("/api/customers/" + customer + "/demand-conditions", body, cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("conditionId")
        .longValue();
  }

  private JsonNode get(String url) throws Exception {
    return get(url, cookie);
  }

  private JsonNode get(String url, Cookie viewer) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(url, viewer)).andExpect(status().isOk()).andReturn());
  }

  private JsonNode properties(long condition) throws Exception {
    return get("/api/demand-conditions/" + condition + "/matching-properties");
  }

  private JsonNode customers(long property) throws Exception {
    return get("/api/properties/" + property + "/matching-customers");
  }

  private static List<Long> ids(JsonNode page, String field) {
    List<Long> ids = new ArrayList<>();
    page.get("items").forEach(item -> ids.add(item.get(field).longValue()));
    return ids;
  }

  private static Map<String, String> reasons(JsonNode item) {
    Map<String, String> reasons = new LinkedHashMap<>();
    item.get("reasons")
        .forEach(
            reason ->
                reasons.put(reason.get("criterion").asString(), reason.get("result").asString()));
    return reasons;
  }

  @Test
  void 양쪽_방향이_같은_짝과_같은_이유를_돌려주고_어긋난_조건은_빠지며_모르는_값은_확인으로_표시한다() throws Exception {
    long exact = property("모두 맞음", "서울특별시 마포구 합정동 1", "40.00", "2027-01-15");
    long unknown = property("값 없음", "서울 마포구 망원동 2", null, null);
    long late = property("늦은 입주", "서울 마포구 3", "40.00", "2027-06-01");
    long negotiable = property("협의 입주", "서울 마포구 4", "40.00", "2027-06-01");
    jdbcTemplate.update("UPDATE property SET move_in_negotiable = true WHERE id = ?", negotiable);
    long small = property("좁음", "서울 마포구 5", "20.00", "2027-01-15");
    long region = property("다른 구", "서울 성동구 6", "40.00", "2027-01-15");
    long price = property("비쌈", "서울 마포구 7", "40.00", "2027-01-15");
    long closed = property("거래 완료", "서울 마포구 8", "40.00", "2027-01-15");
    long draft = property("임시저장", "서울 마포구 9", "40.00", "2027-01-15");
    long gone = property("보관", "서울 마포구 10", "40.00", "2027-01-15");
    for (long id : List.of(exact, late, negotiable, small, region, draft, gone)) {
      insertOffer(id, "MONTHLY", "AVAILABLE", null, 20_000_000L, 900_000L);
    }
    insertOffer(unknown, "MONTHLY", "NEGOTIATING", null, 20_000_000L, null);
    insertOffer(price, "MONTHLY", "AVAILABLE", null, 90_000_000L, 900_000L);
    insertOffer(closed, "MONTHLY", "COMPLETED", null, 20_000_000L, 900_000L);
    insertOffer(closed, "SALE", "AVAILABLE", 1L, null, null);
    jdbcTemplate.update("UPDATE property SET registration_stage = 'DRAFT' WHERE id = ?", draft);
    archive(gone);

    long customer = createCustomer(cookie, "희망 고객", "010-1234-5678", manager);
    long wanted =
        condition(
            customer,
            "{\"dealType\":\"MONTHLY\",\"categoryId\":"
                + categoryIdOf("OFFICETEL")
                + ",\"depositMin\":10000000,\"depositMax\":30000000,\"rentMax\":1000000,"
                + "\"areaMin\":30,\"areaMax\":50,\"moveInDate\":\"2027-02-01\","
                + "\"regions\":[\"부산\",\"서울 마포구\"]}");

    JsonNode found = properties(wanted);
    assertThat(ids(found, "propertyId")).containsExactlyInAnyOrder(exact, unknown, negotiable);
    assertThat(found.get("hasNext").asBoolean()).isFalse();
    Map<Long, Map<String, String>> forward = new LinkedHashMap<>();
    found
        .get("items")
        .forEach(item -> forward.put(item.get("propertyId").longValue(), reasons(item)));
    assertThat(forward.get(exact))
        .containsOnlyKeys(
            "DEAL_TYPE", "CATEGORY", "DEPOSIT", "MONTHLY_RENT", "AREA", "REGION", "MOVE_IN")
        .allSatisfy((criterion, result) -> assertThat(result).isEqualTo("MATCH"));
    assertThat(forward.get(unknown))
        .containsEntry("DEPOSIT", "MATCH")
        .containsEntry("MONTHLY_RENT", "CHECK")
        .containsEntry("AREA", "CHECK")
        .containsEntry("REGION", "MATCH")
        .containsEntry("MOVE_IN", "CHECK");
    assertThat(forward.get(negotiable)).containsEntry("MOVE_IN", "CHECK");

    for (long id : List.of(exact, unknown, negotiable)) {
      JsonNode reverse = customers(id);
      assertThat(ids(reverse, "conditionId")).containsExactly(wanted);
      JsonNode item = reverse.get("items").get(0);
      assertThat(reasons(item)).isEqualTo(forward.get(id));
      assertThat(item.get("customerId").longValue()).isEqualTo(customer);
      assertThat(item.get("customerName").asString()).isEqualTo("희망 고객");
      assertThat(item.get("regions").size()).isEqualTo(2);
    }
    for (long id : List.of(late, small, region, price, closed)) {
      JsonNode reverse = customers(id);
      assertThat(reverse.get("items").size()).as("매물 %d", id).isZero();
      assertThat(reverse.path("unavailableReason").asString("")).isEmpty();
    }
    assertThat(customers(draft).get("unavailableReason").asString()).isEqualTo("DRAFT");
    assertThat(customers(gone).get("unavailableReason").asString()).isEqualTo("ARCHIVED");
    long bare = property("제안 없음", "서울 마포구 11", null, null);
    assertThat(customers(bare).get("unavailableReason").asString()).isEqualTo("NO_OPEN_OFFER");
  }

  @Test
  void 병합된_고객은_대표로_나오고_보관한_고객과_다른_사무소_조건은_빠진다() throws Exception {
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 500_000_000L, null, null);
    long primary = createCustomer(cookie, "대표", "010-1111-1111", manager);
    long merged = createCustomer(cookie, "합쳐진 고객", "010-2222-2222", manager);
    long archived = createCustomer(cookie, "보관 고객", "010-3333-3333", manager);
    long mergedCondition = condition(merged, "{\"dealType\":\"SALE\"}");
    condition(archived, "{\"dealType\":\"SALE\"}");
    mergeRow(primary, merged, manager);
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);

    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie otherCookie = cookieOf(other);
    long foreign =
        createCustomer(otherCookie, "다른 사무소", "010-4444-4444", other.membership().getId());
    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers/" + foreign + "/demand-conditions",
                "{\"dealType\":\"SALE\"}",
                otherCookie))
        .andExpect(status().isCreated());

    JsonNode found = customers(target);
    assertThat(ids(found, "conditionId")).containsExactly(mergedCondition);
    assertThat(found.get("items").get(0).get("customerId").longValue()).isEqualTo(primary);
    assertThat(found.get("items").get(0).get("customerName").asString()).isEqualTo("대표");
    assertError(
        mockMvc.perform(
            authedGet("/api/properties/" + target + "/matching-customers", otherCookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(
            authedGet(
                "/api/demand-conditions/" + mergedCondition + "/matching-properties", otherCookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 두_방향_모두_이동_표지로_이어서_찾아도_빠짐과_겹침이_없고_잘못된_표지는_400이다() throws Exception {
    jdbcTemplate.update(
        """
        WITH created AS (
            INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                                  managing_membership_id, registration_stage, updated_at)
            SELECT ?, ?, '매물 ' || g, '서울 마포구', 'VACANT', ?, 'ACTIVE',
                   timestamptz '2026-01-01 00:00:00+00' + (g / 4) * interval '1 second'
            FROM generate_series(1, 90) g RETURNING id)
        INSERT INTO property_offer (property_id, deal_type, status, sale_price)
        SELECT id, 'SALE', 'AVAILABLE', CASE WHEN id % 3 = 0 THEN 900 ELSE 100 END FROM created
        """,
        office, categoryIdOf("OFFICETEL"), manager);
    long customer = createCustomer(cookie, "희망", null, manager);
    long wanted = condition(customer, "{\"dealType\":\"SALE\",\"priceMax\":500}");
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type, price_max)"
            + " SELECT ?, 'SALE', CASE WHEN g % 3 = 0 THEN 50 ELSE 500 END"
            + " FROM generate_series(1, 89) g",
        customer);

    List<Long> expected =
        jdbcTemplate.queryForList(
            "SELECT p.id FROM property p JOIN property_offer o ON o.property_id = p.id"
                + " WHERE p.office_id = ? AND o.sale_price <= 500"
                + " ORDER BY p.updated_at DESC, p.id DESC",
            Long.class,
            office);
    assertThat(walk("/api/demand-conditions/" + wanted + "/matching-properties", "propertyId"))
        .containsExactlyElementsOf(expected);
    List<Long> conditions =
        jdbcTemplate.queryForList(
            "SELECT id FROM customer_demand_condition WHERE customer_id = ? AND price_max >= 100"
                + " ORDER BY id DESC",
            Long.class,
            customer);
    assertThat(
            walk("/api/properties/" + expected.getFirst() + "/matching-customers", "conditionId"))
        .containsExactlyElementsOf(conditions);

    for (String url :
        List.of(
            "/api/demand-conditions/" + wanted + "/matching-properties",
            "/api/properties/" + expected.getFirst() + "/matching-customers")) {
      assertFieldError(
          mockMvc.perform(authedGet(url, cookie).param("cursor", "x")), "cursor", "INVALID_FORMAT");
      assertFieldError(
          mockMvc.perform(authedGet(url, cookie).param("size", "26")), "size", "NOT_ALLOWED");
    }
  }

  @Test
  void 직원에게는_맡은_고객의_희망_조건만_자세히_주고_남의_고객은_목록_항목만_한_번씩_준다() throws Exception {
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    long me = agent.membership().getId();
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 500L, null, null);
    long theirs = createCustomer(cookie, "남의 고객", "010-1111-1111", manager);
    long joined = createCustomer(cookie, "남에게 합친 고객", "010-2222-2222", me);
    long mine = createCustomer(cookie, "내 고객", "010-3333-3333", me);
    long gathered = createCustomer(cookie, "나에게 합친 고객", "010-4444-4444", manager);
    String body = "{\"dealType\":\"SALE\",\"priceMax\":987654321,\"regions\":[\"서울 마포구\"]}";
    long first = condition(theirs, body);
    long own = condition(mine, body);
    long second = condition(joined, body);
    long ownMerged = condition(gathered, body);
    condition(theirs, "{\"dealType\":\"JEONSE\"}");
    mergeRow(theirs, joined, manager);
    mergeRow(mine, gathered, manager);
    String url = "/api/properties/" + target + "/matching-customers";

    JsonNode whole = get(url);
    assertThat(ids(whole, "conditionId")).containsExactly(ownMerged, second, own, first);
    whole
        .get("items")
        .forEach(item -> assertThat(item.get("priceMax").longValue()).isEqualTo(987654321));

    JsonNode seen = get(url, agentCookie);
    assertThat(ids(seen, "customerId")).containsExactly(mine, theirs, mine);
    assertThat(seen.get("hasNext").asBoolean()).isFalse();
    for (int i : new int[] {0, 2}) {
      JsonNode item = seen.get("items").get(i);
      assertThat(item.get("conditionId").longValue()).isEqualTo(i == 0 ? ownMerged : own);
      assertThat(item.get("priceMax").longValue()).isEqualTo(987654321);
      assertThat(item.get("regions").size()).isEqualTo(1);
      assertThat(reasons(item)).containsOnlyKeys("DEAL_TYPE", "SALE_PRICE", "REGION");
    }
    JsonNode hidden = seen.get("items").get(1);
    assertThat(hidden.get("customerName").asString()).isEqualTo("남의 고객");
    assertThat(hidden.get("phone").asString()).isEqualTo("010-1111-1111");
    hidden
        .properties()
        .forEach(
            field -> {
              if (!List.of("customerId", "customerName", "phone").contains(field.getKey())) {
                assertThat(field.getValue().toString()).as(field.getKey()).isIn("null", "[]");
              }
            });

    for (long id : List.of(own, ownMerged)) {
      String forward = "/api/demand-conditions/" + id + "/matching-properties";
      assertThat(ids(get(forward, agentCookie), "propertyId")).containsExactly(target);
    }
    for (long id : List.of(first, second)) {
      String forward = "/api/demand-conditions/" + id + "/matching-properties";
      assertThat(ids(get(forward), "propertyId")).containsExactly(target);
      assertError(mockMvc.perform(authedGet(forward, agentCookie)), ErrorCode.RESOURCE_NOT_FOUND);
    }

    jdbcTemplate.update("UPDATE customer SET managing_membership_id = ? WHERE id = ?", me, theirs);
    assertThat(ids(get(url, agentCookie), "conditionId"))
        .containsExactly(ownMerged, second, own, first);
  }

  @Test
  void 남의_고객은_맞는_조건이_많아도_한_쪽에서_한_번만_나오고_빠지지_않는다() throws Exception {
    Cookie agentCookie = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 500L, null, null);
    List<Long> expected = new ArrayList<>();
    for (int i = 0; i < 27; i++) {
      long customer = createCustomer(cookie, "고객 " + i, null, manager);
      expected.addFirst(customer);
      jdbcTemplate.update(
          "INSERT INTO customer_demand_condition (customer_id, deal_type) VALUES (?, 'SALE')",
          customer);
    }
    for (long customer : expected.reversed()) {
      jdbcTemplate.update(
          "INSERT INTO customer_demand_condition (customer_id, deal_type)"
              + " SELECT ?, 'SALE' FROM generate_series(1, 2)",
          customer);
    }
    String url = "/api/properties/" + target + "/matching-customers";
    Set<Long> seen = new LinkedHashSet<>();
    JsonNode page = get(url, agentCookie);
    assertThat(ids(page, "customerId")).containsExactlyElementsOf(expected.subList(0, 25));
    seen.addAll(ids(page, "customerId"));
    while (page.get("hasNext").asBoolean()) {
      page = get(url + "?cursor=" + page.get("nextCursor").asString(), agentCookie);
      assertThat(ids(page, "customerId")).doesNotHaveDuplicates();
      seen.addAll(ids(page, "customerId"));
    }
    assertThat(seen).containsExactlyElementsOf(expected);
    assertThat(walk(url, "customerId")).hasSize(81);
  }

  @Test
  void 지역은_두_방향에서_같은_규칙으로_견준다() throws Exception {
    record Place(String address, String region, boolean matched) {}
    String mapo = "서울특별시 마포구 양화로 1 (합정동, 행복빌라)";
    var places =
        List.of(
            new Place(mapo, "서울 마포구", true),
            new Place(mapo, "서울시", true),
            new Place(mapo, "마포", true),
            new Place(mapo, "합정동", true),
            new Place(mapo, "부산 마포구", false),
            new Place("서울 성동구 왕십리로 1", "동구", false),
            new Place("경기 성남시 분당구 1", "경기도 분당", true),
            new Place("경기도 광주시 1", "광주광역시", false),
            new Place("충북 청주시 1", "충청", true),
            new Place("충청남도 천안시 1", "충남", true),
            new Place("전북특별자치도 전주시 1", "전라", true),
            new Place("경북 포항시 1", "경상도", false),
            new Place("청주시 충북로 1", "충청", false),
            new Place("충북", "충청북도", true),
            new Place("서울(마포구)", "서울특별시 마포구", true),
            new Place("서울\t마포구 1", "마포구", true),
            new Place("서울\u2009마포구 1", "마포구", true),
            new Place("서울\u202f마포구\u20091", "서울 마포구", true),
            new Place("서울 마포구 1", "서울\u2009마포구", true),
            new Place("서울 마포구 1", "\u2009서울\u00a0마포구\u2003", true),
            new Place("서울\u2009성동구 1", "동구", false),
            new Place("  ", "서울", true),
            new Place("( )", "서울", true));
    long customer = createCustomer(cookie, "희망", null, manager);
    List<Long> listed = new ArrayList<>();
    List<Long> wanted = new ArrayList<>();
    for (var place : places) {
      long id = property("매물", place.address(), null, null);
      insertOffer(id, "SALE", "AVAILABLE", 500L, null, null);
      listed.add(id);
      wanted.add(
          condition(customer, "{\"dealType\":\"SALE\",\"regions\":[\"" + place.region() + "\"]}"));
    }
    for (int i = 0; i < places.size(); i++) {
      boolean forward = ids(properties(wanted.get(i)), "propertyId").contains(listed.get(i));
      boolean backward = ids(customers(listed.get(i)), "conditionId").contains(wanted.get(i));
      assertThat(List.of(forward, backward))
          .as("%s", places.get(i))
          .containsOnly(places.get(i).matched());
    }
  }

  private List<Long> walk(String url, String field) throws Exception {
    List<Long> all = new ArrayList<>();
    JsonNode page = get(url);
    all.addAll(ids(page, field));
    while (page.get("hasNext").asBoolean()) {
      page = get(url + "?cursor=" + page.get("nextCursor").asString());
      all.addAll(ids(page, field));
    }
    return all;
  }

  @Test
  void 사무소를_채우기_전의_예전_조건도_빠뜨리지_않고_덜_살폈으면_없음으로_끝내지_않는다() throws Exception {
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 500_000_000L, null, null);
    long customer = createCustomer(cookie, "예전 고객", null, manager);
    long oldest = condition(customer, "{\"dealType\":\"SALE\"}");
    long older = condition(customer, "{\"dealType\":\"SALE\"}");
    var other = newStaff(OfficeMembershipRole.OWNER);
    long foreign = createCustomer(cookieOf(other), "다른 사무소", null, other.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type)"
            + " SELECT ?, 'SALE' FROM generate_series(1, ?)",
        foreign,
        MATCH_SCAN_ROWS + 1);
    jdbcTemplate.update("UPDATE customer_demand_condition SET office_id = NULL");
    JsonNode only = customers(target);
    assertThat(ids(only, "conditionId")).containsExactly(older, oldest);
    assertThat(only.get("hasNext").asBoolean()).isFalse();
    assertThat(matchRepository.conditionWindowEnd(office, null, 2, true)).contains(oldest);
    assertThat(matchRepository.conditionWindowEnd(office, null, WINDOW, true)).isEmpty();

    jdbcTemplate.update(
        "INSERT INTO customer_demand_condition (customer_id, deal_type)"
            + " SELECT ?, 'JEONSE' FROM generate_series(1, ?)",
        customer,
        MATCH_SCAN_ROWS + 1);
    jdbcTemplate.update("UPDATE customer_demand_condition SET office_id = NULL");
    JsonNode first = customers(target);
    assertThat(first.get("items").size()).isZero();
    assertThat(first.get("hasNext").asBoolean()).isTrue();
    String url = "/api/properties/" + target + "/matching-customers";
    assertThat(walk(url, "conditionId")).containsExactly(older, oldest);

    long recent = condition(customer, "{\"dealType\":\"SALE\"}");
    assertThat(walk(url, "conditionId")).containsExactly(recent, older, oldest);
    jdbcTemplate.update(
        "UPDATE customer_demand_condition SET office_id = ? WHERE id = ?", office, older);
    assertThat(walk(url, "conditionId")).containsExactly(recent, older, oldest);
    jdbcTemplate.update("DELETE FROM customer_demand_condition WHERE deal_type = 'JEONSE'");
    jdbcTemplate.update(
        "UPDATE customer_demand_condition d SET office_id = c.office_id FROM customer c"
            + " WHERE c.id = d.customer_id");
    JsonNode filled = customers(target);
    assertThat(ids(filled, "conditionId")).containsExactly(recent, older, oldest);
    assertThat(filled.get("hasNext").asBoolean()).isFalse();
  }

  @Test
  void 희망조건에는_고객의_사무소가_저장되고_두_방향의_구간은_색인_순서로_읽는다() throws Exception {
    long customer = createCustomer(cookie, "희망", null, manager);
    long wanted = condition(customer, "{\"dealType\":\"SALE\"}");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT office_id FROM customer_demand_condition WHERE id = ?", Long.class, wanted))
        .isEqualTo(office);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long foreign = createCustomer(cookieOf(other), "다른 사무소", null, other.membership().getId());
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.update(
                  """
                  INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                                        managing_membership_id, registration_stage, updated_at)
                  SELECT ?, ?, '매물 ' || g, '서울', 'VACANT', ?,
                         CASE WHEN g % 5 = 0 THEN 'ACTIVE' ELSE 'DRAFT' END,
                         now() - g * interval '1 minute'
                  FROM generate_series(1, 5000) g
                  """,
                  office, categoryIdOf("OFFICETEL"), manager);
              jdbcTemplate.update(
                  "INSERT INTO customer_demand_condition (customer_id, deal_type)"
                      + " SELECT CASE WHEN g <= 2000 THEN ? ELSE ? END, 'SALE'"
                      + " FROM generate_series(1, 20000) g",
                  customer,
                  foreign);
              jdbcTemplate.execute("ANALYZE property");
              jdbcTemplate.execute("ANALYZE customer_demand_condition");
              assertThat(
                      plan(
                          "SELECT p.updated_at, p.id FROM property p WHERE p.office_id = ?"
                              + " AND p.deleted_at IS NULL AND p.registration_stage = 'ACTIVE'"
                              + " ORDER BY p.updated_at DESC, p.id DESC OFFSET 199 LIMIT 1"))
                  .contains("ix_property_office_listed_updated")
                  .doesNotContain("Sort");
              assertThat(
                      plan(
                          "SELECT d.id FROM customer_demand_condition d WHERE d.office_id = ?"
                              + " AND d.id < 9223372036854775807"
                              + " ORDER BY d.id DESC OFFSET 199 LIMIT 1"))
                  .contains("ix_customer_demand_condition_office_recent")
                  .doesNotContain("Sort");
            });
  }

  private String plan(String sql) {
    return String.join(
        "\n", jdbcTemplate.queryForList("EXPLAIN (COSTS OFF) " + sql, String.class, office));
  }

  @Test
  void 매칭이_오래_걸리면_없음이_아니라_다시_시도할_수_있는_오류를_준다() throws Exception {
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 500_000_000L, null, null);
    long customer = createCustomer(cookie, "희망", null, manager);
    long wanted = condition(customer, "{\"dealType\":\"SALE\"}");
    for (String url :
        List.of(
            "/api/demand-conditions/" + wanted + "/matching-properties",
            "/api/properties/" + target + "/matching-customers")) {
      var result =
          HeldTable.during(
              jdbcTemplate.getDataSource(),
              "property",
              Duration.ofSeconds(8),
              () -> mockMvc.perform(authedGet(url, cookie)));
      assertError(result, ErrorCode.SERVICE_UNAVAILABLE);
    }
  }

  @Test
  void 실제_매칭_조회는_다른_사무소_자료가_많아도_한_구간만_색인으로_읽는다() throws Exception {
    long customer = createCustomer(cookie, "희망", null, manager);
    long wanted =
        condition(customer, "{\"dealType\":\"SALE\",\"priceMax\":500,\"regions\":[\"서울 마포구\"]}");
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 100L, null, null);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long foreign = createCustomer(cookieOf(other), "다른 사무소", null, other.membership().getId());
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              seedMatches(customer, foreign, other.office().getId(), other.membership().getId());
              searchRepository.limitTime(10_000);
              var row = customerReadRepository.findCondition(wanted).orElseThrow();
              var forward =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        var end = matchRepository.propertyWindowEnd(office, null, WINDOW);
                        assertThat(
                                matchRepository.findProperties(
                                    office, row, null, end.orElseThrow(), 26, false))
                            .hasSize(1);
                      });
              assertOneWindow(forward, "property", "property_offer");
              var backward =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        var end = matchRepository.conditionWindowEnd(office, null, WINDOW, false);
                        assertThat(
                                matchRepository.findConditions(
                                    office, target, null, end.orElseThrow(), 26, false, false))
                            .isEmpty();
                      });
              assertOneWindow(backward, "customer_demand_condition", "customer_demand_region");
            });
  }

  @Test
  void 추천에서_뺀_짝이_많아도_한_구간만_읽고_제외_기록은_짝마다_한_번만_찾는다() throws Exception {
    long customer = createCustomer(cookie, "희망", null, manager);
    long wanted =
        condition(customer, "{\"dealType\":\"SALE\",\"priceMax\":500,\"regions\":[\"서울 마포구\"]}");
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 100L, null, null);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long foreignOffice = other.office().getId();
    long foreignManager = other.membership().getId();
    long foreign = createCustomer(cookieOf(other), "다른 사무소", null, foreignManager);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              seedMatches(customer, foreign, foreignOffice, foreignManager);
              jdbcTemplate.update("UPDATE property_offer SET sale_price = 100");
              jdbcTemplate.update("UPDATE customer_demand_region SET region_name = '서울 마포구'");
              excludeAll(office, manager, wanted, target);
              excludeAll(
                  foreignOffice,
                  foreignManager,
                  first("customer_demand_condition", "customer_id", foreign),
                  first("property", "office_id", foreignOffice));
              for (String table :
                  List.of("property_offer", "customer_demand_region", "demand_match_exclusion")) {
                jdbcTemplate.execute("ANALYZE " + table);
              }
              searchRepository.limitTime(10_000);
              var row = customerReadRepository.findCondition(wanted).orElseThrow();
              var forward =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        var end = matchRepository.propertyWindowEnd(office, null, WINDOW);
                        assertThat(
                                matchRepository.findProperties(
                                    office, row, null, end.orElseThrow(), 26, false))
                            .isEmpty();
                      });
              assertOneWindow(forward, "property", "property_offer", "demand_match_exclusion");
              assertThat(forward.rows().get("demand_match_exclusion"))
                  .as("%s", forward)
                  .isBetween(1L, (long) WINDOW);
              var backward =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        var end = matchRepository.conditionWindowEnd(office, null, WINDOW, false);
                        assertThat(
                                matchRepository.findConditions(
                                    office, target, null, end.orElseThrow(), 26, false, false))
                            .isEmpty();
                      });
              assertOneWindow(
                  backward,
                  "customer_demand_condition",
                  "customer_demand_region",
                  "demand_match_exclusion");
              assertThat(backward.rows().get("demand_match_exclusion"))
                  .as("%s", backward)
                  .isBetween(1L, (long) WINDOW);
              var shown =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        assertThat(
                                matchService
                                    .properties(owner.principal(), wanted, 25, null, true)
                                    .items())
                            .hasSize(25)
                            .allMatch(item -> item.excluded() && item.exclusion() != null);
                        assertThat(
                                matchService
                                    .customers(owner.principal(), target, 25, null, true)
                                    .items())
                            .hasSize(25)
                            .allMatch(item -> item.excluded() && item.exclusion() != null);
                      });
              assertThat(shown.scans().getOrDefault("demand_match_exclusion", 0L))
                  .as("%s", shown)
                  .isZero();
              assertThat(shown.rows().get("demand_match_exclusion"))
                  .as("%s", shown)
                  .isLessThanOrEqualTo(100L);
            });
  }

  private long first(String table, String column, long value) {
    Long id =
        jdbcTemplate.queryForObject(
            "SELECT min(id) FROM " + table + " WHERE " + column + " = ?", Long.class, value);
    return id == null ? -1 : id;
  }

  private void excludeAll(long officeId, long member, long condition, long property) {
    String insert =
        "INSERT INTO demand_match_exclusion (office_id, demand_condition_id, property_id,"
            + " excluded_at, excluded_by_membership_id) ";
    jdbcTemplate.update(
        insert + "SELECT office_id, ?, id, now(), ? FROM property WHERE office_id = ?",
        condition,
        member,
        officeId);
    jdbcTemplate.update(
        insert
            + "SELECT ?, d.id, ?, now(), ? FROM customer_demand_condition d JOIN customer c ON c.id"
            + " = d.customer_id WHERE c.office_id = ? AND d.id <> ?",
        officeId,
        property,
        member,
        officeId,
        condition);
  }

  @Test
  void 직원이_찾을_때도_남의_고객의_전체_조건을_다시_읽지_않는다() throws Exception {
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 100L, null, null);
    long root = createCustomer(cookie, "남의 고객", null, manager);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              seedMergedConditions(root);
              var reads =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        var page =
                            matchService.customers(agent.principal(), target, 25, null, false);
                        assertThat(page.items()).hasSize(1);
                        assertThat(page.items().getFirst().customerId()).isEqualTo(root);
                        assertThat(page.hasNext()).isTrue();
                      });
              assertThat(reads.scans().get("customer_demand_condition")).as("%s", reads).isZero();
              assertThat(reads.rows().get("customer_demand_condition"))
                  .as("%s", reads)
                  .isLessThanOrEqualTo(2L * MATCH_SCAN_ROWS + WINDOW);
              assertThat(reads.rows().values().stream().mapToLong(Long::longValue).sum())
                  .as("%s", reads)
                  .isLessThanOrEqualTo(5L * MATCH_SCAN_ROWS);
            });
  }

  private void seedMergedConditions(long root) {
    jdbcTemplate.update(
        """
        WITH merged AS (
            INSERT INTO customer (office_id, name, managing_membership_id,
                                  data_source, data_purpose, retention_until)
            SELECT ?, '합친 고객 ' || g, ?, 'test', 'test', current_date + 30
            FROM generate_series(1, 50) g RETURNING id), logged AS (
            INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,
                                            executed_by_membership_id)
            SELECT ?, id, ? FROM merged)
        INSERT INTO customer_demand_condition (customer_id, deal_type)
        SELECT merged.id, 'SALE' FROM generate_series(1, 400), merged
        """,
        office,
        manager,
        root,
        manager);
    for (String table : List.of("customer", "customer_merge_log", "customer_demand_condition")) {
      jdbcTemplate.execute("ANALYZE " + table);
    }
  }

  @Test
  void 같은_대표로_합쳐지는_조건은_경계와_매칭과_대표_조회까지_전체_읽기_상한을_지킨다() throws Exception {
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 100L, null, null);
    long root = createCustomer(cookie, "남의 고객", null, manager);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              seedMergedConditions(root);
              searchRepository.limitTime(3_000);
              var bounds = new ArrayList<TableReads>();
              boolean withoutOffice = measured(bounds, matchRepository::hasConditionsWithoutOffice);
              var matches = new ArrayList<TableReads>();
              var customers = new ArrayList<TableReads>();
              // 같은 대표로 합쳐져 다음 구간으로 넘어갈 때는 마지막 후보부터 이어 읽는다.
              Long cursor = null;
              for (int i = 0; i < MATCH_SCAN_ROWS / WINDOW; i++) {
                Long after = cursor;
                long through =
                    measured(
                        bounds,
                        () ->
                            matchRepository
                                .conditionWindowEnd(office, after, WINDOW, withoutOffice)
                                .orElseThrow());
                var rows =
                    measured(
                        matches,
                        () ->
                            matchRepository.findConditions(
                                office, target, after, through, 26, withoutOffice, false));
                assertThat(rows).hasSize(26);
                var ids =
                    rows.stream().map(row -> row.condition().customerId()).distinct().toList();
                var resolved =
                    measured(
                        customers, () -> matchRepository.findActiveFinalCustomers(office, ids));
                assertThat(resolved).hasSize(ids.size());
                assertThat(resolved.values())
                    .extracting(DemandMatchRepository.FinalCustomer::customerId)
                    .containsOnly(root);
                cursor = rows.getLast().condition().conditionId();
              }
              // 각 단계까지 누적한 수치에 같은 상한을 적용해 초과 시점을 구분한다.
              long endReads = readRows(bounds);
              long matchedReads = endReads + readRows(matches);
              assertThat(endReads).isLessThanOrEqualTo(5L * MATCH_SCAN_ROWS);
              assertThat(matchedReads).isLessThanOrEqualTo(5L * MATCH_SCAN_ROWS);
              assertThat(matchedReads + readRows(customers))
                  .isLessThanOrEqualTo(5L * MATCH_SCAN_ROWS);

              assertCategoryReadsAfterAnalyze(target, withoutOffice);
            });
  }

  private void assertCategoryReadsAfterAnalyze(long target, boolean withoutOffice) {
    // 작은 분류 표의 통계가 갱신되면 두 이름을 구간 전체에서 반복 조회하기 쉽다.
    jdbcTemplate.update(
        "UPDATE customer_demand_condition SET category_id = ? WHERE id ="
            + " (SELECT max(id) FROM customer_demand_condition WHERE office_id = ?)",
        categoryIdOf("OFFICETEL"),
        office);
    jdbcTemplate.execute("ANALYZE property_category");
    long through =
        matchRepository.conditionWindowEnd(office, null, WINDOW, withoutOffice).orElseThrow();
    var reads =
        TableReads.of(
            jdbcTemplate,
            () -> {
              var rows =
                  matchRepository.findConditions(
                      office, target, null, through, 26, withoutOffice, false);
              assertThat(rows).hasSize(26);
              var first = rows.getFirst();
              assertThat(first.categoryName())
                  .isNotBlank()
                  .isEqualTo(first.property().categoryName());
              assertThat(rows.get(1).categoryName()).isNull();
            });
    assertThat(reads.rows().get("property_category")).as("%s", reads).isLessThanOrEqualTo(WINDOW);
  }

  private <T> T measured(List<TableReads> samples, Supplier<T> lookup) {
    var result = new ArrayList<T>(1);
    samples.add(TableReads.of(jdbcTemplate, () -> result.add(lookup.get())));
    return result.getFirst();
  }

  private static long readRows(List<TableReads> samples) {
    return samples.stream()
        .flatMap(reads -> reads.rows().values().stream())
        .mapToLong(Long::longValue)
        .sum();
  }

  @Test
  void 사무소를_채우기_전에도_다른_사무소_조건은_읽지_않는다() throws Exception {
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 100L, null, null);
    var other = newStaff(OfficeMembershipRole.OWNER);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              for (long[] seed :
                  new long[][] {
                    {office, manager, 20},
                    {other.office().getId(), other.membership().getId(), 3_000}
                  }) {
                jdbcTemplate.update(
                    """
                    WITH created AS (
                        INSERT INTO customer (office_id, name, managing_membership_id,
                                              data_source, data_purpose, retention_until)
                        SELECT ?, '고객 ' || g, ?, 'test', 'test', current_date + 30
                        FROM generate_series(1, ?) g RETURNING id)
                    INSERT INTO customer_demand_condition (customer_id, deal_type)
                    SELECT created.id, 'SALE' FROM created, generate_series(1, 10)
                    """,
                    seed[0],
                    seed[1],
                    seed[2]);
              }
              jdbcTemplate.update("UPDATE customer_demand_condition SET office_id = NULL");
              jdbcTemplate.execute("ANALYZE customer");
              jdbcTemplate.execute("ANALYZE customer_demand_condition");
              searchRepository.limitTime(10_000);
              var reads =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        assertThat(matchRepository.conditionWindowEnd(office, null, WINDOW, true))
                            .isEmpty();
                        assertThat(
                                matchRepository.findConditions(
                                    office, target, null, null, 26, true, false))
                            .hasSize(26);
                      });
              assertThat(reads.scans().get("customer_demand_condition")).as("%s", reads).isZero();
              assertThat(reads.rows().get("customer_demand_condition"))
                  .as("%s", reads)
                  .isLessThanOrEqualTo(1_000);
            });
  }

  private void sign(long property, String dealType) {
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date,"
            + " balance_due_date, sale_price) VALUES (?, ?, ?, ?, 'SIGNED', '매도', '매수',"
            + " '2026-01-01', '2026-02-01', 1)",
        office,
        property,
        dealType,
        manager);
  }

  @Test
  void 체결된_계약이_있는_거래는_다시_올려도_양쪽에서_추천하지_않는다() throws Exception {
    long signed = property("체결", "서울 마포구 1", null, null);
    insertOffer(signed, "SALE", "AVAILABLE", 500_000_000L, null, null);
    sign(signed, "SALE");
    long partly = property("전세는 가능", "서울 마포구 2", null, null);
    insertOffer(partly, "SALE", "AVAILABLE", 500_000_000L, null, null);
    insertOffer(partly, "JEONSE", "AVAILABLE", null, 300_000_000L, null);
    sign(partly, "SALE");
    long open = property("거래 가능", "서울 마포구 3", null, null);
    insertOffer(open, "SALE", "AVAILABLE", 500_000_000L, null, null);
    long customer = createCustomer(cookie, "희망", null, manager);
    long sale = condition(customer, "{\"dealType\":\"SALE\"}");
    long jeonse = condition(customer, "{\"dealType\":\"JEONSE\"}");

    assertThat(ids(properties(sale), "propertyId")).containsExactly(open);
    assertThat(ids(properties(jeonse), "propertyId")).containsExactly(partly);
    assertThat(ids(customers(open), "conditionId")).containsExactly(sale);
    assertThat(ids(customers(partly), "conditionId")).containsExactly(jeonse);
    JsonNode closed = customers(signed);
    assertThat(closed.get("items").size()).isZero();
    assertThat(closed.get("unavailableReason").asString()).isEqualTo("NO_OPEN_OFFER");

    jdbcTemplate.update(
        "UPDATE contract SET contract_status = 'CANCELLED' WHERE property_id = ?", signed);
    assertThat(ids(properties(sale), "propertyId")).containsExactlyInAnyOrder(open, signed);
    assertThat(ids(customers(signed), "conditionId")).containsExactly(sale);
  }

  @Test
  void 찾는_사이에_매물이_바뀌어도_주소와_가격을_한_시점으로_맞춘다() throws Exception {
    long target = property("매물", "서울 마포구 1", null, null);
    insertOffer(target, "SALE", "AVAILABLE", 1_000L, null, null);
    long customer = createCustomer(cookie, "희망", null, manager);
    condition(customer, "{\"dealType\":\"SALE\",\"priceMax\":500,\"regions\":[\"서울 마포구\"]}");
    try (var worker = Executors.newSingleThreadExecutor();
        var editor = jdbcTemplate.getDataSource().getConnection()) {
      editor.setAutoCommit(false);
      try (var statement = editor.createStatement()) {
        statement.execute("LOCK TABLE public.customer_demand_condition IN ACCESS EXCLUSIVE MODE");
        var found = worker.submit(() -> customers(target));
        long until = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (!waitingForConditions() && System.nanoTime() < until) {
          Thread.sleep(20);
        }
        assertThat(waitingForConditions()).isTrue();
        statement.executeUpdate("UPDATE property SET address = '서울 성동구 1' WHERE id = " + target);
        statement.executeUpdate(
            "UPDATE property_offer SET sale_price = 100 WHERE property_id = " + target);
        editor.commit();
        assertThat(found.get(10, TimeUnit.SECONDS).get("items").size()).isZero();
      } finally {
        editor.rollback();
        editor.setAutoCommit(true);
      }
    }
    assertThat(customers(target).get("items").size()).isZero();
  }

  private boolean waitingForConditions() {
    return Boolean.TRUE.equals(
        jdbcTemplate.queryForObject(
            "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted"
                + " AND relation = 'public.customer_demand_condition'::regclass)",
            Boolean.class));
  }

  private static void assertOneWindow(TableReads reads, String... tables) {
    for (String table : tables) {
      assertThat(reads.scans().getOrDefault(table, 0L)).as("%s %s", table, reads).isZero();
      assertThat(reads.rows().getOrDefault(table, 0L))
          .as("%s %s", table, reads)
          .isLessThanOrEqualTo(3L * WINDOW);
    }
  }

  private void seedMatches(long customer, long foreign, long foreignOffice, long foreignManager) {
    for (long[] seed :
        new long[][] {{office, manager, 5_000}, {foreignOffice, foreignManager, 30_000}}) {
      jdbcTemplate.update(
          """
          WITH created AS (
              INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                                    managing_membership_id, registration_stage, updated_at)
              SELECT ?, ?, '매물 ' || g, '서울 마포구', 'VACANT', ?, 'ACTIVE',
                     now() - g * interval '1 minute'
              FROM generate_series(1, ?) g RETURNING id)
          INSERT INTO property_offer (property_id, deal_type, status, sale_price)
          SELECT id, 'SALE', 'AVAILABLE', 900 FROM created
          """,
          seed[0],
          categoryIdOf("OFFICETEL"),
          seed[1],
          seed[2]);
    }
    for (long[] seed : new long[][] {{customer, 5_000}, {foreign, 30_000}}) {
      jdbcTemplate.update(
          """
          WITH created AS (
              INSERT INTO customer_demand_condition (customer_id, deal_type, price_max)
              SELECT ?, 'SALE', 500 FROM generate_series(1, ?) RETURNING id)
          INSERT INTO customer_demand_region (demand_condition_id, region_name)
          SELECT id, '서울 성동구' FROM created
          """,
          seed[0],
          seed[1]);
    }
    for (String table :
        List.of(
            "property", "property_offer", "customer_demand_condition", "customer_demand_region")) {
      jdbcTemplate.execute("ANALYZE " + table);
    }
  }
}
