package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.property.repository.PropertyReadRepository;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class JdbcPlanPolicyIntegrationTest {

  @Autowired private JdbcClient jdbcClient;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private PropertyReadRepository propertyReadRepository;
  @Autowired private CustomerReadRepository customerReadRepository;

  private String planCacheMode() {
    return jdbcClient.sql("SHOW plan_cache_mode").query(String.class).single();
  }

  private String outside() {
    return transactionTemplate.execute(status -> planCacheMode());
  }

  @Test
  void 매물_키워드_조회는_해당_트랜잭션에서만_값에_맞는_계획을_쓴다() {
    var filter =
        new PropertyReadRepository.ListFilter(
            "가", null, null, null, null, null, null, null, null, null, false, null);
    String inside =
        transactionTemplate.execute(
            status -> {
              propertyReadRepository.findKeywordPage(1L, filter, 3, 0);
              return planCacheMode();
            });
    assertThat(inside).isEqualTo("force_custom_plan");
    assertThat(outside()).isEqualTo("auto");
  }

  @Test
  void 고객_키워드_조회는_해당_트랜잭션에서만_값에_맞는_계획을_쓴다() {
    var filter = new CustomerReadRepository.ListFilter("가", null, false, null);
    String inside =
        transactionTemplate.execute(
            status -> {
              customerReadRepository.findKeywordPage(1L, filter, 3, 0);
              return planCacheMode();
            });
    assertThat(inside).isEqualTo("force_custom_plan");
    assertThat(outside()).isEqualTo("auto");
  }
}
