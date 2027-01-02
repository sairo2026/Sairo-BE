package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.migration.new-fields-enabled=false",
      "sairo.migration.property-deal-fields-enabled=true"
    })
class PropertyDealOnlyIntegrationTest extends ImportIntegrationTestBase {

  private static final String[] DEAL_FIELDS = {
    "propertyBuildingName",
    "propertyDealType",
    "propertySalePrice",
    "propertyDepositAmount",
    "propertyMonthlyRentAmount"
  };

  @Test
  void 매물_설정만_켜면_거래_조건과_건물명은_칸에_저장하고_담당자_이름은_메모에_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    jdbcTemplate.update(
        "UPDATE app_user SET name = '합성직원' WHERE id = ?", agent.principal().userId());
    Cookie cookie = cookieOf(owner);
    long batch =
        uploadBatch(
            cookie,
            "매물.csv",
            csvWith(
                "매물명,주소,거래유형,매매가(만원),보증금(만원),월세(만원),건물명,담당자", "가,서울 합성로 1,월세,,1000,50,합성빌딩,합성직원"),
            "PROPERTY");
    mockMvc
        .perform(authedGet("/api/import-batches/" + batch + "/mapping-suggestion", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.availableTargetFields[*].field", hasItems(DEAL_FIELDS)))
        .andExpect(jsonPath("$.suggestedMappings[*].targetField", hasItems(DEAL_FIELDS)))
        .andExpect(
            jsonPath("$.availableTargetFields[*].field", not(hasItem("propertyManagerName"))))
        .andExpect(
            jsonPath("$.suggestedMappings[*].targetField", not(hasItem("propertyManagerName"))));
    String mapping =
        "{\"sourceSystem\":\"양셀\",\"mappings\":["
            + "{\"sourceColumn\":\"매물명\",\"targetField\":\"propertyName\"},"
            + "{\"sourceColumn\":\"주소\",\"targetField\":\"propertyAddress\"},"
            + "{\"sourceColumn\":\"거래유형\",\"targetField\":\"propertyDealType\"},"
            + "{\"sourceColumn\":\"보증금(만원)\",\"targetField\":\"propertyDepositAmount\"},"
            + "{\"sourceColumn\":\"월세(만원)\",\"targetField\":\"propertyMonthlyRentAmount\"},"
            + "{\"sourceColumn\":\"건물명\",\"targetField\":\"propertyBuildingName\"}%s]}";
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/import-batches/" + batch + "/mapping",
                mapping.formatted(
                    ",{\"sourceColumn\":\"담당자\",\"targetField\":\"propertyManagerName\"}"),
                cookie,
                batchVersion(batch))),
        ErrorCode.INVALID_REQUEST);
    confirmMapping(cookie, batch, mapping.formatted(""));
    executeBatch(cookie, batch);

    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT p.building_name, p.memo, p.managing_membership_id, o.deal_type,"
                    + " o.deposit_amount, o.monthly_rent_amount FROM property p"
                    + " JOIN property_offer o ON o.property_id = p.id"))
        .containsEntry("building_name", "합성빌딩")
        .containsEntry("managing_membership_id", owner.membership().getId())
        .containsEntry("memo", "[이전 자료 원본 열]\n담당자: 합성직원")
        .containsEntry("deal_type", "MONTHLY")
        .containsEntry("deposit_amount", 10_000_000L)
        .containsEntry("monthly_rent_amount", 500_000L);
  }

  @Test
  void 매물_설정만_켜면_고객의_희망_조건과_계약은_열리지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = uploadBatch(cookie, "고객.csv", csvWith("고객명,고객구분", "합성고객,매수"), "CUSTOMER");
    mockMvc
        .perform(authedGet("/api/import-batches/" + batch + "/mapping-suggestion", cookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.availableTargetFields[?(@.field =~ /customer(Role|Demand.*)/)]").isEmpty());
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(jsonPath("$.targetTypes", contains("CUSTOMER", "PROPERTY")));
    assertError(
        mockMvc.perform(uploadRequest(cookie, "계약.csv", csvWith("계약번호,임차인", "1,김임차"), "CONTRACT")),
        ErrorCode.INVALID_REQUEST);
  }
}
