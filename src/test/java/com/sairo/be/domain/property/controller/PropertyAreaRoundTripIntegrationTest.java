package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class PropertyAreaRoundTripIntegrationTest extends PropertyIntegrationTestBase {

  private static final Map<String, String> TYPES = new LinkedHashMap<>();

  static {
    TYPES.put("exclusiveAreaSqm", "EXCLUSIVE");
    TYPES.put("commonAreaSqm", "COMMON");
    TYPES.put("supplyAreaSqm", "SUPPLY");
    TYPES.put("landAreaSqm", "LAND");
    TYPES.put("grossFloorAreaSqm", "GROSS_FLOOR");
  }

  private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private static void assertAreas(JsonNode node, Map<String, BigDecimal> expected) {
    for (String field : TYPES.keySet()) {
      BigDecimal value = expected.get(field);
      if (value == null) {
        assertThat(node.path(field).isMissingNode() || node.path(field).isNull())
            .as(field)
            .isTrue();
      } else {
        assertThat(node.path(field).decimalValue()).as(field).isEqualByComparingTo(value);
      }
    }
  }

  private void assertEverywhere(Cookie cookie, long id, Map<String, BigDecimal> expected)
      throws Exception {
    assertAreas(ok(authedGet("/api/properties/" + id, cookie)), expected);
    assertAreas(ok(authedGet("/api/properties", cookie)).get("items").get(0), expected);
    for (String path : new String[] {"search", "slice"}) {
      for (String criteria : new String[] {"{}", "{\"keyword\":\"면적\"}"}) {
        JsonNode page =
            ok(
                jsonPostAs(
                    "/api/properties/" + path,
                    "{\"criteria\":" + criteria + ",\"size\":25}",
                    cookie));
        assertThat(page.get("items").size()).isEqualTo(1);
        assertAreas(page.get("items").get(0), expected);
      }
    }
    for (var type : TYPES.entrySet()) {
      BigDecimal value = expected.get(type.getKey());
      BigDecimal bound = value == null ? BigDecimal.ZERO : value;
      JsonNode page =
          ok(
              jsonPostAs(
                  "/api/properties/search",
                  "{\"criteria\":{\"areaType\":\""
                      + type.getValue()
                      + "\",\"areaMin\":"
                      + bound
                      + (value == null ? "" : ",\"areaMax\":" + bound)
                      + "},\"size\":25}",
                  cookie));
      assertThat(page.get("items").size()).as(type.getKey()).isEqualTo(value == null ? 0 : 1);
    }
  }

  private void assertSource(JsonNode node, String source, String date) {
    assertThat(node.has("areaSource")).isTrue();
    assertThat(node.get("areaSource").isNull() ? null : node.get("areaSource").asString())
        .isEqualTo(source);
    assertThat(node.get("areaSourceDate").isNull() ? null : node.get("areaSourceDate").asString())
        .isEqualTo(date);
  }

  private void assertPatched(Cookie cookie, long id, String body, String source, String date)
      throws Exception {
    assertSource(
        ok(jsonPatchAs("/api/properties/" + id, body, cookie, propertyVersion(id))), source, date);
    assertSource(ok(authedGet("/api/properties/" + id, cookie)), source, date);
  }

  @Test
  void 면적의_출처와_기준일을_저장하고_출처_없이_면적이_바뀌면_지운다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/properties",
                            "{\"name\":\"대장 면적\",\"categoryId\":"
                                + categoryIdOf("OFFICETEL")
                                + ",\"exclusiveAreaSqm\":84.97,\"areaSource\":\"OFFICIAL\","
                                + "\"areaSourceDate\":\"2026-11-05\"}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("propertyId")
            .longValue();
    assertSource(ok(authedGet("/api/properties/" + id, cookie)), "OFFICIAL", "2026-11-05");

    assertPatched(cookie, id, "{\"memo\":\"메모만\"}", "OFFICIAL", "2026-11-05");
    assertPatched(
        cookie,
        id,
        "{\"exclusiveAreaSqm\":84.970,\"supplyAreaSqm\":null}",
        "OFFICIAL",
        "2026-11-05");
    assertPatched(cookie, id, "{\"supplyAreaSqm\":110}", null, null);
    assertPatched(
        cookie,
        id,
        "{\"exclusiveAreaSqm\":59.99,\"areaSource\":\"OFFICIAL\","
            + "\"areaSourceDate\":\"2026-12-01\"}",
        "OFFICIAL",
        "2026-12-01");
    assertPatched(cookie, id, "{\"areaSource\":\"MANUAL\"}", "MANUAL", null);
    assertPatched(cookie, id, "{\"areaSource\":\"OFFICIAL\"}", "OFFICIAL", null);
    assertPatched(cookie, id, "{\"areaSource\":null}", null, null);

    for (String body :
        List.of(
            "{\"areaSourceDate\":\"2026-12-01\"}",
            "{\"areaSource\":\"MANUAL\",\"areaSourceDate\":\"2026-12-01\"}")) {
      assertFieldError(
          mockMvc.perform(jsonPatchAs("/api/properties/" + id, body, cookie, propertyVersion(id))),
          "areaSourceDate",
          "NOT_ALLOWED");
    }
    assertFieldError(
        mockMvc.perform(
            jsonPatchAs(
                "/api/properties/" + id,
                "{\"areaSource\":\"GUESS\"}",
                cookie,
                propertyVersion(id))),
        "areaSource",
        "NOT_ALLOWED");
  }

  @Test
  void 출처를_모르는_서버가_면적만_고치면_공식_자료로_보이지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = createProperty(cookie, "함께 도는 서버", categoryIdOf("OFFICETEL"));
    String official =
        "{\"exclusiveAreaSqm\":84.97,\"supplyAreaSqm\":110.5,\"areaSource\":\"OFFICIAL\","
            + "\"areaSourceDate\":\"2026-11-05\"}";
    for (String change :
        List.of(
            "exclusive_area_sqm = 59.99",
            "supply_area_sqm = NULL",
            "land_area_sqm = 110.5, supply_area_sqm = NULL")) {
      assertPatched(cookie, id, official, "OFFICIAL", "2026-11-05");
      jdbcTemplate.update(
          "UPDATE property SET " + change + ", version = version + 1 WHERE id = ?", id);
      assertSource(ok(authedGet("/api/properties/" + id, cookie)), null, null);
      assertPatched(cookie, id, "{\"memo\":\"메모만\"}", null, null);
      jdbcTemplate.update("UPDATE property SET land_area_sqm = NULL WHERE id = ?", id);
    }
    assertPatched(cookie, id, official, "OFFICIAL", "2026-11-05");
    jdbcTemplate.update(
        "UPDATE property SET memo = '다른 항목', version = version + 1 WHERE id = ?", id);
    assertSource(ok(authedGet("/api/properties/" + id, cookie)), "OFFICIAL", "2026-11-05");
  }

  @Test
  void 다섯_면적은_하나씩_고치고_지워도_활성화와_모든_조회에서_나머지와_소수를_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createProperty(cookie, "면적 매물", categoryIdOf("OFFICETEL"));
    Map<String, BigDecimal> expected = new LinkedHashMap<>();
    assertEverywhere(cookie, id, expected);

    int cents = 11;
    for (String field : TYPES.keySet()) {
      BigDecimal value = new BigDecimal("40." + cents++);
      ok(
          jsonPatchAs(
              "/api/properties/" + id,
              "{\"" + field + "\":" + value + "}",
              cookie,
              propertyVersion(id)));
      expected.put(field, value);
      assertAreas(ok(authedGet("/api/properties/" + id, cookie)), expected);
    }
    assertEverywhere(cookie, id, expected);

    for (String field : TYPES.keySet()) {
      ok(
          jsonPatchAs(
              "/api/properties/" + id, "{\"" + field + "\":null}", cookie, propertyVersion(id)));
      expected.remove(field);
      assertAreas(ok(authedGet("/api/properties/" + id, cookie)), expected);
    }

    JsonNode active =
        ok(
            jsonPatchAs(
                "/api/properties/" + id,
                "{\"registrationStage\":\"ACTIVE\",\"address\":\"서울 어딘가 1\","
                    + "\"landAreaSqm\":0.01,\"managingMembershipId\":"
                    + owner.membership().getId()
                    + "}",
                cookie,
                propertyVersion(id)));
    expected.put("landAreaSqm", new BigDecimal("0.01"));
    assertThat(active.get("registrationStage").asString()).isEqualTo("ACTIVE");
    assertAreas(active, expected);
    ok(jsonPatchAs("/api/properties/" + id, "{\"landAreaSqm\":null}", cookie, propertyVersion(id)));
    expected.clear();
    assertEverywhere(cookie, id, expected);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT registration_stage FROM property WHERE id = ?", String.class, id))
        .isEqualTo("ACTIVE");
  }
}
