package com.sairo.be.domain.customer.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.RequestBuilder;

@IntegrationTest
class CustomerDetailSnapshotIntegrationTest extends CustomerIntegrationTestBase {

  @MockitoSpyBean private CustomerReadRepository readRepository;

  @Test
  void 읽거나_고치거나_복구하는_사이_재연락을_끝내도_업무_목록과_다음_연락일이_맞는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long customer = insertCustomer(office, member, "재연락 고객");
    long task =
        jdbcTemplate.queryForObject(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date,"
                + " related_customer_id, task_kind) VALUES (?, '재연락', ?, '2027-02-01', ?,"
                + " 'RECONTACT') RETURNING id",
            Long.class,
            office,
            member,
            customer);
    CustomerReadRepository reads = AopTestUtils.getUltimateTargetObject(readRepository);
    doAnswer(
            call -> {
              Object rows = call.callRealMethod();
              CompletableFuture.runAsync(
                      () ->
                          jdbcTemplate.update(
                              "UPDATE task SET status = 'DONE', completed_at = now() WHERE id = ?",
                              task))
                  .join();
              return rows;
            })
        .when(reads)
        .findTasks(anyLong(), any(), any());
    String url = "/api/customers/" + customer;

    assertUnfinished(task, authedGet(url, cookie));
    assertUnfinished(task, jsonPatchAs(url, "{\"memo\":\"고침\"}", cookie, 1));
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", customer);
    assertUnfinished(task, jsonPostAs(url + "/restore", "{}", cookie));
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tasks[0].status").value("DONE"))
        .andExpect(jsonPath("$.nextContactOn").isEmpty());
  }

  private void assertUnfinished(long task, RequestBuilder request) throws Exception {
    jdbcTemplate.update("UPDATE task SET status = 'TODO', completed_at = NULL WHERE id = ?", task);
    mockMvc
        .perform(request)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tasks[0].status").value("TODO"))
        .andExpect(jsonPath("$.nextContactOn").value("2027-02-01"));
  }
}
