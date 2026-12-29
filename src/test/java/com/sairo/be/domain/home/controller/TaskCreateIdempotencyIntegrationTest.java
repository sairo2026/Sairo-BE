package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class TaskCreateIdempotencyIntegrationTest extends CustomerIntegrationTestBase {

  private TestData.Staff owner;
  private Cookie cookie;

  @BeforeEach
  void member() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
  }

  private String body(String title) {
    return "{\"title\":\""
        + title
        + "\",\"dueDate\":\"2027-01-10\",\"assigneeMembershipId\":"
        + owner.membership().getId()
        + "}";
  }

  private ResultActions post(String body, String key) throws Exception {
    var request = jsonPostAs("/api/tasks", body, cookie);
    return mockMvc.perform(key == null ? request : request.header("Idempotency-Key", key));
  }

  private long tasks() {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM task", Long.class);
  }

  private static long taskId(ResultActions result) throws Exception {
    return AuthFlowSupport.json(result.andExpect(status().isCreated()).andReturn())
        .get("taskId")
        .longValue();
  }

  @Test
  void 같은_키로_동시에_두_번_보내도_업무는_하나만_생긴다() throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    Set<Long> ids = new HashSet<>();
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<Long>> calls = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        calls.add(
            pool.submit(
                () -> {
                  start.await();
                  return taskId(post(body("전화하기"), "task-1"));
                }));
      }
      start.countDown();
      for (Future<Long> call : calls) {
        ids.add(call.get());
      }
    }
    assertThat(ids).hasSize(1);
    assertThat(tasks()).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT response_body::text FROM idempotency_record WHERE operation = 'POST"
                    + " /api/tasks'",
                String.class))
        .isEqualTo(String.valueOf(ids.iterator().next()));
  }

  @Test
  void 키가_없으면_보낸_만큼_생기고_같은_키로_다른_내용은_거절한다() throws Exception {
    post(body("전화하기"), null).andExpect(status().isCreated());
    post(body("전화하기"), null).andExpect(status().isCreated());
    assertThat(tasks()).isEqualTo(2);
    post(body("전화하기"), "task-1").andExpect(status().isCreated());
    assertFieldError(post(body("다른 업무"), "task-1"), "Idempotency-Key", "NOT_ALLOWED");
    assertThat(tasks()).isEqualTo(3);
  }

  @Test
  void 다시_보내면_지금_내용을_주고_지워진_업무는_404다() throws Exception {
    long id = taskId(post(body("전화하기"), "task-1"));
    jdbcTemplate.update("UPDATE task SET title = '바뀐 제목', version = 2 WHERE id = ?", id);
    post(body("전화하기"), "task-1")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.taskId").value(id))
        .andExpect(jsonPath("$.title").value("바뀐 제목"));
    jdbcTemplate.update("DELETE FROM task WHERE id = ?", id);
    assertError(post(body("전화하기"), "task-1"), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(tasks()).isZero();
  }
}
