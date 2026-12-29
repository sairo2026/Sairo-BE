package com.sairo.be.domain.property.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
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
    return AuthFlowSupport.json(
        mockMvc.perform(request).andExpect(status().isOk()).andReturn());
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
    ok(
        jsonPatchAs(
            "/api/properties/" + id, "{\"landAreaSqm\":null}", cookie, propertyVersion(id)));
    expected.clear();
    assertEverywhere(cookie, id, expected);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT registration_stage FROM property WHERE id = ?", String.class, id))
        .isEqualTo("ACTIVE");
  }
}
