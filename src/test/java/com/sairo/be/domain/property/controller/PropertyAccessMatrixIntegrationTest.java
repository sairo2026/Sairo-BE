package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.PhotoSanitizerTest;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.RequestBuilder;

@IntegrationTest
@TestPropertySource(properties = "sairo.work.assigned-edit-only=true")
class PropertyAccessMatrixIntegrationTest extends PropertyIntegrationTestBase {

  private Map<String, Function<Cookie, RequestBuilder>> endpoints(long propertyId, long photoId) {
    long floor = fieldIdOf("OFFICETEL", "해당층");
    long category = categoryIdOf("OFFICETEL");
    long field = fieldIdOf("OFFICETEL", "주용도");
    Map<String, Function<Cookie, RequestBuilder>> map = new LinkedHashMap<>();
    map.put("GET /api/properties", c -> authedGet("/api/properties", c));
    map.put(
        "POST /api/properties/search",
        c -> jsonPostAs("/api/properties/search", "{\"criteria\":{}}", c));
    map.put(
        "POST /api/properties/slice",
        c -> jsonPostAs("/api/properties/slice", "{\"criteria\":{}}", c));
    map.put(
        "POST /api/properties/count",
        c -> jsonPostAs("/api/properties/count", "{\"criteria\":{}}", c));
    map.put(
        "POST /api/properties",
        c -> jsonPostAs("/api/properties", "{\"name\":\"가\",\"categoryId\":" + category + "}", c));
    map.put(
        "GET /api/properties/duplicate-check",
        c -> authedGet("/api/properties/duplicate-check", c).param("address", "주소"));
    map.put(
        "POST /api/properties/duplicate-check",
        c -> jsonPostAs("/api/properties/duplicate-check", "{\"address\":\"주소\"}", c));
    map.put("GET /api/properties/{id}", c -> authedGet("/api/properties/" + propertyId, c));
    map.put(
        "PATCH /api/properties/{id}",
        c -> jsonPatchAs("/api/properties/" + propertyId, "{\"name\":\"나\"}", c, 1));
    map.put(
        "POST /api/properties/{id}/photos",
        c ->
            photoUpload(
                "/api/properties/" + propertyId + "/photos",
                c,
                PhotoSanitizerTest.minimalPng(),
                "image/png",
                null));
    map.put(
        "GET /api/properties/{id}/photos/{photoId}/thumbnail",
        c -> authedGet("/api/properties/" + propertyId + "/photos/" + photoId + "/thumbnail", c));
    map.put(
        "PATCH /api/properties/{id}/photos/{photoId}",
        c ->
            jsonPatchAs(
                "/api/properties/" + propertyId + "/photos/" + photoId, "{\"sortOrder\":2}", c, 2));
    map.put(
        "PUT /api/properties/{id}/cover-photo",
        c ->
            jsonPutAs(
                "/api/properties/" + propertyId + "/cover-photo",
                "{\"photoId\":" + photoId + "}",
                c,
                2));
    map.put(
        "DELETE /api/properties/{id}/photos/{photoId}",
        c -> deleteAs("/api/properties/" + propertyId + "/photos/" + photoId, c));
    map.put(
        "PUT /api/properties/{id}/fields/{fieldId}",
        c ->
            jsonPutAs("/api/properties/" + propertyId + "/fields/" + floor, "{\"value\":3}", c, 1));
    map.put(
        "GET /api/properties/{id}/offers",
        c -> authedGet("/api/properties/" + propertyId + "/offers", c));
    map.put(
        "POST /api/properties/{id}/offers",
        c ->
            jsonPostAs(
                "/api/properties/" + propertyId + "/offers",
                "{\"dealType\":\"SALE\",\"salePrice\":1}",
                c));
    map.put(
        "PATCH /api/properties/{id}/offers/{offerId}",
        c ->
            jsonPatchAs(
                "/api/properties/" + propertyId + "/offers/99999", "{\"salePrice\":1}", c, 2));
    map.put(
        "PATCH /api/properties/{id}/category",
        c ->
            jsonPatchAs(
                "/api/properties/" + propertyId + "/category",
                "{\"categoryId\":" + category + "}",
                c,
                2));
    map.put(
        "POST /api/properties/{id}/restore",
        c -> jsonPostAs("/api/properties/" + propertyId + "/restore", "{}", c));
    map.put("GET /api/property-categories", c -> authedGet("/api/property-categories", c));
    map.put(
        "POST /api/property-categories",
        c -> jsonPostAs("/api/property-categories", "{\"name\":\"분류\"}", c));
    map.put(
        "PATCH /api/property-categories/{id}",
        c -> jsonPatchAs("/api/property-categories/" + category, "{\"active\":true}", c, null));
    map.put(
        "GET /api/property-categories/{id}/fields",
        c -> authedGet("/api/property-categories/" + category + "/fields", c));
    map.put(
        "POST /api/property-categories/{id}/fields",
        c ->
            jsonPostAs(
                "/api/property-categories/" + category + "/fields",
                "{\"fieldName\":\"새\",\"fieldType\":\"TEXT\"}",
                c));
    map.put(
        "PATCH /api/property-categories/{id}/fields/{fieldId}",
        c ->
            jsonPatchAs(
                "/api/property-categories/" + category + "/fields/" + field,
                "{\"active\":true}",
                c,
                null));
    map.put("DELETE /api/properties/{id}", c -> deleteAs("/api/properties/" + propertyId, c));
    return map;
  }

  @Test
  void privatePropertyReadPostsRequireCsrf() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (String suffix : java.util.List.of("search", "slice", "count")) {
      mockMvc
          .perform(
              post("/api/properties/" + suffix)
                  .cookie(owner)
                  .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                  .content("{\"criteria\":{}}"))
          .andExpect(status().isForbidden());
    }
  }

  private long[] fixture(Cookie ownerCookie) throws Exception {
    long propertyId = createProperty(ownerCookie, "기준", categoryIdOf("OFFICETEL"));
    var photo =
        com.sairo.be.support.AuthFlowSupport.json(
            mockMvc
                .perform(
                    photoUpload(
                        "/api/properties/" + propertyId + "/photos",
                        ownerCookie,
                        PhotoSanitizerTest.minimalPng(),
                        "image/png",
                        null))
                .andReturn());
    return new long[] {propertyId, photo.get("photoId").longValue()};
  }

  @Test
  void 로그인이_없으면_모든_엔드포인트가_401이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long[] ids = fixture(cookieOf(owner));
    for (var entry : endpoints(ids[0], ids[1]).entrySet()) {
      assertError(mockMvc.perform(entry.getValue().apply(null)), ErrorCode.UNAUTHENTICATED);
    }
  }

  @Test
  void 소속이_없는_회원은_모든_엔드포인트가_403이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long[] ids = fixture(cookieOf(owner));
    Cookie plain = kakaoSessionFor(saveEmailUser("nomember@example.com", "010-1212-3434"));
    for (var entry : endpoints(ids[0], ids[1]).entrySet()) {
      assertError(mockMvc.perform(entry.getValue().apply(plain)), ErrorCode.FORBIDDEN);
    }
  }

  @Test
  void 중개보조원은_모든_엔드포인트가_403이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long[] ids = fixture(cookieOf(owner));
    Cookie deputy = cookieOf(staffIn(owner.office(), OfficeMembershipRole.DEPUTY));
    for (var entry : endpoints(ids[0], ids[1]).entrySet()) {
      assertError(mockMvc.perform(entry.getValue().apply(deputy)), ErrorCode.FORBIDDEN);
    }
  }

  boolean assignedEditOnly() {
    return true;
  }

  @Test
  void 기능_조회는_담당자만_고치는지를_설정대로_알려_준다() throws Exception {
    for (var role : OfficeMembershipRole.values()) {
      mockMvc
          .perform(authedGet("/api/work/features", cookieOf(newStaff(role))))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.assignedEditOnly").value(assignedEditOnly()));
    }
  }

  private enum Actor {
    OWNER,
    MANAGER,
    UNASSIGNED
  }

  @ParameterizedTest
  @EnumSource(Actor.class)
  void 매물_엔드포인트는_대표와_담당자와_미담당자의_권한을_구분한다(Actor actor) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long[] ids = fixture(cookieOf(owner));
    if (actor != Actor.UNASSIGNED) {
      jdbcTemplate.update(
          "UPDATE property SET managing_membership_id = ? WHERE office_id = ? AND id = ?",
          agent.membership().getId(),
          owner.office().getId(),
          ids[0]);
    }
    Set<String> restricted =
        Set.of(
            "PATCH /api/properties/{id}",
            "PATCH /api/properties/{id}/category",
            "POST /api/properties/{id}/restore",
            "DELETE /api/properties/{id}");
    Cookie caller = cookieOf(actor == Actor.OWNER ? owner : agent);
    var requests = endpoints(ids[0], ids[1]);
    assertThat(requests.keySet()).containsAll(restricted);
    for (var entry : requests.entrySet()) {
      var result = mockMvc.perform(entry.getValue().apply(caller));
      if (assignedEditOnly() && actor == Actor.UNASSIGNED && restricted.contains(entry.getKey())) {
        assertError(result, ErrorCode.FORBIDDEN);
      } else if ("PATCH /api/property-categories/{id}".equals(entry.getKey())
          || "PATCH /api/property-categories/{id}/fields/{fieldId}".equals(entry.getKey())) {
        assertError(result, ErrorCode.SYSTEM_CATEGORY_IMMUTABLE);
      } else {
        var response = result.andReturn().getResponse();
        assertThat(response.getStatus()).as(entry.getKey()).isBetween(200, 499).isNotIn(401, 403);
        assertThat(response.getContentAsString())
            .as(entry.getKey())
            .doesNotContain("\"UNAUTHENTICATED\"", "\"FORBIDDEN\"");
      }
    }
  }

  @Test
  void 다른_사무소_구성원은_매물_하위_엔드포인트에서_404를_받는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long[] ids = fixture(cookieOf(owner));
    Cookie foreign = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String before = rowsOf(ids[0]);
    for (var entry : endpoints(ids[0], ids[1]).entrySet()) {
      if (!entry.getKey().contains("{id}") || entry.getKey().contains("property-categories")) {
        continue;
      }
      mockMvc.perform(entry.getValue().apply(foreign)).andExpect(status().isNotFound());
    }
    assertThat(rowsOf(ids[0])).isEqualTo(before);
  }

  private String rowsOf(long propertyId) {
    return jdbcTemplate.queryForObject(
        "SELECT (SELECT p.version || ':' || p.updated_at::text || ':' ||"
            + " coalesce(p.deleted_at::text, '-') || ':' || p.occupancy_status FROM property p"
            + " WHERE p.id = ?) || '|' || (SELECT coalesce(string_agg(ph.id || ':' ||"
            + " ph.sort_order, ',' ORDER BY ph.id), '-') FROM property_photo ph WHERE"
            + " ph.property_id = ?)",
        String.class,
        propertyId,
        propertyId);
  }
}
