package com.sairo.be.domain.customer.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CappedListIntegrationTest extends CustomerIntegrationTestBase {

  private static final int CAP = 10_000;

  private long seedCustomers(long office, long manager, int rows) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT ?, '경계 고객 ' || g, ?, 'test', 'test',"
            + " current_date + 30 FROM generate_series(1, ?) g",
        office,
        manager,
        rows);
    return rows;
  }

  private void seedProperties(long office, long manager, int rows) {
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage)
        SELECT ?, ?, '경계 매물 ' || n, '서울시', 'VACANT', ?, 'ACTIVE'
        FROM generate_series(1, ?) n
        """,
        office,
        categoryIdOf("APARTMENT"),
        manager,
        rows);
  }

  private JsonNode customerPage(Cookie cookie, String keyword, int page, int size)
      throws Exception {
    var request = get("/api/customers").cookie(cookie).param("page", "" + page);
    request = request.param("size", "" + size);
    if (keyword != null) {
      request = request.param("keyword", keyword);
    }
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private JsonNode propertyPage(Cookie cookie, String keyword, int page, int size)
      throws Exception {
    var request = get("/api/properties").cookie(cookie).param("page", "" + page);
    request = request.param("size", "" + size);
    if (keyword != null) {
      request = request.param("keyword", keyword);
    }
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private void assertBoundary(JsonNode first, JsonNode last, int rows, int size, int lastPage) {
    boolean capped = rows > CAP;
    assertThat(first.get("capped").asBoolean()).isEqualTo(capped);
    assertThat(first.get("cappedAt").asInt()).isEqualTo(CAP);
    assertThat(first.get("totalElements").isIntegralNumber()).isTrue();
    assertThat(first.get("totalElements").asLong()).isEqualTo(Math.min(rows, CAP + 1L));
    assertThat(first.get("hasNext").asBoolean()).isTrue();
    assertThat(first.get("items").size()).isEqualTo(size);
    int tail = rows - lastPage * size;
    assertThat(last.get("items").size()).isEqualTo(tail);
    assertThat(last.get("hasNext").asBoolean()).isFalse();
    assertThat(last.get("totalElements").asLong()).isEqualTo(rows);
    assertThat(last.get("capped").asBoolean()).isEqualTo(capped);
  }

  @Test
  void 고객_목록은_9999_10000_10001건_경계에서_총건수와_다음_쪽을_정한다() throws Exception {
    for (int rows : new int[] {CAP - 1, CAP, CAP + 1}) {
      var owner = newStaff(OfficeMembershipRole.OWNER);
      Cookie cookie = cookieOf(owner);
      seedCustomers(owner.office().getId(), owner.membership().getId(), rows);
      int lastPage = (rows - 1) / 100;
      for (String keyword : new String[] {"경계", null}) {
        assertBoundary(
            customerPage(cookie, keyword, 0, 100),
            customerPage(cookie, keyword, lastPage, 100),
            rows,
            100,
            lastPage);
        JsonNode beyond = customerPage(cookie, keyword, lastPage + 1, 100);
        assertThat(beyond.get("items").size()).isZero();
        assertThat(beyond.get("hasNext").asBoolean()).isFalse();
        assertThat(beyond.get("totalElements").isIntegralNumber()).isTrue();
      }
    }
  }

  @Test
  void 고객_목록은_10000건_이후_쪽도_중복과_누락_없이_끝까지_이어진다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    int rows = CAP + 237;
    seedCustomers(owner.office().getId(), owner.membership().getId(), rows);
    Set<Long> seen = new HashSet<>();
    long previousTotal = 0;
    for (int page = 0; ; page++) {
      JsonNode body = customerPage(cookie, "경계", page, 100);
      long total = body.get("totalElements").asLong();
      assertThat(total).as("앞으로 이동하면 총건수가 줄지 않는다").isGreaterThanOrEqualTo(previousTotal);
      previousTotal = total;
      for (JsonNode item : body.get("items")) {
        assertThat(seen.add(item.get("customerId").asLong())).isTrue();
      }
      if (!body.get("hasNext").asBoolean()) {
        assertThat(total).isEqualTo(rows);
        break;
      }
      assertThat(total).isGreaterThan(page * 100L + body.get("items").size());
    }
    assertThat(seen).hasSize(rows);
  }

  @Test
  void 고객_건수는_상한에서_멈추고_상한_이하이면_정확하다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seedCustomers(other.office().getId(), other.membership().getId(), 3);
    seedCustomers(owner.office().getId(), owner.membership().getId(), CAP + 1);
    var count =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/customers/count", "{\"criteria\":{\"keyword\":\"경계\"}}", cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(count.get("totalElements").asLong()).isEqualTo(CAP);
    assertThat(count.get("capped").asBoolean()).isTrue();
    assertThat(count.get("cappedAt").asInt()).isEqualTo(CAP);
    var foreign =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/customers/count",
                        "{\"criteria\":{\"keyword\":\"경계\"}}",
                        cookieOf(other)))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(foreign.get("totalElements").asLong()).isEqualTo(3);
    assertThat(foreign.get("capped").asBoolean()).isFalse();
  }

  @Test
  void 고객_목록의_상한은_다른_사무소의_행을_세지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    seedCustomers(other.office().getId(), other.membership().getId(), CAP + 5);
    seedCustomers(owner.office().getId(), owner.membership().getId(), 7);
    JsonNode body = customerPage(cookieOf(owner), "경계", 0, 25);
    assertThat(body.get("totalElements").asLong()).isEqualTo(7);
    assertThat(body.get("capped").asBoolean()).isFalse();
    assertThat(body.get("hasNext").asBoolean()).isFalse();
    assertThat(body.get("items").size()).isEqualTo(7);
  }

  @Test
  void 매물_목록은_9999_10000_10001건_경계에서_총건수와_다음_쪽을_정한다() throws Exception {
    for (int rows : new int[] {CAP - 1, CAP, CAP + 1}) {
      var owner = newStaff(OfficeMembershipRole.OWNER);
      Cookie cookie = cookieOf(owner);
      seedProperties(owner.office().getId(), owner.membership().getId(), rows);
      int lastPage = (rows - 1) / 100;
      assertBoundary(
          propertyPage(cookie, "경계", 0, 100),
          propertyPage(cookie, "경계", lastPage, 100),
          rows,
          100,
          lastPage);
      JsonNode unfiltered = propertyPage(cookie, null, lastPage, 100);
      assertThat(unfiltered.get("totalElements").asLong()).isEqualTo(rows);
      assertThat(unfiltered.get("capped").asBoolean()).isFalse();
    }
  }

  @Test
  void 매물_건수는_상한에서_멈추고_조건_없는_건수는_정확하다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seedProperties(owner.office().getId(), owner.membership().getId(), CAP + 1);
    var count =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/properties/count", "{\"criteria\":{\"keyword\":\"경계\"}}", cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(count.get("totalElements").asLong()).isEqualTo(CAP);
    assertThat(count.get("capped").asBoolean()).isTrue();
    assertThat(count.get("cappedAt").asInt()).isEqualTo(CAP);
    var all =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/properties/count", "{\"criteria\":{}}", cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(all.get("totalElements").asLong()).isEqualTo(CAP + 1L);
    assertThat(all.get("capped").asBoolean()).isFalse();
  }
}
