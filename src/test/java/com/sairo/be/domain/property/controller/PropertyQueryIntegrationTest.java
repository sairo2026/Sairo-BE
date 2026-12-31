package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class PropertyQueryIntegrationTest extends PropertyIntegrationTestBase {

  private static final JsonMapper QUERIES = JsonMapper.builder().build();

  private static String queryBody(Integer page, String... parameters) {
    var request = QUERIES.createObjectNode();
    var criteria = request.putObject("criteria");
    if (page != null) {
      request.put("page", page);
    }
    for (int i = 0; i < parameters.length; i += 2) {
      String key = parameters[i];
      String value = parameters[i + 1];
      switch (key) {
        case "priceMin", "priceMax", "managingMembershipId", "categoryId" ->
            criteria.put(key, Long.parseLong(value));
        case "areaMin", "areaMax" -> criteria.put(key, new BigDecimal(value));
        case "archived" -> criteria.put(key, Boolean.parseBoolean(value));
        default -> criteria.put(key, value);
      }
    }
    return request.toString();
  }

  private long register(Cookie cookie, String body) throws Exception {
    return com.sairo.be.support.AuthFlowSupport.json(
            mockMvc.perform(jsonPostAs("/api/properties", body, cookie)).andReturn())
        .get("propertyId")
        .longValue();
  }

  @Test
  void 목록은_사무소_안에서_수정시각_역순으로_페이지를_나눈다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long categoryId = categoryIdOf("APARTMENT");
    createProperty(cookie, "첫째", categoryId);
    createProperty(cookie, "둘째", categoryId);
    createProperty(cookieOf(other), "타 사무소", categoryId);
    mockMvc
        .perform(authedGet("/api/properties", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.size").value(25))
        .andExpect(jsonPath("$.page").value(0))
        .andExpect(jsonPath("$.items[0].name").value("둘째"))
        .andExpect(jsonPath("$.items[1].name").value("첫째"))
        .andExpect(jsonPath("$.items[0].officeId").value(owner.office().getId()))
        .andExpect(jsonPath("$.items[0].version").value(1))
        .andExpect(jsonPath("$.items[0].categoryName").value("아파트"))
        .andExpect(jsonPath("$.items[0].ownerNames.length()").value(0))
        .andExpect(jsonPath("$.items[0].activeOfferSummary.length()").value(0));
    mockMvc
        .perform(authedGet("/api/properties", cookie).param("size", "50").param("page", "1"))
        .andExpect(jsonPath("$.items.length()").value(0))
        .andExpect(jsonPath("$.page").value(1))
        .andExpect(jsonPath("$.size").value(50));
    assertFieldError(
        mockMvc.perform(authedGet("/api/properties", cookie).param("size", "10")),
        "size",
        "NOT_ALLOWED");
  }

  @Test
  void 키워드는_매물명_주소_연결_고객명과_병합된_고객의_원래_이름을_찾는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long categoryId = categoryIdOf("APARTMENT");
    long byName = createProperty(cookie, "역삼 래미안", categoryId);
    long byAddress =
        register(
            cookie,
            "{\"name\":\"주소 매물\",\"categoryId\":" + categoryId + ",\"address\":\"서울 서초구 반포대로 9\"}");
    long byCustomer = createProperty(cookie, "고객 연결", categoryId);
    long byMerged = createProperty(cookie, "병합 연결", categoryId);
    long hong = insertCustomer(owner.office().getId(), owner.membership().getId(), "홍길동");
    long primary = insertCustomer(owner.office().getId(), owner.membership().getId(), "김주인");
    long merged = insertCustomer(owner.office().getId(), owner.membership().getId(), "박이전");
    linkOwnerOccupant(owner.office().getId(), byCustomer, hong, "OWNER", "2024-01-01");
    linkOwnerOccupant(owner.office().getId(), byMerged, primary, "OWNER", "2024-01-01");
    linkOwnerOccupant(owner.office().getId(), byName, hong, "OWNER", "2024-01-01");
    linkOwnerOccupant(owner.office().getId(), byName, hong, "OCCUPANT", "2024-01-01");
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id) VALUES (?, ?, ?)",
        primary,
        merged,
        owner.membership().getId());
    assertIds(cookie, "래미안", byName);
    assertIds(cookie, "반포대로", byAddress);
    assertIds(cookie, "홍길", byName, byCustomer);
    assertIds(cookie, "박이전", byMerged);
    assertIds(cookie, "100%_없음", new long[0]);
  }

  @Test
  void 키워드_검색_페이지가_비어도_같은_사무소의_일치_건수는_유지한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long categoryId = categoryIdOf("APARTMENT");
    createProperty(cookie, "검색 대상", categoryId);
    createProperty(cookieOf(other), "검색 대상", categoryId);
    mockMvc
        .perform(authedGet("/api/properties", cookie).param("keyword", "검색").param("page", "1"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items").isEmpty());
  }

  private void assertIds(Cookie cookie, String keyword, long... expected) throws Exception {
    var result =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/properties", cookie).param("keyword", keyword))
                .andExpect(status().isOk())
                .andReturn());
    var slice =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs("/api/properties/slice", queryBody(0, "keyword", keyword), cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(slice.get("items")).isEqualTo(result.get("items"));
    java.util.List<Long> actual = new java.util.ArrayList<>();
    result.get("items").forEach(item -> actual.add(item.get("propertyId").longValue()));
    org.assertj.core.api.Assertions.assertThat(actual)
        .containsExactlyInAnyOrderElementsOf(java.util.Arrays.stream(expected).boxed().toList());
  }

  @Test
  void sliceAndCountKeepLegacyOrderingAndOfficeBoundary() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var otherOwner = newStaff(OfficeMembershipRole.OWNER);
    var thirdOwner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long categoryId = categoryIdOf("APARTMENT");
    for (int i = 0; i < 26; i++) {
      createProperty(cookie, "Slice test " + i, categoryId);
    }
    createProperty(cookieOf(otherOwner), "Slice test 0", categoryId);
    createProperty(cookieOf(thirdOwner), "Slice test 0", categoryId);
    for (int page = 0; page < 2; page++) {
      var legacy =
          AuthFlowSupport.json(
              mockMvc
                  .perform(
                      authedGet("/api/properties", cookie)
                          .param("keyword", "slice test")
                          .param("sort", "name,asc")
                          .param("page", Integer.toString(page)))
                  .andExpect(status().isOk())
                  .andReturn());
      var slice =
          AuthFlowSupport.json(
              mockMvc
                  .perform(
                      jsonPostAs(
                          "/api/properties/slice",
                          queryBody(page, "keyword", "slice test", "sort", "name,asc"),
                          cookieOf(agent)))
                  .andExpect(status().isOk())
                  .andExpect(header().string("Cache-Control", "no-store"))
                  .andExpect(jsonPath("$.hasNext").value(page == 0))
                  .andExpect(jsonPath("$.totalElements").doesNotExist())
                  .andReturn());
      assertThat(slice.get("items")).isEqualTo(legacy.get("items"));
    }
    mockMvc
        .perform(
            jsonPostAs(
                "/api/properties/count", queryBody(null, "keyword", "slice test"), cookieOf(agent)))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.totalElements").value(26));
    mockMvc
        .perform(
            jsonPostAs(
                "/api/properties/count",
                queryBody(null, "keyword", "slice test"),
                cookieOf(thirdOwner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1));
    mockMvc
        .perform(jsonPostAs("/api/properties/slice", queryBody(0, "moveInBy", "invalid"), cookie))
        .andExpect(status().isBadRequest());
    for (int limit : new int[] {1, 25, 26, 27, 10_000}) {
      mockMvc
          .perform(
              jsonPostAs(
                  "/api/properties/count",
                  withLimit(queryBody(null, "keyword", "slice test"), limit),
                  cookieOf(agent)))
          .andExpect(status().isOk())
          .andExpect(header().string("Cache-Control", "no-store"))
          .andExpect(jsonPath("$.totalElements").value(Math.min(limit, 26)))
          .andExpect(jsonPath("$.capped").value(limit < 26));
    }
    mockMvc
        .perform(
            jsonPostAs(
                "/api/properties/count",
                withLimit(queryBody(null, "keyword", "slice test"), 1),
                cookieOf(thirdOwner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.capped").value(false));
    mockMvc
        .perform(
            jsonPostAs("/api/properties/count", withLimit(queryBody(null), 1), cookieOf(agent)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.capped").value(false))
        .andExpect(jsonPath("$.totalElements").value(26));
    mockMvc
        .perform(
            jsonPostAs(
                "/api/properties/count",
                withLimit(queryBody(null, "areaType", "EXCLUSIVE"), 1),
                cookieOf(agent)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.capped").value(false))
        .andExpect(jsonPath("$.totalElements").value(26));
    mockMvc
        .perform(
            jsonPostAs(
                "/api/properties/count",
                queryBody(null, "keyword", "slice test", "sort", "unknown,asc"),
                cookieOf(agent)))
        .andExpect(status().isBadRequest());
    for (int invalid : new int[] {0, 10_001}) {
      mockMvc
          .perform(
              jsonPostAs(
                  "/api/properties/count",
                  withLimit(queryBody(null, "keyword", "slice test"), invalid),
                  cookieOf(agent)))
          .andExpect(status().isBadRequest());
    }
  }

  private static String withLimit(String body, int limit) {
    var request = (tools.jackson.databind.node.ObjectNode) QUERIES.readTree(body);
    request.put("limit", limit);
    return request.toString();
  }

  @Test
  void 카테고리_담당자_등록단계_보관_필터와_거래유형별_가격_면적_범위를_적용한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long apartment = categoryIdOf("APARTMENT");
    long office = categoryIdOf("OFFICETEL");
    long a =
        register(
            cookie,
            "{\"name\":\"A\",\"categoryId\":"
                + apartment
                + ",\"exclusiveAreaSqm\":59.8,\"commonAreaSqm\":25.2,\"managingMembershipId\":"
                + agent.membership().getId()
                + "}");
    long b =
        register(
            cookie,
            "{\"name\":\"B\",\"categoryId\":"
                + office
                + ",\"exclusiveAreaSqm\":84,\"commonAreaSqm\":15}");
    long c = createProperty(cookie, "C", apartment);
    insertOffer(a, "MONTHLY", "AVAILABLE", null, 20_000_000L, 900_000L);
    insertOffer(b, "SALE", "NEGOTIATING", 500_000_000L, null, null);
    insertOffer(c, "JEONSE", "COMPLETED", null, 300_000_000L, null);
    archive(c);
    jdbcTemplate.update(
        "UPDATE property SET registration_stage = 'ACTIVE', address = 'x', managing_membership_id ="
            + " ? WHERE id = ?",
        owner.membership().getId(),
        b);

    assertOnly(cookie, a, "categoryId", String.valueOf(apartment));
    assertOnly(cookie, a, "managingMembershipId", String.valueOf(agent.membership().getId()));
    assertOnly(cookie, b, "registrationStage", "ACTIVE");
    assertOnly(cookie, c, "archived", "true");
    assertOnly(cookie, b, "dealType", "SALE");
    assertOnly(cookie, a, "dealType", "MONTHLY");
    mockMvc
        .perform(authedGet("/api/properties", cookie).param("dealType", "JEONSE"))
        .andExpect(jsonPath("$.totalElements").value(0));
    assertOnly(cookie, b, "dealType", "SALE", "priceMin", "400000000", "priceMax", "600000000");
    mockMvc
        .perform(
            authedGet("/api/properties", cookie)
                .param("dealType", "SALE")
                .param("priceMax", "100000000"))
        .andExpect(jsonPath("$.totalElements").value(0));
    assertOnly(cookie, a, "areaType", "EXCLUSIVE", "areaMax", "60");
    assertOnly(cookie, b, "areaType", "EXCLUSIVE", "areaMin", "80");
    assertOnly(cookie, b, "areaType", "COMMON", "areaMax", "20");
    assertOnly(cookie, a, "areaType", "COMMON", "areaMin", "20");
    mockMvc
        .perform(
            authedGet("/api/properties", cookie)
                .param("registrationStage", "ACTIVE")
                .param("archived", "true"))
        .andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 수동_검색은_지역_경계와_입주_유형을_사무소_안에서_구분한다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    Cookie second = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    Cookie third = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long fixed = listedProperty(owner, "서울시   강남구 첫길 10", ",\"moveInDate\":\"2030-01-10\"");
    long negotiable = listedProperty(owner, "서울 강남구 둘길 20", ",\"moveInNegotiable\":true");
    long unknown = listedProperty(owner, "서울특별시 강남구 셋길 30", "");
    long otherRegion = listedProperty(owner, "경기도 광주시 강남구로 40", ",\"moveInDate\":\"2030-01-10\"");
    listedProperty(second, "서울 강남구 넷길 50", ",\"moveInDate\":\"2030-01-09\"");
    listedProperty(third, "서울 강남구 다섯길 60", ",\"moveInDate\":\"2030-01-09\"");

    assertOnly(
        owner, fixed, "searchScope", "AVAILABLE", "region", "서울특별시 강남구", "moveInBy", "2030-01-10");
    mockMvc
        .perform(
            jsonPostAs(
                "/api/properties/search",
                """
                {"criteria":{"searchScope":"AVAILABLE","region":"서울특별시 강남구","moveInBy":"2030-01-10"},
                 "page":0,"size":25}
                """,
                owner))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].propertyId").value(fixed));
    assertOnly(
        owner,
        negotiable,
        "searchScope",
        "AVAILABLE",
        "region",
        "서울 강남구",
        "moveInType",
        "NEGOTIABLE");
    assertOnly(owner, unknown, "searchScope", "AVAILABLE", "region", "서울", "moveInType", "UNKNOWN");
    assertOnly(
        owner, otherRegion, "searchScope", "AVAILABLE", "region", "경기 광주시", "moveInType", "FIXED");
    mockMvc
        .perform(
            authedGet("/api/properties", owner)
                .param("searchScope", "AVAILABLE")
                .param("region", "서울특별시 강남구")
                .param("moveInBy", "2030-01-09"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    assertFieldError(
        mockMvc.perform(authedGet("/api/properties", owner).param("region", "강남구")),
        "searchScope",
        "REQUIRED");
    assertFieldError(
        mockMvc.perform(
            authedGet("/api/properties", owner)
                .param("searchScope", "AVAILABLE")
                .param("moveInType", "NEGOTIABLE")
                .param("moveInBy", "2030-01-10")),
        "moveInBy",
        "NOT_ALLOWED");
  }

  private long listedProperty(Cookie cookie, String address, String additionalFields)
      throws Exception {
    long id =
        register(
            cookie,
            "{\"name\":\"수동검색\",\"categoryId\":"
                + categoryIdOf("APARTMENT")
                + ",\"address\":\""
                + address
                + "\""
                + additionalFields
                + "}");
    insertOffer(id, "SALE", "AVAILABLE", 500_000_000L, null, null);
    return id;
  }

  private void assertOnly(Cookie cookie, long expected, String... params) throws Exception {
    var request = authedGet("/api/properties", cookie);
    for (int i = 0; i < params.length; i += 2) {
      request.param(params[i], params[i + 1]);
    }
    mockMvc
        .perform(request)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].propertyId").value(expected));
    mockMvc
        .perform(jsonPostAs("/api/properties/slice", queryBody(0, params), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.hasNext").value(false))
        .andExpect(jsonPath("$.items[0].propertyId").value(expected));
    mockMvc
        .perform(jsonPostAs("/api/properties/count", queryBody(null, params), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1));
  }

  @Test
  void 목록에_소유자_점유자_활성_제안과_만기일_출처를_담는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id =
        register(
            cookie,
            "{\"name\":\"만기\",\"categoryId\":"
                + categoryIdOf("OFFICETEL")
                + ",\"referenceLeaseEndDate\":\"2027-02-28\",\"referenceLeaseEndSource\":\"구두\"}");
    long ownerCustomer = insertCustomer(owner.office().getId(), owner.membership().getId(), "소유자");
    long occupant = insertCustomer(owner.office().getId(), owner.membership().getId(), "점유자");
    long expired = insertCustomer(owner.office().getId(), owner.membership().getId(), "종료됨");
    linkOwnerOccupant(owner.office().getId(), id, ownerCustomer, "OWNER", "2024-01-01");
    linkOwnerOccupant(owner.office().getId(), id, occupant, "OCCUPANT", "2025-01-01");
    jdbcTemplate.update(
        "INSERT INTO property_owner_occupant (office_id, property_id, customer_id, role,"
            + " start_date, end_date) VALUES (?, ?, ?, 'OCCUPANT', '2020-01-01', '2021-01-01')",
        owner.office().getId(),
        id,
        expired);
    insertOffer(id, "MONTHLY", "AVAILABLE", null, 1000L, 50L);
    insertOffer(id, "SALE", "COMPLETED", 9L, null, null);
    mockMvc
        .perform(authedGet("/api/properties", cookie))
        .andExpect(jsonPath("$.items[0].ownerNames[0]").value("소유자"))
        .andExpect(jsonPath("$.items[0].occupantNames.length()").value(1))
        .andExpect(jsonPath("$.items[0].occupantNames[0]").value("점유자"))
        .andExpect(jsonPath("$.items[0].activeOfferSummary.length()").value(1))
        .andExpect(jsonPath("$.items[0].activeOfferSummary[0].dealType").value("MONTHLY"))
        .andExpect(jsonPath("$.items[0].activeOfferSummary[0].depositAmount").value(1000))
        .andExpect(jsonPath("$.items[0].leaseEndDate").value("2027-02-28"))
        .andExpect(jsonPath("$.items[0].leaseEndSource").value("REFERENCE"));
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id) VALUES"
            + " (?, ?, 'MONTHLY', ?)",
        owner.office().getId(),
        id,
        owner.membership().getId());
    jdbcTemplate.update(
        "UPDATE contract SET contract_status = 'SIGNED', seller_landlord_name = 'a',"
            + " buyer_tenant_name = 'b', signed_date = '2026-01-01', balance_due_date ="
            + " '2026-02-01', deposit_amount = 1, monthly_rent_amount = 1, lease_start_date ="
            + " '2026-03-01', lease_end_date = '2028-03-01' WHERE property_id = ?",
        id);
    mockMvc
        .perform(authedGet("/api/properties", cookie))
        .andExpect(jsonPath("$.items[0].leaseEndDate").value("2028-03-01"))
        .andExpect(jsonPath("$.items[0].leaseEndSource").value("CONTRACT"));
  }

  @Test
  void 목록_조건이_맞지_않으면_400이고_범위가_뒤집히면_INVALID_RANGE이다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    assertFieldError(
        mockMvc.perform(authedGet("/api/properties", cookie).param("areaMin", "10")),
        "areaType",
        "REQUIRED");
    assertFieldError(
        mockMvc.perform(authedGet("/api/properties", cookie).param("priceMin", "10")),
        "dealType",
        "REQUIRED");
    assertFieldError(
        mockMvc.perform(authedGet("/api/properties", cookie).param("dealType", "RENT")),
        "dealType",
        "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(authedGet("/api/properties", cookie).param("categoryId", "abc")),
        "categoryId",
        "TYPE_MISMATCH");
    assertError(
        mockMvc.perform(
            authedGet("/api/properties", cookie)
                .param("dealType", "SALE")
                .param("priceMin", "10")
                .param("priceMax", "5")),
        ErrorCode.INVALID_RANGE);
    assertError(
        mockMvc.perform(
            authedGet("/api/properties", cookie)
                .param("areaType", "LAND")
                .param("areaMin", "10")
                .param("areaMax", "5")),
        ErrorCode.INVALID_RANGE);
  }

  @Test
  void 상세는_사진_커스텀필드_거래제안과_연결된_방문_계약_조율_소유관계를_담는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    long membershipId = owner.membership().getId();
    long id = createProperty(cookie, "상세", categoryIdOf("OFFICETEL"));
    long customer = insertCustomer(officeId, membershipId, "이수요");
    long landlord = insertCustomer(officeId, membershipId, "김휴이");
    long linkId = linkOwnerOccupant(officeId, id, landlord, "OWNER", "2024-01-01");
    insertOffer(id, "MONTHLY", "AVAILABLE", null, 20_000_000L, 900_000L);
    long floor = fieldIdOf("OFFICETEL", "해당층");
    mockMvc
        .perform(
            jsonPutAs("/api/properties/" + id + "/fields/" + floor, "{\"value\":12}", cookie, 1))
        .andExpect(status().isOk());
    byte[] png = com.sairo.be.domain.property.service.PhotoSanitizerTest.minimalPng();
    mockMvc
        .perform(photoUpload("/api/properties/" + id + "/photos", cookie, png, "image/png", "거실"))
        .andExpect(status().isCreated());
    long coordination = insertCoordination(officeId, customer, membershipId, "CONFIRMED");
    long candidate = insertCandidate(coordination, officeId, id);
    insertScheduleItem(coordination, officeId, candidate, "COMPLETED");
    insertScheduleItem(coordination, officeId, candidate, "SCHEDULED");
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id) VALUES"
            + " (?, ?, 'JEONSE', ?)",
        officeId,
        id,
        membershipId);
    mockMvc
        .perform(authedGet("/api/properties/" + id, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.propertyId").value(id))
        .andExpect(jsonPath("$.categoryName").value("오피스텔"))
        .andExpect(jsonPath("$.photos.length()").value(1))
        .andExpect(jsonPath("$.photos[0].description").value("거실"))
        .andExpect(jsonPath("$.photos[0].url").value(not(containsString("response-"))))
        .andExpect(jsonPath("$.photos[0].urlExpiresAt").isString())
        .andExpect(jsonPath("$.customFields[0].fieldName").value("해당층"))
        .andExpect(jsonPath("$.customFields[0].fieldType").value("NUMBER"))
        .andExpect(jsonPath("$.customFields[0].value").value(12))
        .andExpect(jsonPath("$.offers[0].dealType").value("MONTHLY"))
        .andExpect(jsonPath("$.offers[0].depositAmount").value(20000000))
        .andExpect(jsonPath("$.offers[0].salePrice").doesNotExist())
        .andExpect(jsonPath("$.ownerOccupants[0].linkId").value(linkId))
        .andExpect(jsonPath("$.ownerOccupants[0].customerName").value("김휴이"))
        .andExpect(jsonPath("$.activeCoordinations[0].status").value("CONFIRMED"))
        .andExpect(jsonPath("$.activeCoordinations[0].customerName").value("이수요"))
        .andExpect(jsonPath("$.visits.length()").value(1))
        .andExpect(jsonPath("$.visits[0].result").value("COMPLETED"))
        .andExpect(jsonPath("$.contracts[0].contractStatus").value("DRAFT"))
        .andExpect(jsonPath("$.archivedCustomFields.length()").value(0))
        .andExpect(jsonPath("$.deletedAt").doesNotExist())
        .andExpect(jsonPath("$.officeId").value(officeId))
        .andExpect(jsonPath("$.version").value(3));
  }

  @Test
  void 상세의_소유_점유자_전화번호는_고객_상세와_같고_없으면_null이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    long membershipId = owner.membership().getId();
    long id = createProperty(cookie, "연락처", categoryIdOf("OFFICETEL"));
    long landlord = insertCustomer(officeId, membershipId, "김소유");
    long tenant = insertCustomer(officeId, membershipId, "박점유");
    jdbcTemplate.update(
        "UPDATE customer SET phone = '010-0000-0001', deleted_at = now() WHERE id = ?", landlord);
    linkOwnerOccupant(officeId, id, landlord, "OWNER", "2024-02-01");
    linkOwnerOccupant(officeId, id, tenant, "OCCUPANT", "2024-01-01");
    mockMvc
        .perform(authedGet("/api/customers/" + landlord, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.phone").value("010-0000-0001"));
    mockMvc
        .perform(authedGet("/api/properties/" + id, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.ownerOccupants[0].customerId").value(landlord))
        .andExpect(jsonPath("$.ownerOccupants[0].phone").value("010-0000-0001"))
        .andExpect(jsonPath("$.ownerOccupants[1].customerId").value(tenant))
        .andExpect(jsonPath("$.ownerOccupants[1].phone").value(nullValue()));
  }

  @Test
  void 상세는_보관된_매물도_돌려주고_보관된_필드값은_이전_카테고리와_함께_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createProperty(cookie, "보관 필드", categoryIdOf("OFFICETEL"));
    long floor = fieldIdOf("OFFICETEL", "해당층");
    mockMvc
        .perform(
            jsonPutAs("/api/properties/" + id + "/fields/" + floor, "{\"value\":7}", cookie, 1))
        .andExpect(status().isOk());
    jdbcTemplate.update(
        "UPDATE property_field_value SET is_archived = true WHERE property_id = ?", id);
    archive(id);
    mockMvc
        .perform(authedGet("/api/properties/" + id, cookie))
        .andExpect(jsonPath("$.customFields.length()").value(0))
        .andExpect(jsonPath("$.archivedCustomFields[0].value").value(7))
        .andExpect(jsonPath("$.archivedCustomFields[0].previousCategoryName").value("오피스텔"))
        .andExpect(jsonPath("$.deletedAt").isString());
  }

  @Test
  void 상세는_다른_사무소_매물과_없는_매물에_404이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(owner), "비공개", categoryIdOf("OFFICETEL"));
    assertError(
        mockMvc.perform(authedGet("/api/properties/" + id, cookieOf(other))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(authedGet("/api/properties/999999", cookieOf(owner))),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 다른_사무소의_방문과_조율은_상세에_보이지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createProperty(cookie, "격리", categoryIdOf("OFFICETEL"));
    long otherCustomer =
        insertCustomer(other.office().getId(), other.membership().getId(), "타사무소고객");
    long coordination =
        insertCoordination(
            other.office().getId(), otherCustomer, other.membership().getId(), "CONFIRMED");
    jdbcTemplate.update(
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
            + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1)",
        coordination,
        other.office().getId(),
        id,
        owner.office().getId());
    mockMvc
        .perform(authedGet("/api/properties/" + id, cookie))
        .andExpect(jsonPath("$.activeCoordinations.length()").value(0))
        .andExpect(jsonPath("$.visits.length()").value(0));
  }

  protected long insertCoordination(
      long officeId, long customerId, long membershipId, String status) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
                + " period_start_date, period_end_date) VALUES (?, ?, ?, ?, '2026-12-01',"
                + " '2026-12-05') RETURNING id",
            Long.class,
            officeId,
            customerId,
            membershipId,
            status);
    return id == null ? -1 : id;
  }

  protected long insertCandidate(long coordinationId, long officeId, long propertyId) {
    Long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
                + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1) RETURNING id",
            Long.class,
            coordinationId,
            officeId,
            propertyId,
            officeId);
    return id == null ? -1 : id;
  }

  protected void insertScheduleItem(
      long coordinationId, long officeId, long candidateId, String result) {
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order, result, actual_visited_at) VALUES"
            + " (?, ?, ?, '2026-12-02 10:00+09', '2026-12-02 10:30+09', 1, ?, CASE WHEN ? ="
            + " 'COMPLETED' THEN '2026-12-02 10:03+09'::timestamptz END)",
        coordinationId,
        officeId,
        candidateId,
        result,
        result);
  }

  private void signedSale(TestData.Staff staff, long propertyId) {
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date,"
            + " balance_due_date, sale_price) VALUES (?, ?, 'SALE', ?, 'SIGNED', '갑', '을',"
            + " '2026-01-01', '2026-02-01', 1)",
        staff.office().getId(),
        propertyId,
        staff.membership().getId());
  }

  private void signedLease(TestData.Staff staff, long propertyId, long deposit, Long rent) {
    jdbcTemplate.update(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date,"
            + " balance_due_date, lease_start_date, lease_end_date, deposit_amount,"
            + " monthly_rent_amount) VALUES (?, ?, ?, ?, 'SIGNED', '갑', '을', '2026-01-01',"
            + " '2026-02-01', '2026-02-01', '2028-01-31', ?, ?)",
        staff.office().getId(),
        propertyId,
        rent == null ? "JEONSE" : "MONTHLY",
        staff.membership().getId(),
        deposit,
        rent);
  }

  @Test
  void 완료_거래의_가격은_체결된_계약의_금액으로도_찾는다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long category = categoryIdOf("APARTMENT");
    long sale = createProperty(cookie, "매매 계약", category);
    long jeonse = createProperty(cookie, "전세 계약", category);
    long monthly = createProperty(cookie, "월세 계약", category);
    signedSale(owner, sale);
    jdbcTemplate.update("UPDATE contract SET sale_price = 500 WHERE property_id = ?", sale);
    signedLease(owner, jeonse, 300, null);
    signedLease(owner, monthly, 100, 70L);
    record Deal(String type, long property, int price) {}
    for (var deal :
        List.of(
            new Deal("SALE", sale, 500),
            new Deal("JEONSE", jeonse, 300),
            new Deal("MONTHLY", monthly, 70))) {
      for (int[] range : new int[][] {{0, 0}, {-1, 1}, {1, 2}, {-2, -1}}) {
        boolean inside = range[0] <= 0 && range[1] >= 0;
        assertDealStatus(
            cookie,
            inside ? List.of(deal.property()) : List.of(),
            "dealStatus",
            "COMPLETED",
            "dealType",
            deal.type(),
            "priceMin",
            String.valueOf(deal.price() + range[0]),
            "priceMax",
            String.valueOf(deal.price() + range[1]));
      }
    }
  }

  @Test
  void 완료_거래의_가격은_체결된_계약이_있으면_계약_금액만_보고_없을_때만_완료_제안_금액을_본다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long category = categoryIdOf("APARTMENT");
    long sale = createProperty(cookie, "깎아 판 집", category);
    long monthly = createProperty(cookie, "월세를 깎은 집", category);
    long otherType = createProperty(cookie, "매매 제안과 전세 계약", category);
    insertOffer(sale, "SALE", "COMPLETED", 500L, null, null);
    signedSale(owner, sale);
    jdbcTemplate.update("UPDATE contract SET sale_price = 450 WHERE property_id = ?", sale);
    insertOffer(monthly, "MONTHLY", "COMPLETED", null, 100L, 80L);
    signedLease(owner, monthly, 100, 70L);
    insertOffer(otherType, "SALE", "COMPLETED", 600L, null, null);
    signedLease(owner, otherType, 300, null);
    assertCompletedAt(cookie, "SALE", 450, sale);
    assertCompletedAt(cookie, "SALE", 500);
    assertCompletedAt(cookie, "MONTHLY", 70, monthly);
    assertCompletedAt(cookie, "MONTHLY", 80);
    assertCompletedAt(cookie, "SALE", 600, otherType);
    assertCompletedAt(cookie, "JEONSE", 300, otherType);
    assertDealStatus(
        cookie, List.of(sale, otherType), "dealStatus", "COMPLETED", "dealType", "SALE");
    assertDealStatus(cookie, List.of(sale, monthly, otherType), "dealStatus", "COMPLETED");

    jdbcTemplate.update(
        "UPDATE contract SET contract_status = 'CANCELLED' WHERE property_id = ?", sale);
    assertCompletedAt(cookie, "SALE", 450);
    assertCompletedAt(cookie, "SALE", 500, sale);
  }

  private void assertCompletedAt(Cookie cookie, String dealType, int price, Long... expected)
      throws Exception {
    assertDealStatus(
        cookie,
        List.of(expected),
        "dealStatus",
        "COMPLETED",
        "dealType",
        dealType,
        "priceMin",
        String.valueOf(price),
        "priceMax",
        String.valueOf(price));
  }

  private void assertDealStatus(Cookie cookie, List<Long> expected, String... criteria)
      throws Exception {
    var slice =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/properties/slice", queryBody(null, criteria), cookie))
                .andExpect(status().isOk())
                .andReturn());
    List<Long> found = new ArrayList<>();
    slice.get("items").forEach(item -> found.add(item.get("propertyId").longValue()));
    assertThat(found).containsExactlyInAnyOrderElementsOf(expected);
    mockMvc
        .perform(jsonPostAs("/api/properties/count", queryBody(null, criteria), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(expected.size()));
    var list = authedGet("/api/properties", cookie);
    for (int i = 0; i < criteria.length; i += 2) {
      list.param(criteria[i], criteria[i + 1]);
    }
    mockMvc
        .perform(list)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(expected.size()));
  }

  @Test
  void 거래_상태로_가능_협의_완료_보류_매물을_나눈다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long category = categoryIdOf("APARTMENT");
    long available = createProperty(cookie, "가능", category);
    long negotiating = createProperty(cookie, "협의", category);
    long both = createProperty(cookie, "둘 다", category);
    long completed = createProperty(cookie, "완료", category);
    long signedOnly = createProperty(cookie, "계약만", category);
    long signedOpen = createProperty(cookie, "체결 뒤 제안이 남음", category);
    long withdrawn = createProperty(cookie, "보류", category);
    long completedThenWithdrawn = createProperty(cookie, "완료 뒤 거둠", category);
    long reopened = createProperty(cookie, "완료 뒤 다시 내놓음", category);
    createProperty(cookie, "제안 없음", category);
    insertOffer(available, "SALE", "AVAILABLE", 100L, null, null);
    insertOffer(negotiating, "SALE", "NEGOTIATING", 200L, null, null);
    insertOffer(both, "SALE", "AVAILABLE", 300L, null, null);
    insertOffer(both, "JEONSE", "NEGOTIATING", null, 50L, null);
    insertOffer(completed, "SALE", "COMPLETED", 400L, null, null);
    signedSale(owner, signedOnly);
    insertOffer(signedOpen, "SALE", "AVAILABLE", 500L, null, null);
    signedSale(owner, signedOpen);
    insertOffer(withdrawn, "SALE", "WITHDRAWN", 600L, null, null);
    insertOffer(completedThenWithdrawn, "SALE", "COMPLETED", 700L, null, null);
    insertOffer(completedThenWithdrawn, "SALE", "WITHDRAWN", 800L, null, null);
    insertOffer(reopened, "SALE", "COMPLETED", 900L, null, null);
    insertOffer(reopened, "JEONSE", "AVAILABLE", null, 60L, null);
    TestData.Staff other = newStaff(OfficeMembershipRole.OWNER);
    long foreign = createProperty(cookieOf(other), "타사 완료", category);
    insertOffer(foreign, "SALE", "COMPLETED", 400L, null, null);

    assertDealStatus(cookie, List.of(available, both, reopened), "dealStatus", "AVAILABLE");
    assertDealStatus(cookie, List.of(negotiating, both), "dealStatus", "NEGOTIATING");
    assertDealStatus(
        cookie,
        List.of(completed, signedOnly, signedOpen, completedThenWithdrawn),
        "dealStatus",
        "COMPLETED");
    assertDealStatus(cookie, List.of(withdrawn), "dealStatus", "WITHDRAWN");

    assertDealStatus(
        cookie,
        List.of(completed, signedOnly, signedOpen, completedThenWithdrawn, reopened),
        "dealStatus",
        "COMPLETED",
        "dealType",
        "SALE");
    assertDealStatus(cookie, List.of(both), "dealStatus", "NEGOTIATING", "dealType", "JEONSE");
    assertDealStatus(
        cookie,
        List.of(completed),
        "dealStatus",
        "COMPLETED",
        "dealType",
        "SALE",
        "priceMin",
        "350",
        "priceMax",
        "450");
    assertDealStatus(
        cookie,
        List.of(completed, completedThenWithdrawn),
        "dealStatus",
        "COMPLETED",
        "keyword",
        "완료");
    archive(completed);
    assertDealStatus(cookie, List.of(completed), "dealStatus", "COMPLETED", "archived", "true");
    assertDealStatus(cookie, List.of(negotiating), "dealStatus", "NEGOTIATING", "dealType", "SALE");
  }

  @Test
  void 거래_상태가_모르는_값이거나_거래_가능_범위와_어긋나면_400이다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    assertFieldError(
        mockMvc.perform(authedGet("/api/properties", cookie).param("dealStatus", "ON_HOLD")),
        "dealStatus",
        "NOT_ALLOWED");
    for (String scope : List.of("AVAILABLE", "VISIT")) {
      assertFieldError(
          mockMvc.perform(
              jsonPostAs(
                  "/api/properties/slice",
                  queryBody(null, "dealStatus", "COMPLETED", "searchScope", scope),
                  cookie)),
          "dealStatus",
          "NOT_ALLOWED");
      mockMvc
          .perform(
              jsonPostAs(
                  "/api/properties/slice",
                  queryBody(null, "dealStatus", "NEGOTIATING", "searchScope", scope),
                  cookie))
          .andExpect(status().isOk());
    }
  }

  @Test
  void 보관_필터에서_TestData_사무소_격리를_유지한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff other = newStaff(OfficeMembershipRole.OWNER);
    long id = createProperty(cookieOf(other), "타사", categoryIdOf("APARTMENT"));
    archive(id);
    mockMvc
        .perform(authedGet("/api/properties", cookieOf(owner)).param("archived", "true"))
        .andExpect(jsonPath("$.totalElements").value(0));
  }
}
