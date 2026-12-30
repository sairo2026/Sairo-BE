package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Candidate;
import com.sairo.be.domain.property.dto.response.BuildingLookup.Candidates;
import com.sairo.be.domain.property.service.BuildingAddressSearchClient;
import com.sairo.be.domain.property.service.BuildingRegisterClient;
import com.sairo.be.domain.property.service.BuildingRegisterClient.AreaRow;
import com.sairo.be.domain.property.service.BuildingRegisterClient.Page;
import com.sairo.be.domain.property.service.BuildingRegisterClient.TitleRow;
import com.sairo.be.domain.property.service.BuildingUpstream;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.math.BigDecimal;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.property.building-lookup.enabled=true",
      "sairo.property.building-lookup.building-hub-api-key=hubKeyFixture0123456789",
      "sairo.property.building-lookup.juso-search-api-key=searchKeyFixture0123456"
    })
class BuildingLookupIntegrationTest extends PropertyIntegrationTestBase {

  private static final String KEY = "4183031021" + "1" + "0066" + "0000" + "007779";
  private static final String SEARCH = "/api/addresses/buildings/search";
  private static final String REGISTER = "/api/addresses/buildings/register";
  private static final String UNITS = "/api/addresses/buildings/units";
  private static final String UNIT_AREA = "/api/addresses/buildings/unit-area";

  @MockitoBean private BuildingAddressSearchClient searchClient;
  @MockitoBean private BuildingRegisterClient registerClient;

  @BeforeEach
  void stubOfficialData() {
    when(searchClient.search(any(), eq(0), any()))
        .thenReturn(
            BuildingUpstream.ok(
                Candidates.ok(
                    List.of(new Candidate(KEY, "경기도 가상군 가상로 912", "경기도 가상군 가상면 66", "가상빌딩")),
                    0,
                    false)));
    when(registerClient.titles(any(), any()))
        .thenReturn(
            BuildingUpstream.ok(
                new Page<>(
                    List.of(
                        new TitleRow(
                            "fixture-title-0001",
                            "가상아파트",
                            "101동",
                            "집합",
                            "0",
                            "주건축물",
                            "공동주택",
                            "아파트",
                            "20090320",
                            "경기도 가상군 가상로 912",
                            "경기도 가상군 가상면 66",
                            BigDecimal.ZERO,
                            new BigDecimal("12345.67"),
                            "20261105")),
                    true)));
    var rows =
        List.of(
            new AreaRow(
                "ledger-1",
                "가상아파트",
                "101동",
                "1001호",
                "10층",
                "1",
                "전유",
                "0",
                "주건축물",
                "공동주택",
                null,
                new BigDecimal("84.97"),
                "20261105"),
            new AreaRow(
                "ledger-1",
                "가상아파트",
                "101동",
                "1002호",
                "10층",
                "1",
                "전유",
                "0",
                "주건축물",
                "공동주택",
                null,
                new BigDecimal("59.99"),
                "20261105"),
            new AreaRow(
                "ledger-1",
                "가상아파트",
                "101동",
                "1001호",
                "10층",
                "2",
                "공용",
                "0",
                "주건축물",
                "공동주택",
                "계단",
                new BigDecimal("12"),
                "20261105"));
    when(registerClient.areas(any(), any(), any(), any()))
        .thenReturn(BuildingUpstream.ok(new Page<>(rows, true)));
  }

  @Test
  void 후보_건물_호_면적을_차례로_조회하고_모든_응답에_공식_출처를_표시한다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));

    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 912\"}", owner))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", containsString("no-store")))
        .andExpect(jsonPath("$.available").value(true))
        .andExpect(jsonPath("$.status").value("OK"))
        .andExpect(jsonPath("$.source").value("OFFICIAL"))
        .andExpect(jsonPath("$.items[0].buildingKey").value(KEY))
        .andExpect(jsonPath("$.items[0].roadAddress").value("경기도 가상군 가상로 912"));

    mockMvc
        .perform(jsonPostAs(REGISTER, "{\"buildingKey\":\"" + KEY + "\"}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.source").value("OFFICIAL"))
        .andExpect(jsonPath("$.complete").value(true))
        .andExpect(jsonPath("$.items[0].dongName").value("101동"))
        .andExpect(jsonPath("$.items[0].sourceDate").value("2026-11-05"))
        .andExpect(jsonPath("$.items[0].landArea.sqm").doesNotExist())
        .andExpect(jsonPath("$.items[0].landArea.reasonCode").value("NOT_RECORDED"))
        .andExpect(jsonPath("$.items[0].grossFloorArea.sqm").value(12345.67))
        .andExpect(jsonPath("$.items[0].grossFloorArea.pyeong").value(3734.57));

    mockMvc
        .perform(
            jsonPostAs(UNITS, "{\"buildingKey\":\"" + KEY + "\",\"dongName\":\"101동\"}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.source").value("OFFICIAL"))
        .andExpect(jsonPath("$.dongNames[0]").value("101동"))
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].unitName").value("1001호"));

    String body =
        mockMvc
            .perform(
                jsonPostAs(
                    UNIT_AREA,
                    "{\"buildingKey\":\""
                        + KEY
                        + "\",\"dongName\":\"101동\",\"unitName\":\"1001호\"}",
                    owner))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.source").value("OFFICIAL"))
            .andExpect(jsonPath("$.items.length()").value(1))
            .andExpect(jsonPath("$.items[0].exclusiveArea.sqm").value(84.97))
            .andExpect(jsonPath("$.items[0].exclusiveArea.pyeong").value(25.70))
            .andExpect(jsonPath("$.items[0].supplyArea.sqm").doesNotExist())
            .andExpect(jsonPath("$.items[0].supplyArea.reasonCode").value("NOT_PROVIDED"))
            .andExpect(jsonPath("$.items[0].rows.length()").value(2))
            .andExpect(jsonPath("$.items[0].sourceDate").value("2026-11-05"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(body).doesNotContain("소유");
  }

  @Test
  void 같은_조회는_공용_캐시에서_답해_외부를_다시_부르지_않는다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String cacheKey = "4183031021" + "1" + "0067" + "0000" + "007780";
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));

    when(searchClient.search(eq("가상로 913"), eq(0), any()))
        .thenAnswer(
            invocation -> {
              BooleanSupplier permit = invocation.getArgument(2);
              assertThat(permit.getAsBoolean()).isTrue();
              return BuildingUpstream.ok(
                  Candidates.ok(
                      List.of(new Candidate(cacheKey, "가상로 913", "가상면 67", "가상빌딩")), 0, false));
            });

    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 913\"}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("OK"));
    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"  가상로   913 \"}", other))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("OK"));
    mockMvc
        .perform(jsonPostAs(REGISTER, "{\"buildingKey\":\"" + cacheKey + "\"}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("OK"));
    mockMvc
        .perform(jsonPostAs(REGISTER, "{\"buildingKey\":\"" + cacheKey + "\"}", other))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("OK"));

    verify(searchClient, times(1)).search(eq("가상로 913"), eq(0), any());
    verify(registerClient, times(1)).titles(any(), any());
    assertThat(redisTemplate.keys("sairo:building-lookup:*")).isNotEmpty();
    for (String key : redisTemplate.keys("sairo:building-lookup:*")) {
      assertThat(key).contains(":daily:").doesNotContain("가상").doesNotContain("913");
    }
  }

  @Test
  void 외부_조회가_안_되면_200_조회불가이고_없음은_200_없음이며_5xx로_새지_않는다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    when(searchClient.search(any(), eq(0), any()))
        .thenReturn(BuildingUpstream.unavailable())
        .thenReturn(BuildingUpstream.limited())
        .thenReturn(BuildingUpstream.empty());

    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 1\"}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(false))
        .andExpect(jsonPath("$.status").value("LOOKUP_UNAVAILABLE"))
        .andExpect(jsonPath("$.source").value("OFFICIAL"));
    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 1\"}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RATE_LIMITED"));
    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 1\"}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(true))
        .andExpect(jsonPath("$.status").value("NOT_FOUND"))
        .andExpect(jsonPath("$.items").isEmpty());
    verify(searchClient, times(3)).search(any(), eq(0), any());
  }

  @Test
  void 페이지_생략은_첫_페이지이고_후속_요청은_해당_페이지를_조회한다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    when(searchClient.search(any(), eq(1), any()))
        .thenReturn(
            BuildingUpstream.ok(
                Candidates.ok(List.of(new Candidate(KEY, "가상면 66", "가상면 66", "가상빌딩")), 1, true)));
    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 915\"}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.page").value(0))
        .andExpect(jsonPath("$.hasNext").value(false));
    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 915\",\"page\":1}", owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.page").value(1))
        .andExpect(jsonPath("$.hasNext").value(true));
    verify(searchClient).search(eq("가상로 915"), eq(1), any());
  }

  @Test
  void 형식이_틀린_검색어와_건물_식별값은_외부를_부르지_않고_400이다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));

    for (int page : List.of(-1, 100_000_000)) {
      assertError(
          mockMvc.perform(
              jsonPostAs(SEARCH, "{\"query\":\"가상로 912\",\"page\":" + page + "}", owner)),
          ErrorCode.INVALID_REQUEST);
    }
    assertError(
        mockMvc.perform(jsonPostAs(SEARCH, "{\"query\":\"1234\"}", owner)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(jsonPostAs(SEARCH, "{\"query\":\"가;나\"}", owner)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(jsonPostAs(REGISTER, "{\"buildingKey\":\"abc\"}", owner)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                REGISTER,
                "{\"buildingKey\":\"" + "4183031021" + "2" + "0066" + "0000" + "007779" + "\"}",
                owner)),
        ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(jsonPostAs(UNIT_AREA, "{\"buildingKey\":\"" + KEY + "\"}", owner)),
        ErrorCode.INVALID_REQUEST);
    verify(searchClient, times(0)).search(any(), org.mockito.ArgumentMatchers.anyInt(), any());
    verify(registerClient, times(0)).titles(any(), any());
  }

  @Test
  void 공개_출시_상태는_건물_조회_준비_여부만_추가한다() throws Exception {
    mockMvc
        .perform(get("/api/public/launch-availability"))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().string("Cross-Origin-Resource-Policy", "same-site"))
        .andExpect(jsonPath("$.memberSignup").isBoolean())
        .andExpect(jsonPath("$.officeAdmission").isBoolean())
        .andExpect(jsonPath("$.customerIntake").isBoolean())
        .andExpect(jsonPath("$.customerEmailVerification").isBoolean())
        .andExpect(jsonPath("$.buildingLookupAvailable").value(true))
        .andExpect(jsonPath("$.workSharingAvailable").value(true))
        .andExpect(jsonPath("$.*", hasSize(6)));
  }

  @Test
  void 소속공인중개사도_조회할_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));

    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 912\"}", agent))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("OK"));
  }

  @Test
  void 회원은_분당_30회를_넘으면_429이고_같은_사무소의_다른_회원은_영향이_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie first = cookieOf(owner);
    Cookie second = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    for (int i = 0; i < 30; i++) {
      mockMvc
          .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 912\"}", first))
          .andExpect(status().isOk());
    }

    assertError(
        mockMvc.perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 912\"}", first)),
        ErrorCode.RATE_LIMITED);
    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 912\"}", second))
        .andExpect(status().isOk());
  }

  @Test
  void 사무소는_분당_120회를_넘으면_429이고_다른_사무소는_영향이_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    List<Cookie> members = new java.util.ArrayList<>();
    members.add(cookieOf(owner));
    for (int i = 0; i < 4; i++) {
      members.add(cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT)));
    }
    for (int member = 0; member < 4; member++) {
      for (int i = 0; i < 30; i++) {
        mockMvc
            .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 912\"}", members.get(member)))
            .andExpect(status().isOk());
      }
    }

    assertError(
        mockMvc.perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 912\"}", members.get(4))),
        ErrorCode.RATE_LIMITED);
    Cookie otherOffice = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    mockMvc
        .perform(jsonPostAs(SEARCH, "{\"query\":\"가상로 912\"}", otherOffice))
        .andExpect(status().isOk());
  }
}
