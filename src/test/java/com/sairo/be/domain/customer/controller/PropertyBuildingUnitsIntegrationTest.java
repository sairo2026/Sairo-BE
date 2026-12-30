package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.repository.PropertyBuildingRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.HeldTable;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.TableReads;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class PropertyBuildingUnitsIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private PlatformTransactionManager transactions;
  @Autowired private PropertyBuildingRepository buildingRepository;

  private Cookie cookie;
  private long office;
  private long manager;

  @BeforeEach
  void setUp() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    office = owner.office().getId();
    manager = owner.membership().getId();
  }

  private long property(long officeId, String address, String detail) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO property (office_id, category_id, name, address, address_detail,"
                + " occupancy_status, registration_stage)"
                + " VALUES (?, ?, '집', ?, ?, 'VACANT', 'DRAFT') RETURNING id",
            Long.class,
            officeId,
            categoryIdOf("OFFICETEL"),
            address,
            detail);
    return id == null ? -1 : id;
  }

  private JsonNode post(String path, String body) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs("/api/property-buildings/" + path, body, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private static List<String> texts(JsonNode items, String field) {
    List<String> values = new ArrayList<>();
    items.forEach(item -> values.add(item.get(field).isNull() ? null : item.get(field).asString()));
    return values;
  }

  @Test
  void 공백만_다른_주소를_한_건물로_묶고_이동_표지로_빠짐없이_이어_준다() throws Exception {
    for (int i = 100; i < 160; i++) {
      property(office, "서울 마포구 합정동 " + i, null);
    }
    property(office, "서울  마포구 합정동100", "2호");
    property(office, null, "주소 없음");
    archive(property(office, "서울 마포구 보관동 1", null));
    property(newStaff(OfficeMembershipRole.OWNER).office().getId(), "서울 다른구 1", null);

    List<String> addresses = new ArrayList<>();
    JsonNode page = post("slice", "{\"size\":25}");
    assertThat(page.get("items").get(0).get("propertyCount").intValue()).isEqualTo(2);
    assertThat(page.get("items").get(0).get("countCapped").asBoolean()).isFalse();
    addresses.addAll(texts(page.get("items"), "address"));
    while (page.get("hasNext").asBoolean()) {
      page =
          post("slice", "{\"size\":25,\"cursor\":\"" + page.get("nextCursor").asString() + "\"}");
      addresses.addAll(texts(page.get("items"), "address"));
    }
    assertThat(page.get("nextCursor").isNull()).isTrue();
    assertThat(addresses.stream().map(address -> address.replace(" ", "")))
        .hasSize(60)
        .doesNotHaveDuplicates()
        .allMatch(address -> address.startsWith("서울마포구합정동"));

    for (String cursor : List.of("", "%%", "gICA")) {
      assertFieldError(
          mockMvc.perform(
              jsonPostAs(
                  "/api/property-buildings/slice", "{\"cursor\":\"" + cursor + "\"}", cookie)),
          "cursor",
          "INVALID_FORMAT");
    }
    assertFieldError(
        mockMvc.perform(jsonPostAs("/api/property-buildings/slice", "{\"size\":7}", cookie)),
        "size",
        "NOT_ALLOWED");
  }

  @Test
  void 한_건물의_매물을_동과_호_순서로_주고_동을_골라_볼_수_있다() throws Exception {
    String address = "서울 마포구 합정동 1";
    long last = property(office, address, "옥탑");
    long second = property(office, address, "101동 1203호");
    long first = property(office, "서울 마포구 합정동1", "101동 203호");
    long third = property(office, address, "102동 101호");
    property(office, "서울 마포구 합정동 12", "101동 101호");
    archive(property(office, address, "101동 1호"));
    property(newStaff(OfficeMembershipRole.OWNER).office().getId(), address, "101동 2호");
    insertOffer(first, "JEONSE", "AVAILABLE", null, 300_000_000L, null);
    insertOffer(first, "SALE", "COMPLETED", 1L, null, null);
    long customer = createCustomer(cookie, "김하늘", "010-1234-5678", manager);
    jdbcTemplate.update(
        "INSERT INTO property_owner_occupant (office_id, property_id, customer_id, role,"
            + " start_date) VALUES (?, ?, ?, 'OWNER', '2024-01-01')",
        office,
        first,
        customer);

    JsonNode all = post("units", "{\"address\":\"" + address + "\"}");
    assertThat(texts(all.get("units"), "propertyId"))
        .containsExactly("" + first, "" + second, "" + third, "" + last);
    assertThat(all.get("propertyCount").intValue()).isEqualTo(4);
    assertThat(all.get("unitsTruncated").asBoolean()).isFalse();
    assertThat(texts(all.get("dongs"), "dong")).containsExactly("101", "102", null);
    assertThat(texts(all.get("dongs"), "propertyCount")).containsExactly("2", "1", "1");
    JsonNode unit = all.get("units").get(0);
    assertThat(unit.get("ho").asString()).isEqualTo("203");
    assertThat(unit.get("offers").size()).isEqualTo(1);
    assertThat(unit.get("offers").get(0).get("depositAmount").longValue()).isEqualTo(300_000_000L);
    assertThat(unit.get("people").get(0).get("name").asString()).isEqualTo("김하늘");

    JsonNode chosen = post("units", "{\"address\":\"" + address + "\",\"dong\":\"102동\"}");
    assertThat(texts(chosen.get("units"), "propertyId")).containsExactly("" + third);
    assertThat(chosen.get("dongs").size()).isEqualTo(3);
    JsonNode unknown = post("units", "{\"address\":\"" + address + "\",\"dong\":\"\"}");
    assertThat(texts(unknown.get("units"), "propertyId")).containsExactly("" + last);
    JsonNode none = post("units", "{\"address\":\"없는 주소\"}");
    assertThat(none.get("propertyCount").intValue()).isZero();
    assertThat(none.get("units").size()).isZero();
    assertFieldError(
        mockMvc.perform(jsonPostAs("/api/property-buildings/units", "{\"address\":\" \"}", cookie)),
        "address",
        "REQUIRED");
  }

  @Test
  void 매물이_천_건을_넘는_건물은_상한까지만_세고_이백_건만_준다() throws Exception {
    jdbcTemplate.update(
        "INSERT INTO property (office_id, category_id, name, address, address_detail,"
            + " occupancy_status, registration_stage)"
            + " SELECT ?, ?, '집', '서울 마포구 1', g || '호', 'VACANT', 'DRAFT'"
            + " FROM generate_series(1, 1001) g",
        office,
        categoryIdOf("OFFICETEL"));
    JsonNode group = post("slice", "{}").get("items").get(0);
    assertThat(group.get("propertyCount").intValue()).isEqualTo(1_000);
    assertThat(group.get("countCapped").asBoolean()).isTrue();
    JsonNode found = post("units", "{\"address\":\"서울 마포구 1\"}");
    assertThat(found.get("propertyCount").intValue()).isEqualTo(1_000);
    assertThat(found.get("countCapped").asBoolean()).isTrue();
    assertThat(found.get("units").size()).isEqualTo(200);
    assertThat(found.get("unitsTruncated").asBoolean()).isTrue();
  }

  @Test
  void 다음_건물은_사무소_주소_색인에서_한_줄씩_찾는다() {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.update(
                  "INSERT INTO property (office_id, category_id, name, address, occupancy_status,"
                      + " registration_stage) SELECT ?, ?, '집', '서울 ' || g % 500, 'VACANT',"
                      + " 'DRAFT' FROM generate_series(1, 5000) g",
                  office, categoryIdOf("OFFICETEL"));
              jdbcTemplate.execute("ANALYZE property");
              String key =
                  "lower(regexp_replace(regexp_replace(coalesce(p.address, ''), '\\s+', ' ', 'g'),"
                      + " '(?<![0-9]) | (?![0-9])', '', 'g'))";
              String plan =
                  String.join(
                      "\n",
                      jdbcTemplate.queryForList(
                          "EXPLAIN (COSTS OFF) SELECT "
                              + key
                              + ", p.address FROM property p WHERE p.office_id = ?"
                              + " AND p.deleted_at IS NULL AND "
                              + key
                              + " > '서울100' ORDER BY "
                              + key
                              + " LIMIT 1",
                          String.class,
                          office));
              assertThat(plan).contains("ix_property_office_building_key").doesNotContain("Sort");
              var reads =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        var buildings = buildingRepository.findBuildings(office, "", 26, 1_001);
                        assertThat(buildings).hasSize(26);
                        assertThat(buildings).allMatch(building -> building.count() == 10);
                      });
              assertThat(reads.scans().get("property")).as("%s", reads).isZero();
              assertThat(reads.rows().get("property")).as("%s", reads).isLessThanOrEqualTo(600);
            });
  }

  @Test
  void 숫자_사이가_다른_주소는_다른_건물로_나뉘고_그_밖의_공백만_다르면_한_건물이다() throws Exception {
    long tenth = property(office, "가상로 10 101동", "1호");
    long hundredth = property(office, "가상로 101 01동", "2호");
    long spaced = property(office, " 가상로  10  101 동 ", "3호");

    JsonNode found = post("slice", "{}");
    assertThat(texts(found.get("items"), "propertyCount")).containsExactlyInAnyOrder("2", "1");
    assertThat(texts(post("units", "{\"address\":\"가상로 10 101동\"}").get("units"), "propertyId"))
        .containsExactly("" + tenth, "" + spaced);
    assertThat(texts(post("units", "{\"address\":\"가상로 101 01동\"}").get("units"), "propertyId"))
        .containsExactly("" + hundredth);
  }

  @Test
  void 연결된_사람이_네_명을_넘으면_더_있다고_알린다() throws Exception {
    long crowded = property(office, "서울 마포구 1", "1호");
    long full = property(office, "서울 마포구 1", "2호");
    for (int i = 0; i < 5; i++) {
      long person = createCustomer(cookie, "소유 " + i, null, manager);
      linkOwnerOccupant(office, crowded, person, "OWNER", "2024-01-01");
      if (i < 4) {
        linkOwnerOccupant(office, full, person, "OWNER", "2024-01-01");
      }
    }
    JsonNode units = post("units", "{\"address\":\"서울 마포구 1\"}").get("units");
    assertThat(units.get(0).get("people").size()).isEqualTo(4);
    assertThat(units.get(0).path("morePeople").asBoolean(false)).isTrue();
    assertThat(units.get(1).get("people").size()).isEqualTo(4);
    assertThat(units.get(1).path("morePeople").asBoolean(true)).isFalse();
  }

  @Test
  void 건물_조회가_오래_걸리면_없음이_아니라_다시_시도할_수_있는_오류를_준다() throws Exception {
    property(office, "서울 마포구 1", "1호");
    for (String[] request :
        new String[][] {{"slice", "{}"}, {"units", "{\"address\":\"서울 마포구 1\"}"}}) {
      var result =
          HeldTable.during(
              jdbcTemplate.getDataSource(),
              "property",
              Duration.ofSeconds(8),
              () ->
                  mockMvc.perform(
                      jsonPostAs("/api/property-buildings/" + request[0], request[1], cookie)));
      assertError(result, ErrorCode.SERVICE_UNAVAILABLE);
    }
  }

  @Test
  void 큰_건물도_상한만큼만_읽는다() {
    jdbcTemplate.update(
        "INSERT INTO property (office_id, category_id, name, address, address_detail,"
            + " occupancy_status, registration_stage)"
            + " SELECT ?, ?, '집', '서울 마포구 1', g || '호', 'VACANT', 'DRAFT'"
            + " FROM generate_series(1, 3000) g",
        office,
        categoryIdOf("OFFICETEL"));
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              jdbcTemplate.execute("ANALYZE property");
              var reads =
                  TableReads.of(
                      jdbcTemplate,
                      () ->
                          assertThat(buildingRepository.findUnits(office, "서울 마포구 1", 101))
                              .hasSize(101));
              assertThat(reads.rows().get("property")).isLessThanOrEqualTo(300);
            });
  }
}
