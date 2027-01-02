package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;

@IntegrationTest
class CustomerDemandImportIntegrationTest extends ImportIntegrationTestBase {

  private static final String HEADER = "고객명,연락처,구분,거래,지역,예산(만원),평수";
  private static final String MAPPING =
      "{\"sourceSystem\":\"양셀\",\"mappings\":["
          + "{\"sourceColumn\":\"고객명\",\"targetField\":\"customerName\"},"
          + "{\"sourceColumn\":\"연락처\",\"targetField\":\"customerPhone\"},"
          + "{\"sourceColumn\":\"구분\",\"targetField\":\"customerRole\"},"
          + "{\"sourceColumn\":\"거래\",\"targetField\":\"customerDemandDealType\"},"
          + "{\"sourceColumn\":\"지역\",\"targetField\":\"customerDemandRegion\"},"
          + "{\"sourceColumn\":\"예산(만원)\",\"targetField\":\"customerDemandPriceMax\"},"
          + "{\"sourceColumn\":\"평수\",\"targetField\":\"customerDemandAreaMin\"}]}";

  private long imported(Cookie cookie, String... rows) throws Exception {
    long batch = uploadBatch(cookie, "고객.csv", csvWith(HEADER, rows), "CUSTOMER");
    confirmMapping(cookie, batch, MAPPING);
    executeBatch(cookie, batch);
    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    return batch;
  }

  private long customer(String name) {
    return jdbcTemplate.queryForObject("SELECT id FROM customer WHERE name = ?", Long.class, name);
  }

  private List<String> conditions() {
    return jdbcTemplate.queryForList(
        "SELECT concat_ws('|', c.name, d.deal_type, d.price_max, d.area_min,"
            + " (SELECT string_agg(r.region_name, '+' ORDER BY r.id) FROM customer_demand_region r"
            + " WHERE r.demand_condition_id = d.id)) FROM customer_demand_condition d"
            + " JOIN customer c ON c.id = d.customer_id ORDER BY d.id",
        String.class);
  }

  @Test
  void 역할과_희망_조건을_저장하고_고객_상세에_보이며_취소까지_된다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch =
        imported(
            cookie,
            "합성매수,010-1000-0001,매수,매매,역삼동/논현동,50000,20평",
            "합성매도,010-1000-0002,매도,,,,",
            "합성빈칸,010-1000-0003,,,,,");

    assertThat(conditions()).containsExactly("합성매수|SALE|500000000|66.12|역삼동+논현동");
    mockMvc
        .perform(authedGet("/api/customers/" + customer("합성매수"), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.roles[0]").value("DEMAND"));
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT saved_values->'roles'->>0 FROM import_record_link WHERE batch_id = ?"
                    + " AND saved_values IS NOT NULL ORDER BY id",
                String.class,
                batch))
        .containsExactly("BUYER", "SELLER");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT memo FROM customer WHERE name = '합성매도'", String.class))
        .contains("구분: 매도");

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batch + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.notCancelled").isEmpty());
    assertThat(conditions()).isEmpty();
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer", Long.class)).isZero();
  }

  @Test
  void 가져온_뒤_추천에서_매물을_뺀_고객과_매물은_취소하지_않고_기록을_남긴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long customers =
        imported(
            cookie, "합성하나,010-1000-0021,매수,매매,역삼동,50000,", "합성둘,010-1000-0022,매수,매매,역삼동,50000,");
    long properties = readyPropertyBatch(cookie, "P1,뺀 매물,서울 1,,,,,", "P2,그대로,서울 2,,,,,");
    executeBatch(cookie, properties);
    long property =
        jdbcTemplate.queryForObject("SELECT id FROM property WHERE name = '뺀 매물'", Long.class);
    long condition =
        jdbcTemplate.queryForObject(
            "SELECT id FROM customer_demand_condition WHERE customer_id = ?",
            Long.class,
            customer("합성하나"));
    String excluded = "/api/demand-conditions/" + condition + "/excluded-properties/" + property;
    mockMvc.perform(jsonPutAs(excluded, "{}", cookie, null)).andExpect(status().isOk());
    mockMvc.perform(deleteAs(excluded, cookie)).andExpect(status().isOk());

    for (var kept :
        List.of(
            java.util.Map.entry(customers, customer("합성하나")),
            java.util.Map.entry(properties, property))) {
      mockMvc
          .perform(jsonPostAs("/api/import-batches/" + kept.getKey() + "/cancel", "", cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.cancelledCount").value(1))
          .andExpect(jsonPath("$.notCancelled.length()").value(1))
          .andExpect(jsonPath("$.notCancelled[0].entityId").value(kept.getValue()))
          .andExpect(jsonPath("$.notCancelled[0].reason").value("FOLLOW_UP_EDIT"));
    }
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM demand_match_exclusion", Long.class))
        .isOne();
  }

  @Test
  void 가져온_뒤_조건을_더하거나_고친_고객은_취소하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch =
        imported(
            cookie, "합성하나,010-1000-0011,매수,매매,역삼동,50000,", "합성둘,010-1000-0012,매수,매매,역삼동,50000,");
    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers/" + customer("합성하나") + "/demand-conditions",
                "{\"dealType\":\"JEONSE\"}",
                cookie))
        .andExpect(status().isCreated());

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batch + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.notCancelled.length()").value(1))
        .andExpect(jsonPath("$.notCancelled[0].reason").value("FOLLOW_UP_EDIT"));
    assertThat(conditions()).containsExactly("합성하나|SALE|500000000|역삼동", "합성하나|JEONSE");
  }
}
