package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.SecurityProperties;
import com.sairo.be.global.web.ClientIpResolver;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 요청 횟수를 DB 카운터로 센다. 기록은 업무 트랜잭션과 따로 전용 연결 풀에서 바로 확정되므로 업무 요청이 실패해도 횟수는 남고, 업무 트랜잭션이 연결을 쥔 채 업무 풀에서
 * 두 번째 연결을 기다리지 않는다.
 */
@Profile("!migrate")
@Component
public class RequestRateLimiter {

  private static final String UPSERT =
      """
      INSERT INTO rate_limit_counter (bucket_key, window_started_at, request_count)
      VALUES (:key, :now, 1)
      ON CONFLICT (bucket_key) DO UPDATE SET
        request_count = CASE WHEN rate_limit_counter.window_started_at <= :windowStart
                             THEN 1 ELSE rate_limit_counter.request_count + 1 END,
        window_started_at = CASE WHEN rate_limit_counter.window_started_at <= :windowStart
                                 THEN :now ELSE rate_limit_counter.window_started_at END
      RETURNING request_count, window_started_at
      """;

  private final IndependentTransactions independent;
  private final SecurityProperties properties;
  private final Clock clock;

  public RequestRateLimiter(
      IndependentTransactions independent, SecurityProperties properties, Clock clock) {
    this.independent = independent;
    this.properties = properties;
    this.clock = clock;
  }

  public String bucketKey(RateLimitRule rule, String identifier) {
    String subject = ClientIpResolver.rateLimitSubject(identifier);
    return rule.name()
        + ":"
        + HmacSupport.hmacHex(properties.rateLimitHmacSecret(), rule.name() + "|" + subject);
  }

  /** 한도를 넘은 요청은 429로 막는다. 막힌 요청의 증가분은 되돌려 카운터가 한도에 머문다. */
  public void hit(RateLimitRule rule, String identifier) {
    hitAndCount(rule, identifier);
  }

  public void hit(RateLimitRule rule, String identifier, Duration lockWait) {
    hitAndCount(rule, identifier, lockWait);
  }

  public Result hitAndCount(RateLimitRule rule, String identifier) {
    return independent.call(jdbcClient -> countWithinLimit(jdbcClient, rule, identifier));
  }

  public Result hitAndCount(RateLimitRule rule, String identifier, Duration lockWait) {
    return independent.call(lockWait, jdbcClient -> countWithinLimit(jdbcClient, rule, identifier));
  }

  private Result countWithinLimit(JdbcClient jdbcClient, RateLimitRule rule, String identifier) {
    Result result = increment(jdbcClient, rule, identifier);
    if (result.count() > rule.limit()) {
      SecurityEventLog.of(SecurityEventLog.Type.RATE_LIMIT_BLOCKED).rule(rule.name()).log();
      throw BusinessException.rateLimited(result.retryAfterSeconds());
    }
    return result;
  }

  public Result increment(RateLimitRule rule, String identifier) {
    return independent.call(jdbcClient -> increment(jdbcClient, rule, identifier));
  }

  private Result increment(JdbcClient jdbcClient, RateLimitRule rule, String identifier) {
    Instant now = clock.instant();
    Map<String, Object> row =
        jdbcClient
            .sql(UPSERT)
            .param("key", bucketKey(rule, identifier))
            .param("now", Timestamp.from(now))
            .param("windowStart", Timestamp.from(now.minus(rule.window())))
            .query()
            .singleRow();
    int count = ((Number) row.get("request_count")).intValue();
    Instant started = ((Timestamp) row.get("window_started_at")).toInstant();
    long retryAfter = Math.max(1L, Duration.between(now, started.plus(rule.window())).toSeconds());
    return new Result(count, retryAfter);
  }

  public Result peek(RateLimitRule rule, String identifier) {
    Instant now = clock.instant();
    List<Map<String, Object>> rows =
        independent.call(
            jdbcClient ->
                jdbcClient
                    .sql(
                        "SELECT request_count, window_started_at FROM rate_limit_counter"
                            + " WHERE bucket_key = :key")
                    .param("key", bucketKey(rule, identifier))
                    .query()
                    .listOfRows());
    if (rows.isEmpty()) {
      return new Result(0, 0);
    }
    Instant started = ((Timestamp) rows.get(0).get("window_started_at")).toInstant();
    if (!started.plus(rule.window()).isAfter(now)) {
      return new Result(0, 0);
    }
    int count = ((Number) rows.get(0).get("request_count")).intValue();
    long retryAfter = Math.max(1L, Duration.between(now, started.plus(rule.window())).toSeconds());
    return new Result(count, retryAfter);
  }

  public void reset(RateLimitRule rule, String identifier) {
    independent.run(
        jdbcClient ->
            jdbcClient
                .sql("DELETE FROM rate_limit_counter WHERE bucket_key = :key")
                .param("key", bucketKey(rule, identifier))
                .update());
  }

  public record Result(int count, long retryAfterSeconds) {}
}
