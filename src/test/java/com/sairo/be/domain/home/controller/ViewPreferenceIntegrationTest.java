package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ViewPreferenceIntegrationTest extends CustomerIntegrationTestBase {

  private static final String BASE = "/api/view-preferences";
  private static final String URL = BASE + "/customers.table";
  private static final String FIRST = "{\"value\":{\"columns\":[\"name\",\"phone\"]}}";
  private static final String SECOND = "{\"value\":{\"columns\":[\"phone\"]}}";

  @Test
  void 두_기기에서_먼저_저장한_값을_덮어쓰지_않고_초기화한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie pc = cookieOf(owner);
    mockMvc
        .perform(authedGet(URL, pc))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(0));
    mockMvc
        .perform(jsonPutAs(URL, FIRST, pc, null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(1))
        .andExpect(jsonPath("$.value.columns[1]").value("phone"));
    Cookie phone = cookieOf(owner);
    assertError(mockMvc.perform(jsonPutAs(URL, SECOND, phone, null)), ErrorCode.VERSION_CONFLICT);
    mockMvc
        .perform(jsonPutAs(URL, SECOND, phone, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(2));
    assertError(mockMvc.perform(jsonPutAs(URL, FIRST, pc, 1)), ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.details.currentVersion").value(2));
    mockMvc
        .perform(deleteAs(URL, pc).header("If-Match", "2"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.value").doesNotExist())
        .andExpect(jsonPath("$.version").value(3));
    assertError(mockMvc.perform(jsonPutAs(URL, SECOND, phone, 2)), ErrorCode.VERSION_CONFLICT);
    mockMvc
        .perform(authedGet(BASE, pc))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].version").value(3));
  }

  @Test
  void 설정은_본인_것만_보이고_이름과_크기와_개수를_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    mockMvc.perform(jsonPutAs(URL, FIRST, cookie, null)).andExpect(status().isOk());
    mockMvc
        .perform(authedGet(URL, cookieOf(agent)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(0));
    assertError(
        mockMvc.perform(jsonPutAs(URL, SECOND, cookieOf(agent), 1)), ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        mockMvc.perform(jsonPutAs(BASE + "/Menu_1", FIRST, cookie, null)), "key", "INVALID_FORMAT");
    assertFieldError(
        mockMvc.perform(jsonPutAs(BASE + "/menu", "{\"value\":[1]}", cookie, null)),
        "value",
        "TYPE_MISMATCH");
    assertFieldError(
        mockMvc.perform(
            jsonPutAs(
                BASE + "/menu",
                "{\"value\":{\"a\":\"" + "x".repeat(17_000) + "\"}}",
                cookie,
                null)),
        "value",
        "OUT_OF_RANGE");
    jdbcTemplate.update(
        "INSERT INTO view_preference (office_id, membership_id, view_key, value, updated_at)"
            + " SELECT ?, ?, 'k' || n, '{}', now() FROM generate_series(1, 49) n",
        owner.office().getId(),
        owner.membership().getId());
    assertFieldError(
        mockMvc.perform(jsonPutAs(BASE + "/menu", FIRST, cookie, null)), "key", "OUT_OF_RANGE");
  }
}
