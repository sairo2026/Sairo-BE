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
import java.util.List;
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
  void 직원은_처음부터_본인_배치를_실행하고_회수시_재시도와_결과파일이_막힌다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var employee = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(employee);
    long id = employee.membership().getId();
    long other = readyCustomerBatch(boss, "foreign,합성고객,01011112222,,");
    mockMvc
        .perform(authedGet(PERMISSIONS + "me", member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.allowed").value(true));
    mockMvc
        .perform(authedGet(BATCHES, member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));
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
        .isEqualTo(1);
    String url = BATCHES + "/" + batch;
    assertError(mockMvc.perform(authedGet(url, member)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(authedGet(url + "/failed-rows.csv", member)), ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(jsonPostAs(url + "/retry-failed", "", member)), ErrorCode.FORBIDDEN);
    mockMvc.perform(authedGet(url, boss)).andExpect(status().isOk());
  }

  @Test
  void 중개보조원은_허용받아야_하고_소속_버전이_바뀌어도_대표가_끈_권한은_꺼져_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var employee = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie boss = cookieOf(owner);
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    Cookie member = cookieOf(employee);
    long id = employee.membership().getId();
    assertError(
        mockMvc.perform(jsonPutAs(PERMISSIONS + id, "{\"allowed\":true}", other, null)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(authedGet(BATCHES, member)), ErrorCode.FORBIDDEN);
    change(boss, id, true);
    mockMvc.perform(authedGet(BATCHES, member)).andExpect(status().isOk());
    jdbcTemplate.update("UPDATE office_membership SET version = version + 1 WHERE id = ?", id);
    assertError(mockMvc.perform(authedGet(BATCHES, member)), ErrorCode.FORBIDDEN);

    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    long agentId = agent.membership().getId();
    change(boss, agentId, false);
    jdbcTemplate.update("UPDATE office_membership SET version = version + 1 WHERE id = ?", agentId);
    assertError(mockMvc.perform(authedGet(BATCHES, agentCookie)), ErrorCode.FORBIDDEN);
    change(boss, agentId, true);
    jdbcTemplate.update("UPDATE office_membership SET version = version + 1 WHERE id = ?", agentId);
    mockMvc.perform(authedGet(BATCHES, agentCookie)).andExpect(status().isOk());
  }

  @Test
  void 이미_기본_차단되거나_허용이_만료된_보조원의_명시_회수는_역할이_바뀌어도_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    for (boolean expired : List.of(false, true)) {
      var employee = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
      long id = employee.membership().getId();
      if (expired) {
        change(boss, id, true);
        jdbcTemplate.update("UPDATE office_membership SET version=version+1 WHERE id=?", id);
      }
      mockMvc
          .perform(authedGet(PERMISSIONS + id, boss))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.allowed").value(false));
      change(boss, id, false);
      change(boss, id, false);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM import_permission_event WHERE membership_id=? AND NOT"
                      + " allowed",
                  Integer.class,
                  id))
          .isOne();
      jdbcTemplate.update(
          "UPDATE office_membership SET role='AGENT',version=version+1 WHERE id=?", id);
      mockMvc
          .perform(authedGet(PERMISSIONS + id, boss))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.allowed").value(false));
      change(boss, id, true);
      mockMvc
          .perform(authedGet(PERMISSIONS + id, boss))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.allowed").value(true));
    }
  }

  @Test
  void 유료_이전_지원으로_처리된_직원의_가져오기는_그_직원이_취소할_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    long batch = readyCustomerBatch(agentCookie, "C-1,합성고객,,,");
    executeBatch(agentCookie, batch);
    insertSupportRequest(owner.office().getId(), batch, "REQUESTED");
    assertError(
        mockMvc.perform(jsonPostAs(BATCHES + "/" + batch + "/cancel", "", agentCookie)),
        ErrorCode.IMPORT_MANAGED_BY_SUPPORT);
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 직원이_가져온_매물은_그_직원이_담당하고_중개보조원이_가져온_매물은_대표가_담당한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie agentCookie = cookieOf(agent);
    Cookie deputyCookie = cookieOf(deputy);
    change(cookieOf(owner), deputy.membership().getId(), true);
    executeBatch(agentCookie, readyPropertyBatch(agentCookie, "A-1,직원매물,시험로 1,,,,,"));
    executeBatch(deputyCookie, readyPropertyBatch(deputyCookie, "D-1,보조원매물,시험로 2,,,,,"));
    assertThat(
            jdbcTemplate.queryForList(
                """
                SELECT name || ':' || managing_membership_id || ':' || registration_stage
                  FROM property WHERE office_id = ?
                """,
                String.class,
                owner.office().getId()))
        .containsExactlyInAnyOrder(
            "직원매물:" + agent.membership().getId() + ":ACTIVE",
            "보조원매물:" + owner.membership().getId() + ":ACTIVE");
  }
}
