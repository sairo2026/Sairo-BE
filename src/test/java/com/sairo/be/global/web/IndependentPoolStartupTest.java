package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.global.support.IndependentTransactions;
import com.sairo.be.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.JdbcTemplate;

@IntegrationTest
class IndependentPoolStartupTest {

  private static final String ROLE = "independent_pool_limited";

  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private JdbcConnectionDetails connectionDetails;
  @Autowired private ObjectProvider<MeterRegistry> meterRegistry;

  @Test
  void 접속에_실패하면_성공할_때까지_다시_시도한_뒤_기동을_이어_간다() {
    IndependentTransactions independent = mock(IndependentTransactions.class);
    when(independent.connect()).thenReturn(false, false, true);
    var startup = new IndependentPoolStartup(independent, "MEMBER", Duration.ofSeconds(10));

    startup.run(null);

    assertThat(startup.ready()).isTrue();
    verify(independent, times(3)).connect();
  }

  @Test
  void 운영자_런타임에서는_전용_풀을_미리_열지_않는다() {
    IndependentTransactions independent = mock(IndependentTransactions.class);

    new IndependentPoolStartup(independent, "OPERATOR", Duration.ofSeconds(10)).run(null);

    verifyNoInteractions(independent);
  }

  @Test
  void 계정_접속_한도가_차_있으면_정한_시간까지만_기다리고_자리가_나면_스스로_접속한다() throws Exception {
    jdbcTemplate.execute("CREATE ROLE " + ROLE + " LOGIN PASSWORD 'limited' CONNECTION LIMIT 1");
    try {
      Connection occupied =
          DriverManager.getConnection(connectionDetails.getJdbcUrl(), ROLE, "limited");
      var independent =
          new IndependentTransactions(
              limited(), meterRegistry, 1, Duration.ofSeconds(5), Duration.ofSeconds(5));
      try {
        var startup = new IndependentPoolStartup(independent, "MEMBER", Duration.ofSeconds(2));
        long started = System.nanoTime();
        startup.run(null);
        assertThat(Duration.ofNanos(System.nanoTime() - started))
            .isBetween(Duration.ofSeconds(2), Duration.ofSeconds(4));
        assertThat(startup.ready()).isFalse();

        close(occupied);
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!startup.ready() && System.nanoTime() < limit) {
          TimeUnit.MILLISECONDS.sleep(50);
        }
        assertThat(startup.ready()).isTrue();
        Integer one =
            independent.call(client -> client.sql("SELECT 1").query(Integer.class).single());
        assertThat(one).isEqualTo(1);
      } finally {
        close(occupied);
        independent.destroy();
      }
    } finally {
      dropRole();
    }
  }

  private static void close(Connection connection) throws SQLException {
    if (!connection.isClosed()) {
      connection.close();
    }
  }

  private void dropRole() throws InterruptedException {
    long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (sessions() > 0 && System.nanoTime() < limit) {
      TimeUnit.MILLISECONDS.sleep(50);
    }
    jdbcTemplate.execute("DROP ROLE " + ROLE);
  }

  private int sessions() {
    Integer count =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE usename = ?", Integer.class, ROLE);
    return count == null ? 0 : count;
  }

  private JdbcConnectionDetails limited() {
    return new JdbcConnectionDetails() {
      @Override
      public String getUsername() {
        return ROLE;
      }

      @Override
      public String getPassword() {
        return "limited";
      }

      @Override
      public String getJdbcUrl() {
        return connectionDetails.getJdbcUrl();
      }
    };
  }
}
