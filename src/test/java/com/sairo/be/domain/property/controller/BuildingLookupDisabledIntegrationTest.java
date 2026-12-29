package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

@IntegrationTest
class BuildingLookupDisabledIntegrationTest extends PropertyIntegrationTestBase {

  private static final String KEY = "4183031021" + "1" + "0066" + "0000" + "007779";

  private static Map<String, String> bodies() {
    Map<String, String> bodies = new LinkedHashMap<>();
    bodies.put("/api/addresses/buildings/search", "{\"query\":\"가상로 912\"}");
    bodies.put("/api/addresses/buildings/register", "{\"buildingKey\":\"" + KEY + "\"}");
    bodies.put("/api/addresses/buildings/units", "{\"buildingKey\":\"" + KEY + "\"}");
    bodies.put(
        "/api/addresses/buildings/unit-area",
        "{\"buildingKey\":\"" + KEY + "\",\"unitName\":\"1001호\"}");
    return bodies;
  }

  @Test
  void 기능이_꺼져_있으면_모든_경로가_200으로_조회불가를_알리고_직접_입력을_안내한다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (var entry : bodies().entrySet()) {
      mockMvc
          .perform(jsonPostAs(entry.getKey(), entry.getValue(), owner))
          .andExpect(status().isOk())
          .andExpect(header().string("Cache-Control", containsString("no-store")))
          .andExpect(jsonPath("$.available").value(false))
          .andExpect(jsonPath("$.status").value("LOOKUP_UNAVAILABLE"))
          .andExpect(jsonPath("$.source").value("OFFICIAL"))
          .andExpect(jsonPath("$.reason").value(containsString("직접 입력")))
          .andExpect(jsonPath("$.items").isEmpty());
    }
  }

  @Test
  void 주소_자료와_건물_조회가_모두_꺼져_있어도_직접_적은_주소와_면적으로_등록한다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    mockMvc
        .perform(jsonPostAs("/api/addresses/search", "{\"query\":\"가상로 912\"}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(false))
        .andExpect(jsonPath("$.incomplete").value(false))
        .andExpect(jsonPath("$.items").isEmpty());
    mockMvc
        .perform(
            jsonPostAs(
                "/api/properties",
                "{\"name\":\"직접 입력\",\"categoryId\":"
                    + categoryIdOf("OFFICETEL")
                    + ",\"address\":\"가상시 가상로 912\",\"addressDetail\":\"101동 1호\","
                    + "\"exclusiveAreaSqm\":42.35}",
                owner))
        .andExpect(status().isCreated());
  }

  @Test
  void 꺼져_있어도_형식이_틀린_요청은_400이다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    assertError(
        mockMvc.perform(jsonPostAs("/api/addresses/buildings/search", "{\"query\":\" \"}", owner)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(
            jsonPostAs("/api/addresses/buildings/register", "{\"buildingKey\":\"123\"}", owner)),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 로그인이_없으면_401이고_소속이_없는_회원은_403이다() throws Exception {
    Cookie plain = kakaoSessionFor(saveEmailUser("nobuilding@example.com", "010-1212-3434"));
    for (var entry : bodies().entrySet()) {
      assertError(
          mockMvc.perform(jsonPostAs(entry.getKey(), entry.getValue(), null)),
          ErrorCode.UNAUTHENTICATED);
      assertError(
          mockMvc.perform(jsonPostAs(entry.getKey(), entry.getValue(), plain)),
          ErrorCode.FORBIDDEN);
    }
  }
}
