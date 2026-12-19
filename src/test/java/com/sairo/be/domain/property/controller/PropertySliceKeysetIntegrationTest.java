package com.sairo.be.domain.property.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class PropertySliceKeysetIntegrationTest extends CustomerIntegrationTestBase {

  private static final String[] SORTS = {
    null, "updatedAt,asc", "createdAt,desc", "createdAt,asc", "name,asc", "name,desc"
  };

  private void seed(long office, long manager) {
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage, created_at, updated_at)
        SELECT ?, ?, CASE g % 4 WHEN 0 THEN '가나 ' || g WHEN 1 THEN 'Abc ' || g
                              WHEN 2 THEN 'abc ' || g ELSE '한글 ' || g END,
               '서울시', 'VACANT', ?, 'ACTIVE',
               timestamptz '2026-01-01 00:00:00+00' + ((g / 6) * interval '1 second')
                 + ((g % 3) * interval '1 microsecond'),
               timestamptz '2026-02-01 00:00:00+00' + ((g / 9) * interval '1 second')
                 + ((g % 2) * interval '1 microsecond')
        FROM generate_series(1, 111) g
        """,
        office, categoryIdOf("APARTMENT"), manager);
  }

  private JsonNode slice(Cookie cookie, String sort, String keyword, int size, String extra)
      throws Exception {
    String criteria =
        "{\"sort\":"
            + (sort == null ? "null" : "\"" + sort + "\"")
            + (keyword == null ? "" : ",\"keyword\":\"" + keyword + "\"")
            + "}";
    String body = "{\"criteria\":" + criteria + ",\"size\":" + size + extra + "}";
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs("/api/properties/slice", body, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private static List<Long> ids(JsonNode page) {
    List<Long> ids = new ArrayList<>();
    page.get("items").forEach(item -> ids.add(item.get("propertyId").asLong()));
    return ids;
  }

  private List<Long> oracle(Cookie cookie, String sort, String keyword, int size) throws Exception {
    List<Long> all = new ArrayList<>();
    for (int page = 0; ; page++) {
      var request =
          get("/api/properties").cookie(cookie).param("page", "" + page).param("size", "" + size);
      if (sort != null) {
        request = request.param("sort", sort);
      }
      if (keyword != null) {
        request = request.param("keyword", keyword);
      }
      JsonNode current =
          AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
      all.addAll(ids(current));
      if (!current.get("hasNext").asBoolean()) {
        return all;
      }
    }
  }

  @Test
  void 매물도_정렬_다섯_종류_모두_cursor_순회가_쪽_번호_순회와_같고_중복과_누락이_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seed(owner.office().getId(), owner.membership().getId());
    for (String sort : SORTS) {
      for (String keyword : new String[] {null, "abc"}) {
        List<Long> expected = oracle(cookie, sort, keyword, 20);
        List<Long> walked = new ArrayList<>();
        JsonNode current = slice(cookie, sort, keyword, 20, "");
        walked.addAll(ids(current));
        while (current.get("hasNext").asBoolean()) {
          current =
              slice(
                  cookie,
                  sort,
                  keyword,
                  20,
                  ",\"cursor\":\"" + current.get("nextCursor").asString() + "\"");
          walked.addAll(ids(current));
        }
        assertThat(walked).as("정렬 %s 키워드 %s", sort, keyword).containsExactlyElementsOf(expected);
        assertThat(walked).doesNotHaveDuplicates();
      }
    }
  }

  @Test
  void 매물_끝으로_이동과_이전_쪽_이동이_정렬_순서를_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seed(owner.office().getId(), owner.membership().getId());
    for (String sort : SORTS) {
      List<Long> expected = oracle(cookie, sort, null, 20);
      JsonNode last = slice(cookie, sort, null, 20, ",\"edge\":\"LAST\"");
      assertThat(ids(last))
          .as("정렬 %s", sort)
          .containsExactlyElementsOf(expected.subList(expected.size() - 20, expected.size()));
      assertThat(last.get("hasNext").asBoolean()).isFalse();
      assertThat(last.get("hasPrevious").asBoolean()).isTrue();
      JsonNode before =
          slice(
              cookie, sort, null, 20, ",\"cursor\":\"" + last.get("prevCursor").asString() + "\"");
      assertThat(ids(before))
          .containsExactlyElementsOf(expected.subList(expected.size() - 40, expected.size() - 20));
      JsonNode first = slice(cookie, sort, null, 20, "");
      assertThat(first.get("hasPrevious").asBoolean()).isFalse();
      assertThat(first.get("prevCursor").isNull()).isTrue();
    }
  }

  @Test
  void 매물_변조한_cursor는_다른_사무소_행을_돌려주지_않고_잘못된_cursor는_400이다() throws Exception {
    var first = newStaff(OfficeMembershipRole.OWNER);
    var second = newStaff(OfficeMembershipRole.OWNER);
    seed(first.office().getId(), first.membership().getId());
    seed(second.office().getId(), second.membership().getId());
    Cookie cookie = cookieOf(first);
    String cursor = slice(cookie, null, null, 20, "").get("nextCursor").asString();
    long other =
        jdbcTemplate.queryForObject(
            "SELECT min(id) FROM property WHERE office_id = ?",
            Long.class,
            second.office().getId());
    String[] parts = cursor.split("\\.");
    parts[5] = Long.toString(other);
    JsonNode tampered =
        slice(cookie, null, null, 20, ",\"cursor\":\"" + String.join(".", parts) + "\"");
    for (Long id : ids(tampered)) {
      Long office =
          jdbcTemplate.queryForObject(
              "SELECT office_id FROM property WHERE id = ?", Long.class, id);
      assertThat(office).isEqualTo(first.office().getId());
    }
    mockMvc
        .perform(jsonPostAs("/api/properties/slice", "{\"criteria\":{},\"cursor\":\"x\"}", cookie))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            jsonPostAs(
                "/api/properties/slice",
                "{\"criteria\":{},\"cursor\":\"" + cursor + "\",\"edge\":\"LAST\"}",
                cookie))
        .andExpect(status().isBadRequest());
  }
}
