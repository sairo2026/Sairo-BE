package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.repository.FieldSearchRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class FieldSearchIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private FieldSearchRepository searchRepository;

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

  private long property(long officeId, String name, String address, String detail) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO property (office_id, category_id, name, address, address_detail,"
                + " occupancy_status, registration_stage)"
                + " VALUES (?, ?, ?, ?, ?, 'VACANT', 'DRAFT') RETURNING id",
            Long.class,
            officeId,
            categoryIdOf("OFFICETEL"),
            name,
            address,
            detail);
    return id == null ? -1 : id;
  }

  private void link(long property, long customer, String role, String start, String end) {
    jdbcTemplate.update(
        "INSERT INTO property_owner_occupant (office_id, property_id, customer_id, role,"
            + " start_date, end_date) VALUES (?, ?, ?, ?, ?::date, ?::date)",
        office,
        property,
        customer,
        role,
        start,
        end);
  }

  private JsonNode search(String query) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs("/api/field-search", "{\"query\":\"" + query + "\"}", cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private List<Long> properties(String query) throws Exception {
    JsonNode found = search(query);
    assertThat(found.get("incomplete").asBoolean()).isFalse();
    return ids(found.get("properties"), "propertyId");
  }

  private List<Long> customers(String query) throws Exception {
    JsonNode found = search(query);
    assertThat(found.get("incomplete").asBoolean()).isFalse();
    return ids(found.get("customers"), "customerId");
  }

  private JsonNode searchWhileLocked(String table, String query) throws Exception {
    try (var blocker = jdbcTemplate.getDataSource().getConnection()) {
      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement.execute("LOCK TABLE public." + table + " IN ACCESS EXCLUSIVE MODE");
        long began = System.nanoTime();
        JsonNode found = search(query);
        assertThat(Duration.ofNanos(System.nanoTime() - began))
            .isBetween(Duration.ofMillis(900), Duration.ofSeconds(6));
        return found;
      } finally {
        blocker.rollback();
        blocker.setAutoCommit(true);
      }
    }
  }

  @Test
  void 건물명과_호실을_함께_적어_찾고_다른_사무소와_보관_매물은_빼준다() throws Exception {
    long unit = property(office, "전세", "서울 마포구 가상로 1", "101동 1203호");
    long neighbour = property(office, "월세", "서울 마포구 가상로 1", "101동 1204호");
    long archived = property(office, "보관", "서울 마포구 가상로 1", "101동 1203호");
    long foreign =
        property(newStaff(OfficeMembershipRole.OWNER).office().getId(), "타 사무소", "가상로 1", "1203호");
    jdbcTemplate.update(
        "UPDATE property SET building_name = '가상타워' WHERE id IN (?, ?, ?, ?)",
        unit,
        neighbour,
        archived,
        foreign);
    jdbcTemplate.update("UPDATE property SET deleted_at = now() WHERE id = ?", archived);
    assertThat(properties("가상타워")).containsExactlyInAnyOrder(unit, neighbour);
    assertThat(properties("가상타워 101동 1203호")).containsExactly(unit);
    assertThat(properties("마포구 가상타워")).containsExactlyInAnyOrder(unit, neighbour);
    assertThat(search("가상타워 1204호").get("properties").get(0).get("buildingName").asString())
        .isEqualTo("가상타워");
  }

  private long contract(
      long officeId, long property, long assignee, String seller, String buyer, String phone) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
                + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date,"
                + " balance_due_date, sale_price) VALUES (?, ?, 'SALE', ?, 'SIGNED', ?, ?,"
                + " '2026-01-01', '2026-02-01', 1) RETURNING id",
            Long.class,
            officeId,
            property,
            assignee,
            seller,
            buyer);
    long contract = id == null ? -1 : id;
    jdbcTemplate.update(
        "INSERT INTO contract_party (contract_id, side, sequence_no, name, phone)"
            + " VALUES (?, 'SELLER_LANDLORD', 1, ?, NULL), (?, 'BUYER_TENANT', 1, ?, ?)",
        contract,
        seller,
        contract,
        buyer,
        phone);
    return contract;
  }

  @Test
  void 찾은_매물의_계약을_보여_주되_당사자_이름은_내가_맡은_계약에서만_준다() throws Exception {
    long colleague = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    long unit = property(office, "가상빌라", "서울 마포구 가상로 7", "201호");
    long mine = contract(office, unit, manager, "김매도", "이매수", "010-7777-1212");
    long theirs = contract(office, unit, colleague, "박매도", "최매수", "010-8888-3434");
    long excluded = contract(office, unit, manager, "김매도", "이매수", null);
    jdbcTemplate.update(
        "UPDATE contract SET duplicate_of_contract_id = ?, duplicate_excluded_at = now(),"
            + " duplicate_exclusion_reason = '중복', duplicate_excluded_by_membership_id = ?"
            + " WHERE id = ?",
        mine,
        manager,
        excluded);
    long foreignOffice = newStaff(OfficeMembershipRole.OWNER).office().getId();
    Long foreignMember =
        jdbcTemplate.queryForObject(
            "SELECT id FROM office_membership WHERE office_id = ?", Long.class, foreignOffice);
    contract(
        foreignOffice,
        property(foreignOffice, "가상빌라", "서울 마포구 가상로 7", "202호"),
        foreignMember,
        "김매도",
        "이매수",
        "010-7777-1212");

    JsonNode found = search("가상빌라");
    assertThat(found.get("incomplete").asBoolean()).isFalse();
    assertThat(found.get("moreContracts").asBoolean()).isFalse();
    assertThat(ids(found.get("contracts"), "contractId")).containsExactly(theirs, mine);
    JsonNode hidden = found.get("contracts").get(0);
    assertThat(hidden.get("assignedToMe").asBoolean()).isFalse();
    assertThat(hidden.get("sellerLandlordName").isNull()).isTrue();
    assertThat(hidden.get("buyerTenantName").isNull()).isTrue();
    assertThat(hidden.get("propertyName").asString()).isEqualTo("가상빌라");
    assertThat(hidden.get("contractStatus").asString()).isEqualTo("SIGNED");
    assertThat(hidden.has("leaseStartDate")).isFalse();
    JsonNode shown = found.get("contracts").get(1);
    assertThat(shown.get("assignedToMe").asBoolean()).isTrue();
    assertThat(shown.get("sellerLandlordName").asString()).isEqualTo("김매도");
    assertThat(shown.get("buyerTenantName").asString()).isEqualTo("이매수");
    assertThat(found.toString()).doesNotContain("박매도", "최매수");

    for (String query : List.of("이매수", "이매수 1212", "1212", "010-7777-12")) {
      assertThat(ids(search(query).get("contracts"), "contractId")).as(query).containsExactly(mine);
    }
    for (String query : List.of("최매수", "박매도", "3434", "010-8888-34")) {
      assertThat(search(query).get("contracts").size()).as(query).isZero();
    }
  }

  @Test
  void 매물이_열_건을_넘어_계약을_다_살피지_못했으면_빠졌을_수_있다고_알린다() throws Exception {
    long oldest = property(office, "묶음상가 0", "서울 마포구 가상로 9", "1호");
    jdbcTemplate.update("UPDATE property SET updated_at = '2026-01-01' WHERE id = ?", oldest);
    contract(office, oldest, manager, "김매도", "이매수", null);
    for (int i = 1; i < 10; i++) {
      property(office, "묶음상가 " + i, "서울 마포구 가상로 9", null);
    }
    JsonNode whole = search("묶음상가");
    assertThat(whole.get("contracts").size()).isEqualTo(1);
    assertThat(whole.get("incomplete").asBoolean()).isFalse();

    property(office, "묶음상가 10", "서울 마포구 가상로 9", null);
    JsonNode cut = search("묶음상가");
    assertThat(cut.get("moreProperties").asBoolean()).isTrue();
    assertThat(cut.get("contracts").size()).isZero();
    assertThat(cut.get("incomplete").asBoolean()).isTrue();
  }

  @Test
  void 매물과_계약이_함께_열_건을_넘어도_빠졌을_수_있다고_알린다() throws Exception {
    long oldest = property(office, "묶음상가 0", "서울 마포구 가상로 9", "1호");
    jdbcTemplate.update("UPDATE property SET updated_at = '2026-01-01' WHERE id = ?", oldest);
    for (int i = 1; i <= 10; i++) {
      contract(
          office, property(office, "묶음상가 " + i, "서울 마포구 가상로 9", null), manager, "김매도", "이매수", null);
    }
    long crowded = property(office, "묶음상가 11", "서울 마포구 가상로 9", null);
    contract(office, crowded, manager, "김매도", "이매수", null);
    contract(office, crowded, manager, "김매도", "이매수", null);
    long latest = contract(office, oldest, manager, "김매도", "이매수", null);

    JsonNode cut = search("묶음상가");
    assertThat(cut.get("moreProperties").asBoolean()).isTrue();
    assertThat(cut.get("moreContracts").asBoolean()).isTrue();
    assertThat(ids(cut.get("contracts"), "contractId")).doesNotContain(latest);
    assertThat(cut.get("incomplete").asBoolean()).isTrue();
  }

  @Test
  void 동_호를_적은_검색은_상세주소와_매물_이름에서_앞뒤_숫자까지_맞춘다() throws Exception {
    long unit = property(office, "가온집", "서울 마포구 1", "101동 12호");
    property(office, "나래집", "서울 마포구 2", "1101동 12호");
    long longer = property(office, "다온집", "서울 마포구 3", "101동 120호");
    long named = property(office, "라온 101동 12호", "서울 마포구 4", null);
    property(office, "라온 1101동 12호", "서울 마포구 5", null);
    long dashed = property(office, "마온 1-23", "서울 마포구 6", null);
    property(office, "마온 11-23", "서울 마포구 7", null);
    long lot = property(office, "바온집", "서울 마포구 가상로 11-23", null);
    assertThat(properties("101동 12호")).containsExactlyInAnyOrder(unit, named);
    assertThat(properties("101동 12")).containsExactlyInAnyOrder(unit, named);
    assertThat(properties("101동12호")).containsExactlyInAnyOrder(unit, named);
    assertThat(properties("101동")).containsExactlyInAnyOrder(unit, named, longer);
    assertThat(properties("1-23")).containsExactlyInAnyOrder(dashed, lot);
  }

  @Test
  void 동_호_경계는_건물명과_붙여_쓴_표기에도_같다() throws Exception {
    long longer = property(office, "가온집", "서울 마포구 1", null);
    long exact = property(office, "나래집", "서울 마포구 2", null);
    long tower = property(office, "다온집", "서울 마포구 3", null);
    long towerSolid = property(office, "라온집", "서울 마포구 4", null);
    for (var building :
        Map.of(
                longer, "가온아파트 1101동",
                exact, "가온아파트 101동",
                tower, "가온타워2 101동 12호",
                towerSolid, "가온타워2 101동12호")
            .entrySet()) {
      jdbcTemplate.update(
          "UPDATE property SET building_name = ? WHERE id = ?",
          building.getValue(),
          building.getKey());
    }
    long named = property(office, "가온타워2 101동 12호", "서울 마포구 5", null);
    long namedSolid = property(office, "가온타워2 101동12호", "서울 마포구 6", null);
    property(office, "가온타워2 1101동 12호", "서울 마포구 7", null);
    property(office, "가온타워2 101동 12층", "서울 마포구 8", "3호");
    long detailed = property(office, "마온집", "서울 마포구 9", "2단지2 101 동 12 호");

    assertThat(properties("가온아파트 101동")).containsExactly(exact);
    assertThat(properties("가온아파트 1101동")).containsExactly(longer);
    assertThat(properties("101동")).contains(exact, tower, named).doesNotContain(longer);
    for (String query : List.of("101동 12호", "101동12호")) {
      assertThat(properties(query))
          .as(query)
          .containsExactlyInAnyOrder(tower, towerSolid, named, namedSolid, detailed);
    }
    assertThat(properties("가온타워2 101동 12호"))
        .containsExactlyInAnyOrder(tower, towerSolid, named, namedSolid);
  }

  private long building(String name, String building, String detail) {
    long id = property(office, name, "서울 마포구 1", detail);
    jdbcTemplate.update("UPDATE property SET building_name = ? WHERE id = ?", building, id);
    return id;
  }

  @Test
  void 단지와_차수는_동이나_호로_보지_않는다() throws Exception {
    building("가온집", "가온아파트 2단지", "101동 304호");
    long second = building("나래집", "가온아파트", "2호");
    building("다온집", "래미안 3차", "201호");
    long third = building("라온집", "래미안 3동", "202호");
    building("마온집", "가온아파트 2 블록", "101동 304호");
    building("바온집", "다래빌라", "101동 304 평");
    long noted = building("사온집", "다래빌라", "101-304 평일 방문 가능");
    assertThat(properties("가온아파트 2호")).containsExactly(second);
    assertThat(properties("래미안 3동")).containsExactly(third);
    assertThat(properties("다래빌라 101동 304호")).containsExactly(noted);
  }

  @Test
  void 최근_매물이_모두_비슷한_동이어도_오래된_정확한_동을_찾는다() throws Exception {
    long exact = building("가온집", "가온아파트 101동", null);
    for (int i = 0; i < 12; i++) {
      building("나래집 " + i, "가온아파트 1101동", null);
    }
    assertThat(properties("101동")).containsExactly(exact);
    assertThat(properties("가온아파트 101동")).containsExactly(exact);
  }

  @Test
  void 한_계약의_두_당사자가_함께_맞아도_계약은_한_번만_나온다() throws Exception {
    long unit = property(office, "가상빌라", "서울 마포구 가상로 7", "201호");
    long joint = contract(office, unit, manager, "공동 매도인", "공동 매수인", null);
    assertThat(ids(search("공동").get("contracts"), "contractId")).containsExactly(joint);
  }

  @Test
  void 동과_함께_적은_호실은_층_번호와_맞추지_않는다() throws Exception {
    property(office, "가온집", "서울 마포구 1", "101동 12층 1205호");
    long unit = property(office, "나래집", "서울 마포구 2", "102동 12층 12호");
    assertThat(properties("101동 12호")).isEmpty();
    assertThat(properties("102동 12호")).containsExactly(unit);
  }

  @Test
  void 계약은_열_건까지만_주고_더_있음을_알리며_느리면_계약만_비운다() throws Exception {
    long unit = property(office, "계약많음", "서울 마포구 가상로 8", "301호");
    for (int i = 0; i < 11; i++) {
      contract(office, unit, manager, "김매도", "이매수", null);
    }
    JsonNode found = search("계약많음");
    assertThat(found.get("contracts").size()).isEqualTo(10);
    assertThat(found.get("moreContracts").asBoolean()).isTrue();

    JsonNode late = searchWhileLocked("contract_party", "계약많음");
    assertThat(late.get("incomplete").asBoolean()).isTrue();
    assertThat(late.get("contracts").size()).isZero();
    assertThat(ids(late.get("properties"), "propertyId")).containsExactly(unit);
  }

  @Test
  void 기본_제한_시간에_걸린_쪽만_비우고_찾은_것은_주며_없음과_구분해_알린다() throws Exception {
    long customer = createCustomer(cookie, "늦은집", "010-1234-5678", manager);
    long unit = property(office, "늦은집", "서울 마포구 합정동 1", "1203호");
    link(unit, customer, "OWNER", "2024-01-01", null);

    JsonNode withoutProperties = searchWhileLocked("property", "늦은집");
    assertThat(withoutProperties.get("incomplete").asBoolean()).isTrue();
    assertThat(withoutProperties.get("properties").size()).isZero();
    assertThat(ids(withoutProperties.get("customers"), "customerId")).containsExactly(customer);
    assertThat(withoutProperties.get("customers").get(0).get("properties").size()).isZero();

    JsonNode withoutCustomers = searchWhileLocked("customer", "합정동 1203호");
    assertThat(withoutCustomers.get("incomplete").asBoolean()).isTrue();
    assertThat(withoutCustomers.get("customers").size()).isZero();
    assertThat(ids(withoutCustomers.get("properties"), "propertyId")).containsExactly(unit);
    assertThat(withoutCustomers.get("properties").get(0).get("people").size()).isZero();

    JsonNode complete = search("늦은집");
    assertThat(complete.get("incomplete").asBoolean()).isFalse();
    assertThat(ids(complete.get("properties"), "propertyId")).containsExactly(unit);
    assertThat(complete.get("properties").get(0).get("people").size()).isEqualTo(1);
    assertThat(complete.get("customers").get(0).get("properties").size()).isEqualTo(1);
    JsonNode none = search("정말없음");
    assertThat(none.get("incomplete").asBoolean()).isFalse();
    assertThat(none.get("properties").size()).isZero();
    assertThat(none.get("customers").size()).isZero();
  }

  private static List<Long> ids(JsonNode items, String field) {
    List<Long> ids = new ArrayList<>();
    items.forEach(item -> ids.add(item.get(field).longValue()));
    return ids;
  }

  @Test
  void 주소와_건물_이름과_동호를_어떤_모양으로_넣어도_그_매물을_찾는다() throws Exception {
    long unit = property(office, "햇살아파트", "서울 마포구 합정동 1", "101동 1203호");
    long dashed = property(office, "햇살아파트", "서울 마포구 합정동 1", "101-1203");
    long near = property(office, "햇살아파트", "서울 마포구 합정동 1", "101동 11203호");
    long other = property(office, "달빛빌라 201호", "서울 성동구 성수동 2", null);
    long archived = property(office, "햇살아파트", "서울 마포구 합정동 1", "101동 1203호");
    archive(archived);

    for (String query :
        List.of(
            "101동 1203호",
            "101동1203호",
            "101-1203",
            "햇살아파트 1203호",
            "햇살아파트101동1203호",
            "합정동 101동 1203호")) {
      assertThat(properties(query)).as(query).containsExactlyInAnyOrder(unit, dashed);
    }
    assertThat(properties("1203호")).containsExactlyInAnyOrder(unit, dashed);
    assertThat(properties("합정")).containsExactlyInAnyOrder(unit, dashed, near);
    assertThat(properties("햇살")).containsExactlyInAnyOrder(unit, dashed, near);
    assertThat(properties("마포 햇살")).containsExactlyInAnyOrder(unit, dashed, near);
    assertThat(properties("달빛빌라 201호")).containsExactly(other);
    assertThat(properties("달빛빌라201호")).containsExactly(other);
    assertThat(properties("달빛빌라 203호")).isEmpty();
    assertThat(properties("%_")).isEmpty();
  }

  @Test
  void 이름과_전화번호_끝자리로_고객과_연결된_매물을_함께_준다() throws Exception {
    long sky = createCustomer(cookie, "김하늘", "010-1234-5678", manager);
    long same = createCustomer(cookie, "박바다", "010-5678-0000", manager);
    long merged = createCustomer(cookie, "합친이", "010-9999-4321", manager);
    long archived = createCustomer(cookie, "김보관", "010-1111-5678", manager);
    mergeRow(sky, merged, manager);
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);
    jdbcTemplate.update("UPDATE customer SET secondary_phone = '010-2222-7777' WHERE id = ?", same);
    long owned = property(office, "푸른집", "서울 마포구 1", "1호");
    long rented = property(office, "옛집", "서울 마포구 2", "2호");
    long past = property(office, "지난집", "서울 마포구 3", "3호");
    link(owned, sky, "OWNER", "2024-01-01", null);
    link(rented, merged, "OCCUPANT", "2023-01-01", null);
    link(past, sky, "OWNER", "2020-01-01", "2021-01-01");

    assertThat(customers("5678")).containsExactly(sky);
    assertThat(customers("김하늘 5678")).containsExactly(sky);
    assertThat(customers("박바다 5678")).isEmpty();
    assertThat(customers("4321")).containsExactly(sky);
    assertThat(customers("7777")).containsExactly(same);
    assertThat(customers("010-1234-5678")).containsExactly(sky);
    assertThat(customers("하늘")).containsExactly(sky);
    JsonNode hit = search("5678").get("customers").get(0);
    assertThat(ids(hit.get("properties"), "propertyId")).containsExactly(owned, rented);
    assertThat(hit.get("properties").get(1).get("role").asString()).isEqualTo("OCCUPANT");

    JsonNode found = search("옛집").get("properties").get(0);
    assertThat(found.get("propertyId").longValue()).isEqualTo(rented);
    assertThat(found.get("registrationStage").asString()).isEqualTo("DRAFT");
    assertThat(found.get("people").size()).isEqualTo(1);
    assertThat(found.get("people").get(0).get("customerId").longValue()).isEqualTo(sky);
    assertThat(found.get("people").get(0).get("name").asString()).isEqualTo("김하늘");
    assertThat(search("지난집").get("properties").get(0).get("people").size()).isZero();
  }

  @Test
  void 열_건까지만_주고_다른_사무소_자료는_나오지_않으며_짧은_검색어는_400이다() throws Exception {
    for (int i = 0; i < 11; i++) {
      property(office, "묶음집 " + i, "서울 마포구 " + i, null);
      createCustomer(cookie, "묶음집 사람" + i, null, manager);
    }
    var other = newStaff(OfficeMembershipRole.OWNER);
    property(other.office().getId(), "남의집", "서울 마포구 9", "909호");
    createCustomer(cookieOf(other), "남의집 사람", "010-3333-9090", other.membership().getId());

    JsonNode found = search("묶음집");
    assertThat(found.get("properties").size()).isEqualTo(10);
    assertThat(found.get("moreProperties").asBoolean()).isTrue();
    assertThat(found.get("customers").size()).isEqualTo(10);
    assertThat(found.get("moreCustomers").asBoolean()).isTrue();
    for (String query : List.of("남의집", "909호", "9090")) {
      assertThat(properties(query)).as(query).isEmpty();
      assertThat(customers(query)).as(query).isEmpty();
    }
    assertFieldError(
        mockMvc.perform(jsonPostAs("/api/field-search", "{\"query\":\"가 \"}", cookie)),
        "query",
        "TOO_SHORT");
    assertFieldError(
        mockMvc.perform(jsonPostAs("/api/field-search", "{}", cookie)), "query", "TOO_SHORT");
  }

  @Test
  void 상세주소에만_있는_한두_자리_호실과_동도_찾는다() throws Exception {
    long first = property(office, "가온집", "서울 마포구 1", "1호");
    long inSecond = property(office, "나래집", "서울 마포구 2", "2동 12호");
    property(office, "다온집", "서울 마포구 3", "11호");
    property(office, "라온집", "서울 마포구 4", "1층");
    assertThat(properties("1호")).containsExactly(first);
    assertThat(properties("12호")).containsExactly(inSecond);
    assertThat(properties("2동")).containsExactly(inSecond);
    assertThat(properties("2동 12호")).containsExactly(inSecond);
  }

  @Test
  void 두_자리_숫자도_호실로_찾고_앞의_영은_무시하며_이름과_주소_결과를_밀어내지_않는다() throws Exception {
    long padded = property(office, "가온집", "서울 마포구 1", "01호");
    long named = property(office, "나래집", "서울 마포구 2", "101동 12호");
    long dashed = property(office, "다온집", "서울 마포구 3", "101-12");
    long bare = property(office, "라온집", "서울 마포구 4", "012호");
    property(office, "마온집", "서울 마포구 5", "112호");
    property(office, "바온집", "서울 마포구 6", "12층");
    property(office, "사온집", "서울 마포구 7", "12동 3호");
    assertThat(properties("1호")).containsExactly(padded);
    assertThat(properties("01호")).containsExactly(padded);
    assertThat(properties("12")).containsExactlyInAnyOrder(named, dashed, bare);
    assertThat(properties("012호")).containsExactlyInAnyOrder(named, dashed, bare);

    long addressed = property(office, "아온집", "서울 마포구 가상로 12", null);
    for (int i = 0; i < 12; i++) {
      property(office, "자온집 " + (char) ('가' + i), "서울 마포구 8", "12호");
    }
    JsonNode crowded = search("12");
    assertThat(crowded.get("properties").size()).isEqualTo(10);
    assertThat(crowded.get("moreProperties").asBoolean()).isTrue();
    assertThat(ids(crowded.get("properties"), "propertyId")).contains(addressed);
  }

  @Test
  void 연결이_네_건을_넘으면_더_있다고_알리고_넘지_않으면_알리지_않는다() throws Exception {
    long crowded = property(office, "북적집", "서울 마포구 1", "1호");
    long busy = createCustomer(cookie, "집부자", null, manager);
    for (int i = 0; i < 5; i++) {
      link(crowded, createCustomer(cookie, "식구" + i, null, manager), "OWNER", "2024-01-01", null);
      link(property(office, "여러채 " + i, null, null), busy, "OWNER", "2024-01-01", null);
    }
    JsonNode property = search("북적집").get("properties").get(0);
    assertThat(property.get("people").size()).isEqualTo(4);
    assertThat(property.path("morePeople").asBoolean(false)).isTrue();
    JsonNode customer = search("집부자").get("customers").get(0);
    assertThat(customer.get("properties").size()).isEqualTo(4);
    assertThat(customer.path("moreProperties").asBoolean(false)).isTrue();
    JsonNode single = search("여러채 1").get("properties").get(0);
    assertThat(single.get("people").size()).isEqualTo(1);
    assertThat(single.path("morePeople").asBoolean(true)).isFalse();
    assertThat(search("식구1").get("customers").get(0).path("moreProperties").asBoolean(true))
        .isFalse();
  }

  @Test
  void 병합된_고객이_많아도_대표_고객마다_최근_연결부터_상한만큼만_읽는다() throws Exception {
    long primary = createCustomer(cookie, "대표", null, manager);
    List<Long> recent = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      long member = createCustomer(cookie, "합친이" + i, null, manager);
      mergeRow(primary, member, manager);
      for (int day = 1; day <= 3; day++) {
        long home = property(office, "연결 " + i + "-" + day, null, null);
        link(home, member, "OWNER", "2024-0" + day + "-1" + i, null);
        if (day == 3) {
          recent.addFirst(home);
        }
      }
    }
    var links =
        searchRepository.findLinkedProperties(
            office, List.of(primary), LocalDate.parse("2026-12-29"), 4);
    assertThat(links)
        .extracting(FieldSearchRepository.PropertyLink::propertyId)
        .containsExactlyElementsOf(recent);
  }
}
