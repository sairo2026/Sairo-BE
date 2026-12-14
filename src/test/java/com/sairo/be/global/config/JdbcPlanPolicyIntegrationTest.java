package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.customer.service.CustomerQueryService;
import com.sairo.be.domain.property.dto.request.PropertyListRequest;
import com.sairo.be.domain.property.service.PropertyQueryService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class JdbcPlanPolicyIntegrationTest {

  private static final StaffPrincipal PRINCIPAL =
      new StaffPrincipal(1L, 1L, 1L, "시험", StaffRole.OWNER);

  @Autowired private JdbcClient jdbcClient;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private PropertyQueryService propertyQueryService;
  @Autowired private CustomerQueryService customerQueryService;

  private String planCacheMode() {
    return jdbcClient.sql("SHOW plan_cache_mode").query(String.class).single();
  }

  private String outside() {
    return transactionTemplate.execute(status -> planCacheMode());
  }

  @Test
  void 매물_목록_조회는_해당_트랜잭션에서만_값에_맞는_계획을_쓴다() {
    for (String keyword : new String[] {null, "가"}) {
      var request =
          new PropertyListRequest(
              keyword, null, null, null, null, null, null, null, null, null, false, null, null,
              null, null, null);
      String inside =
          transactionTemplate.execute(
              status -> {
                propertyQueryService.list(PRINCIPAL, request, new PageQuery(0, 25));
                return planCacheMode();
              });
      assertThat(inside).isEqualTo("force_custom_plan");
      assertThat(outside()).isEqualTo("auto");
    }
  }

  @Test
  void 고객_목록_조회는_해당_트랜잭션에서만_값에_맞는_계획을_쓴다() {
    for (String keyword : new String[] {null, "가"}) {
      String inside =
          transactionTemplate.execute(
              status -> {
                customerQueryService.list(
                    PRINCIPAL, keyword, null, false, null, new PageQuery(0, 25));
                return planCacheMode();
              });
      assertThat(inside).isEqualTo("force_custom_plan");
      assertThat(outside()).isEqualTo("auto");
    }
  }
}
