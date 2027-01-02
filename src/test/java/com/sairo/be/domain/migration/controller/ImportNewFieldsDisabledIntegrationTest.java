package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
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
@TestPropertySource(properties = "sairo.migration.new-fields-enabled=false")
class ImportNewFieldsDisabledIntegrationTest extends ImportIntegrationTestBase {

  private static final String BASE =
      "{\"sourceColumn\":\"매물명\",\"targetField\":\"propertyName\"},"
          + "{\"sourceColumn\":\"주소\",\"targetField\":\"propertyAddress\"}";

  @Test
  void 스위치가_꺼져_있으면_옛_서버가_모르는_항목은_제안도_연결도_하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch =
        uploadBatch(
            cookie,
            "매물.csv",
            csvWith(
                "매물명,주소,거래유형,매매가(만원),보증금(만원),월세(만원),건물명칭,담당자", "가,서울 합성로 1,매매,50000,,,합성빌딩,합성대표"),
            "PROPERTY");
    String url = "/api/import-batches/" + batch;

    String suggestion =
        mockMvc
            .perform(authedGet(url + "/mapping-suggestion", cookie))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    assertThat(suggestion)
        .contains("propertyName", "propertyAddress")
        .doesNotContain(
            "propertyBuildingName",
            "propertyDealType",
            "propertySalePrice",
            "propertyDepositAmount",
            "propertyMonthlyRentAmount",
            "propertyManagerName");
    for (String field : new String[] {"propertyDealType", "propertyManagerName"}) {
      assertError(
          mockMvc.perform(
              jsonPutAs(
                  url + "/mapping",
                  "{\"sourceSystem\":\"양셀\",\"mappings\":["
                      + BASE
                      + ",{\"sourceColumn\":\"담당자\",\"targetField\":\""
                      + field
                      + "\"}]}",
                  cookie,
                  batchVersion(batch))),
          ErrorCode.INVALID_REQUEST);
    }
    confirmMapping(cookie, batch, "{\"sourceSystem\":\"양셀\",\"mappings\":[" + BASE + "]}");
    executeBatch(cookie, batch);
    assertThat(jdbcTemplate.queryForObject("SELECT memo FROM property", String.class))
        .contains("거래유형: 매매", "담당자: 합성대표");
  }

  @Test
  void 스위치가_꺼져_있으면_고객의_구분과_희망_조건도_메모에만_남는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = uploadBatch(cookie, "고객.csv", csvWith("고객명,고객구분,희망지역", "합성고객,매수,역삼동"), "CUSTOMER");
    mockMvc
        .perform(authedGet("/api/import-batches/" + batch + "/mapping-suggestion", cookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.availableTargetFields[?(@.field =~ /customer(Role|Demand.*)/)]").isEmpty());
    String mapping =
        "{\"sourceSystem\":\"양셀\",\"mappings\":["
            + "{\"sourceColumn\":\"고객명\",\"targetField\":\"customerName\"}%s]}";
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/import-batches/" + batch + "/mapping",
                mapping.formatted(",{\"sourceColumn\":\"고객구분\",\"targetField\":\"customerRole\"}"),
                cookie,
                batchVersion(batch))),
        ErrorCode.INVALID_REQUEST);
    confirmMapping(cookie, batch, mapping.formatted(""));
    executeBatch(cookie, batch);

    assertThat(count("customer_demand_condition")).isZero();
    assertThat(jdbcTemplate.queryForObject("SELECT memo FROM customer", String.class))
        .contains("고객구분: 매수", "희망지역: 역삼동");
  }

  @Test
  void 스위치가_꺼져_있으면_계약_파일은_받지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(jsonPath("$.targetTypes", contains("CUSTOMER", "PROPERTY")));
    assertError(
        mockMvc.perform(uploadRequest(cookie, "계약.csv", csvWith("계약번호,임차인", "1,김임차"), "CONTRACT")),
        ErrorCode.INVALID_REQUEST);
    assertThat(count("import_batch")).isZero();
  }
}
