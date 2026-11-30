package com.sairo.be.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisConnectionException;
import java.sql.SQLTimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.jdbc.UncategorizedSQLException;

class SessionStoreFailureFilterTest {

  @Test
  void Redis_명령_시간_초과와_연결_실패와_명령_오류는_세션_저장소_실패다() {
    assertThat(
            SessionStoreFailureFilter.isSessionStoreFailure(
                new QueryTimeoutException(
                    "Redis command timed out",
                    new RedisCommandTimeoutException("Command timed out"))))
        .isTrue();
    assertThat(
            SessionStoreFailureFilter.isSessionStoreFailure(
                new RedisConnectionFailureException(
                    "Unable to connect", new RedisConnectionException("refused"))))
        .isTrue();
    assertThat(
            SessionStoreFailureFilter.isSessionStoreFailure(
                new RedisSystemException("Error in execution", new IllegalStateException())))
        .isTrue();
    assertThat(
            SessionStoreFailureFilter.isSessionStoreFailure(
                new IllegalStateException(
                    "wrapped", new RedisCommandTimeoutException("Command timed out"))))
        .isTrue();
  }

  @Test
  void DB_질의_시간_초과는_같은_예외_형식이어도_세션_저장소_실패가_아니다() {
    assertThat(
            SessionStoreFailureFilter.isSessionStoreFailure(
                new QueryTimeoutException(
                    "PreparedStatementCallback; SQL [select 1]",
                    new SQLTimeoutException("canceling statement due to statement timeout"))))
        .isFalse();
    assertThat(SessionStoreFailureFilter.isSessionStoreFailure(new QueryTimeoutException("x")))
        .isFalse();
    assertThat(
            SessionStoreFailureFilter.isSessionStoreFailure(
                new UncategorizedSQLException("select", "select 1", new java.sql.SQLException())))
        .isFalse();
  }
}
