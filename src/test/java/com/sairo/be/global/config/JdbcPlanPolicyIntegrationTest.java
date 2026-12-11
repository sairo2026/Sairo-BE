package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class JdbcPlanPolicyIntegrationTest {

  @Autowired private DataSource dataSource;

  @Test
  void 서버_준비_구문의_범용_계획_전환을_끈다() throws Exception {
    var properties = dataSource.unwrap(HikariDataSource.class).getDataSourceProperties();
    assertThat(String.valueOf(properties.get("prepareThreshold"))).isEqualTo("0");
  }
}
