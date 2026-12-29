package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@IntegrationTest
class OpenTaskIntegrationTest extends CustomerIntegrationTestBase {

  private static final String URL = "/api/tasks/open";
  private static final String BODY =
      "{\"title\":\"현장 사진 찍기\",\"dueDate\":\"2027-01-10\",\"dueTime\":\"14:00\"}";

  private TestData.Staff owner;
  private TestData.Staff opener;
  private TestData.Staff taker;

  @BeforeEach
  void members() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    opener = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    taker = staffIn(owner.office(), OfficeMembershipRole.AGENT);
  }

  private long create() throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(URL, BODY, cookieOf(opener)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.state").value("OPEN"))
                .andExpect(jsonPath("$.assigneeMembershipId").value(opener.membership().getId()))
                .andReturn())
        .get("taskId")
        .longValue();
  }

  private ResultActions act(String path, Cookie cookie, long version) throws Exception {
    MockHttpServletRequestBuilder request =
        jsonPostAs("/api/tasks/" + path, "", cookie).header("If-Match", String.valueOf(version));
    return mockMvc.perform(request);
  }

  private int waiting(TestData.Staff staff) throws Exception {
    return AuthFlowSupport.json(
            mockMvc.perform(authedGet(URL, cookieOf(staff))).andExpect(status().isOk()).andReturn())
        .get("items")
        .size();
  }

  @Test
  void 올린_업무를_맡고_되돌리고_내린다() throws Exception {
    long id = create();
    mockMvc
        .perform(authedGet(URL, cookieOf(taker)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].taskId").value(id))
        .andExpect(jsonPath("$.items[0].dueTime").value("14:00"))
        .andExpect(jsonPath("$.items[0].openedByMembershipId").value(opener.membership().getId()));
    act(id + "/take", cookieOf(taker), 1)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("CLAIMED"))
        .andExpect(jsonPath("$.assigneeMembershipId").value(taker.membership().getId()))
        .andExpect(jsonPath("$.version").value(2));
    assertThat(waiting(owner)).isZero();
    assertError(act(id + "/take", cookieOf(owner), 1), ErrorCode.TASK_ALREADY_CLAIMED);
    act(id + "/put-back", cookieOf(opener), 2).andExpect(status().isForbidden());
    act(id + "/put-back", cookieOf(taker), 2)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("OPEN"))
        .andExpect(jsonPath("$.assigneeMembershipId").value(opener.membership().getId()));
    assertThat(waiting(owner)).isEqualTo(1);
    assertError(act(id + "/take", cookieOf(taker), 2), ErrorCode.VERSION_CONFLICT)
        .andExpect(jsonPath("$.currentVersion").value(3));
    mockMvc
        .perform(deleteAs("/api/tasks/" + id + "/open", cookieOf(opener)).header("If-Match", "3"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("CLOSED"));
    assertThat(waiting(owner)).isZero();
    assertError(act(id + "/take", cookieOf(taker), 4), ErrorCode.INVALID_TRANSITION);
    act(id + "/open", cookieOf(taker), 4).andExpect(status().isForbidden());
    act(id + "/open", cookieOf(opener), 4).andExpect(status().isOk());
    assertThat(waiting(owner)).isEqualTo(1);
  }

  @Test
  void 동시에_맡아도_한_사람만_담당자가_된다() throws Exception {
    long id = create();
    List<Cookie> cookies = List.of(cookieOf(owner), cookieOf(taker), cookieOf(opener));
    CountDownLatch start = new CountDownLatch(1);
    List<Integer> statuses = new ArrayList<>();
    try (var pool = Executors.newFixedThreadPool(cookies.size())) {
      List<Future<Integer>> calls = new ArrayList<>();
      for (Cookie cookie : cookies) {
        calls.add(
            pool.submit(
                () -> {
                  start.await();
                  return act(id + "/take", cookie, 1).andReturn().getResponse().getStatus();
                }));
      }
      start.countDown();
      for (Future<Integer> call : calls) {
        statuses.add(call.get());
      }
    }
    assertThat(statuses).containsExactlyInAnyOrder(200, 409, 409);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task t JOIN open_task o ON o.task_id = t.id WHERE"
                    + " o.claimed_by_membership_id = t.assignee_membership_id",
                Long.class))
        .isEqualTo(1);
  }

  @Test
  void 중개보조원과_다른_사무소는_보거나_맡지_못한다() throws Exception {
    long id = create();
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var other = newStaff(OfficeMembershipRole.OWNER);
    mockMvc.perform(authedGet(URL, cookieOf(deputy))).andExpect(status().isForbidden());
    act(id + "/take", cookieOf(deputy), 1).andExpect(status().isForbidden());
    assertThat(waiting(other)).isZero();
    assertError(act(id + "/take", cookieOf(other), 1), ErrorCode.RESOURCE_NOT_FOUND);
    jdbcTemplate.update(
        "UPDATE task SET assignee_membership_id = ? WHERE id = ?", taker.membership().getId(), id);
    assertThat(waiting(owner)).isZero();
    assertError(act(id + "/take", cookieOf(owner), 1), ErrorCode.INVALID_TRANSITION);
  }
}
