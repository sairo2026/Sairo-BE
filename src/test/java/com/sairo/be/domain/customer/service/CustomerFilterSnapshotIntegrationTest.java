package com.sairo.be.domain.customer.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.repository.CustomerFilterRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.customer.filter-scan-budget=3")
class CustomerFilterSnapshotIntegrationTest extends CustomerIntegrationTestBase {

  @MockitoSpyBean private CustomerFilterRepository filterRepository;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void 검색하는_사이_앞쪽_고객을_보관해도_확인하지_않은_고객을_건너뛰지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    List<Long> ids = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      long id =
          insertCustomer(
              owner.office().getId(), owner.membership().getId(), i == 3 ? "찾는 고객" : "고객 " + i);
      jdbcTemplate.update(
          "UPDATE customer SET updated_at = TIMESTAMPTZ '2026-06-10 00:00:00Z' - ? * interval"
              + " '1 day' WHERE id = ?",
          i,
          id);
      ids.add(id);
    }
    var other = new TransactionTemplate(transactionManager);
    other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    AtomicBoolean archived = new AtomicBoolean();
    doAnswer(
            invocation -> {
              Object rows = invocation.callRealMethod();
              if (archived.compareAndSet(false, true)) {
                other.executeWithoutResult(
                    status ->
                        jdbcTemplate.update(
                            "UPDATE customer SET deleted_at = now() WHERE id = ?", ids.getFirst()));
              }
              return rows;
            })
        .when(filterRepository)
        .find(any(), any(), any(), anyInt(), anyInt());

    List<String> found = new ArrayList<>();
    String cursor = "";
    JsonNode page;
    do {
      page =
          AuthFlowSupport.json(
              mockMvc
                  .perform(
                      jsonPostAs(
                          "/api/customers/filter",
                          "{\"criteria\":{\"keyword\":\"찾는\"}" + cursor + "}",
                          cookie))
                  .andExpect(status().isOk())
                  .andReturn());
      page.get("items").forEach(item -> found.add(item.get("name").asString()));
      cursor =
          page.get("nextCursor").isNull()
              ? ""
              : ",\"cursor\":\"" + page.get("nextCursor").asString() + "\"";
    } while (!cursor.isEmpty());

    assertThat(archived).isTrue();
    assertThat(found).containsExactly("찾는 고객");
  }
}
