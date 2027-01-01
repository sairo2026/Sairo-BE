package com.sairo.be.global.support;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 업무 트랜잭션의 성공 여부와 상관없이 바로 확정해야 하는 짧은 기록(요청 제한 횟수, 공개 링크 접근 시각)을 업무 연결 풀과 분리된 전용 연결 풀에서 실행한다.
 *
 * <p>업무 트랜잭션이 연결을 쥔 채 같은 풀에서 두 번째 연결을 기다리면, 동시 요청 수가 풀 크기 이상일 때 모든 요청이 서로의 연결 반납을 기다리며 연결 대기 한도까지
 * 멈춘다. 이 풀의 연결은 문장 몇 개 동안만 쓰이고 그동안 다른 연결을 기다리지 않으므로, 업무 풀이 모두 차 있어도 이 풀을 기다리는 요청은 곧 연결을 얻는다. 업무 풀
 * 연결은 요청마다 하나만 쓰인다.
 */
@Profile("!migrate")
@Component
public class IndependentTransactions implements DisposableBean {

  static final String POOL_NAME = "sairo-independent";

  private final HikariDataSource dataSource;
  private final JdbcClient jdbcClient;
  private final TransactionTemplate transactions;

  public IndependentTransactions(
      JdbcConnectionDetails connectionDetails,
      ObjectProvider<MeterRegistry> meterRegistry,
      @Value("${sairo.independent-pool.maximum-size:4}") int maximumSize,
      @Value("${sairo.independent-pool.connection-timeout:5s}") Duration connectionTimeout,
      @Value("${sairo.independent-pool.lock-timeout:5s}") Duration lockTimeout) {
    HikariConfig config = new HikariConfig();
    config.setPoolName(POOL_NAME);
    config.setJdbcUrl(connectionDetails.getJdbcUrl());
    config.setUsername(connectionDetails.getUsername());
    config.setPassword(connectionDetails.getPassword());
    config.setDriverClassName(connectionDetails.getDriverClassName());
    config.setMaximumPoolSize(maximumSize);
    config.setMinimumIdle(1);
    config.setConnectionTimeout(connectionTimeout.toMillis());
    // 바깥 업무 트랜잭션이 같은 행을 잠근 채 이 기록을 기다리면 DB가 교착으로 알아채지 못하므로, 잠금 대기를 끊어 무한 대기를 막는다.
    config.setConnectionInitSql("SET lock_timeout = '" + lockTimeout.toMillis() + "ms'");
    MeterRegistry registry = meterRegistry.getIfAvailable();
    if (registry != null) {
      config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(registry));
    }
    this.dataSource = new HikariDataSource();
    config.copyStateTo(dataSource);
    this.jdbcClient = JdbcClient.create(dataSource);
    this.transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /** 전용 풀의 새 트랜잭션에서 실행하고 바로 확정한다. 작업이 런타임 예외를 던지면 이 트랜잭션만 되돌린다. 바깥 트랜잭션은 그대로 이어진다. */
  public <T> T call(Function<JdbcClient, T> work) {
    return transactions.execute(status -> work.apply(jdbcClient));
  }

  public <T> T call(Duration lockWait, Function<JdbcClient, T> work) {
    return call(
        client -> {
          AdvisoryLock.limitWait(client, lockWait);
          return work.apply(client);
        });
  }

  /** 반환값이 없는 {@link #call}이다. */
  public void run(Consumer<JdbcClient> work) {
    call(
        client -> {
          work.accept(client);
          return null;
        });
  }

  public boolean connect() {
    try (Connection connection = dataSource.getConnection()) {
      return true;
    } catch (SQLException | RuntimeException e) {
      return false;
    }
  }

  public boolean closed() {
    return dataSource.isClosed();
  }

  @Override
  public void destroy() {
    dataSource.close();
  }
}
