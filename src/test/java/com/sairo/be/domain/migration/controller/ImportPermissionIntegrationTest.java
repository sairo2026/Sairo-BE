package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ImportPermissionIntegrationTest extends ImportIntegrationTestBase {
  private static final String PERMISSIONS = "/api/import-permissions/";
  private static final String BATCHES = "/api/import-batches";

  private void change(Cookie owner, long membership, boolean allowed) throws Exception {
    mockMvc
        .perform(jsonPutAs(PERMISSIONS + membership, "{\"allowed\":" + allowed + "}", owner, null))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.allowed").value(allowed));
  }

  @Test
  void 승인받은_직원만_본인_배치를_실행하고_회수시_재시도와_결과파일이_막힌다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var employee = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(employee);
    long id = employee.membership().getId();
    long other = readyCustomerBatch(boss, "foreign,합성고객,01011112222,,");
    mockMvc
        .perform(authedGet(PERMISSIONS + "me", member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.allowed").value(false));
    assertError(mockMvc.perform(authedGet(BATCHES, member)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(jsonPutAs(PERMISSIONS + id, "{\"allowed\":true}", member, null)),
        ErrorCode.FORBIDDEN);
    change(boss, id, true);
    change(boss, id, true);
    assertError(
        mockMvc.perform(authedGet(BATCHES + "/" + other, member)), ErrorCode.RESOURCE_NOT_FOUND);
    String[] rows =
        IntStream.rangeClosed(1, 30)
            .mapToObj(i -> "C" + i + ",합성고객" + i + ",0104444" + (1000 + i) + ",,앞자리보존")
            .toArray(String[]::new);
    long batch = readyCustomerBatch(member, rows);
    mockMvc
        .perform(authedGet(BATCHES + "?page=0&size=25", member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].batchId").value(batch));
    executeBatch(member, batch);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT phone FROM customer WHERE office_id = ?",
                String.class,
                owner.office().getId()))
        .containsExactlyInAnyOrderElementsOf(
            IntStream.rangeClosed(1, 30).mapToObj(i -> "010-4444-" + (1000 + i)).toList());
    change(boss, id, false);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_permission_event WHERE membership_id = ?",
                Integer.class,
                id))
        .isEqualTo(2);
    String url = BATCHES + "/" + batch;
    assertError(mockMvc.perform(authedGet(url, member)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet(url + "/failed-rows.csv", member)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(jsonPostAs(url + "/retry-failed", "", member)), ErrorCode.FORBIDDEN);
    mockMvc.perform(authedGet(url, boss)).andExpect(status().isOk());
  }

  @Test
  void 다른_사무소의_권한을_설정하지_못하고_소속_버전이_바뀌면_과거_허용이_무효다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var employee = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie boss = cookieOf(owner);
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    Cookie member = cookieOf(employee);
    long id = employee.membership().getId();
    assertError(
        mockMvc.perform(jsonPutAs(PERMISSIONS + id, "{\"allowed\":true}", other, null)),
        ErrorCode.RESOURCE_NOT_FOUND);
    change(boss, id, true);
    mockMvc
        .perform(authedGet(PERMISSIONS + "me", member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.allowed").value(true));
    jdbcTemplate.update("UPDATE office_membership SET version = version + 1 WHERE id = ?", id);
    assertError(mockMvc.perform(authedGet(BATCHES, member)), ErrorCode.FORBIDDEN);
  }
}
