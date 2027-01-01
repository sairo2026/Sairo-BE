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
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

@IntegrationTest
class CustomerDetailSnapshotIntegrationTest extends CustomerIntegrationTestBase {

  @MockitoSpyBean private CustomerReadRepository readRepository;

  @Test
  void 상세를_읽는_사이_재연락을_끝내도_업무_목록과_다음_연락일은_같은_시점이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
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
              CompletableFuture.runAsync(
                      () ->
                          jdbcTemplate.update(
                              "UPDATE task SET status = 'DONE', completed_at = now() WHERE id = ?",
                              task))
                  .join();
              return call.callRealMethod();
            })
        .when(reads)
        .findContactDates(anyLong(), any(), any());

    mockMvc
        .perform(authedGet("/api/customers/" + customer, cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tasks[0].status").value("TODO"))
        .andExpect(jsonPath("$.nextContactOn").value("2027-02-01"));
    mockMvc
        .perform(authedGet("/api/customers/" + customer, cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.tasks[0].status").value("DONE"))
        .andExpect(jsonPath("$.nextContactOn").isEmpty());
  }
}
