package com.sairo.be.global.countjob;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/** 정확한 건수 계산 작업의 상태를 Redis에 둔다. 사무소·종류별 실행 자리와 최근 결과 재사용 키도 함께 관리한다. */
@Profile("!migrate")
@Component
class CountJobStore {

  static final String STATUS = "status";
  static final String OFFICE = "officeId";
  static final String KIND = "kind";
  static final String CONDITION = "condition";
  static final String TOTAL = "total";
  static final String CREATED_AT = "createdAt";
  static final String FINISHED_AT = "finishedAt";
  static final String COUNTED_AT = "countedAt";
  static final String ERROR = "error";

  private static final String PREFIX = "sairo:count-job:";

  private static final DefaultRedisScript<Long> FINISH =
      new DefaultRedisScript<>(
          """
          if redis.call('HGET', KEYS[1], 'status') ~= 'RUNNING' then return 0 end
          redis.call('HSET', KEYS[1], 'status', ARGV[1], 'finishedAt', ARGV[2],
                     'total', ARGV[3], 'countedAt', ARGV[4], 'error', ARGV[5])
          redis.call('EXPIRE', KEYS[1], tonumber(ARGV[6]))
          return 1
          """,
          Long.class);

  private static final DefaultRedisScript<Long> RELEASE =
      new DefaultRedisScript<>(
          """
          if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
          return 0
          """,
          Long.class);

  private static final DefaultRedisScript<Long> CONSUME_BUDGET =
      new DefaultRedisScript<>(
          """
          local used = redis.call('INCR', KEYS[1])
          if used == 1 or redis.call('TTL', KEYS[1]) < 0 then
            redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1]))
          end
          return used
          """,
          Long.class);

  private static final DefaultRedisScript<Long> REFUND_BUDGET =
      new DefaultRedisScript<>(
          """
          local current = tonumber(redis.call('GET', KEYS[1]))
          if current and current > 0 then return redis.call('DECR', KEYS[1]) end
          return 0
          """,
          Long.class);

  private static final DefaultRedisScript<Long> CREATE =
      new DefaultRedisScript<>(
          """
          redis.call('HSET', KEYS[1], 'status', ARGV[1], 'officeId', ARGV[2], 'kind', ARGV[3],
                     'condition', ARGV[4], 'createdAt', ARGV[5])
          redis.call('EXPIRE', KEYS[1], tonumber(ARGV[6]))
          redis.call('SET', KEYS[2], ARGV[7], 'EX', tonumber(ARGV[8]))
          return 1
          """,
          Long.class);

  private final StringRedisTemplate redis;

  CountJobStore(StringRedisTemplate redis) {
    this.redis = redis;
  }

  private static String job(String jobId) {
    return PREFIX + "job:" + jobId;
  }

  private static String lane(CountJobKind kind, long officeId) {
    return PREFIX + "lane:" + kind.key() + ":" + officeId;
  }

  private static String last(CountJobKind kind, long officeId, String condition) {
    return PREFIX + "last:" + kind.key() + ":" + officeId + ":" + condition;
  }

  private static String tomb(String jobId) {
    return PREFIX + "tomb:" + jobId;
  }

  boolean acquireLane(CountJobKind kind, long officeId, String jobId, Duration ttl) {
    return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lane(kind, officeId), jobId, ttl));
  }

  Optional<String> laneOwner(CountJobKind kind, long officeId) {
    return Optional.ofNullable(redis.opsForValue().get(lane(kind, officeId)));
  }

  void releaseLane(CountJobKind kind, long officeId, String jobId) {
    redis.execute(RELEASE, List.of(lane(kind, officeId)), jobId);
  }

  void create(
      String jobId,
      CountJobKind kind,
      long officeId,
      String condition,
      long createdAtMillis,
      Duration ttl) {
    redis.execute(
        CREATE,
        List.of(job(jobId), tomb(jobId)),
        CountJobStatus.RUNNING.name(),
        Long.toString(officeId),
        kind.key(),
        condition,
        Long.toString(createdAtMillis),
        Long.toString(ttl.toSeconds()),
        officeId + "|" + kind.key(),
        Long.toString(ttl.plus(ttl).toSeconds()));
  }

  boolean isRunning(String jobId) {
    return CountJobStatus.RUNNING.name().equals(redis.opsForHash().get(job(jobId), STATUS));
  }

  boolean claimInterval(long officeId, Duration ttl) {
    return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(interval(officeId), "1", ttl));
  }

  void setInterval(long officeId, Duration ttl) {
    redis.opsForValue().set(interval(officeId), "1", ttl);
  }

  long intervalRemainingSeconds(long officeId) {
    Long seconds = redis.getExpire(interval(officeId));
    return seconds == null || seconds < 0 ? -1 : seconds;
  }

  long consumeBudget(long officeId, Duration window) {
    Long used =
        redis.execute(CONSUME_BUDGET, List.of(budget(officeId)), Long.toString(window.toSeconds()));
    return used == null ? 0 : used;
  }

  void refundBudget(long officeId) {
    redis.execute(REFUND_BUDGET, List.of(budget(officeId)));
  }

  long budgetRemainingSeconds(long officeId) {
    Long seconds = redis.getExpire(budget(officeId));
    return seconds == null || seconds < 0 ? -1 : seconds;
  }

  private static String budget(long officeId) {
    return PREFIX + "budget:" + officeId;
  }

  private static String interval(long officeId) {
    return PREFIX + "interval:" + officeId;
  }

  Map<String, String> load(String jobId) {
    Map<Object, Object> raw = redis.opsForHash().entries(job(jobId));
    Map<String, String> result = new HashMap<>();
    raw.forEach((key, value) -> result.put(String.valueOf(key), String.valueOf(value)));
    return result;
  }

  Optional<String> tombstone(String jobId) {
    return Optional.ofNullable(redis.opsForValue().get(tomb(jobId)));
  }

  boolean finish(
      String jobId,
      CountJobStatus status,
      long finishedAtMillis,
      Long total,
      Long countedAtMillis,
      String error,
      Duration ttl) {
    Long changed =
        redis.execute(
            FINISH,
            List.of(job(jobId)),
            status.name(),
            Long.toString(finishedAtMillis),
            total == null ? "" : Long.toString(total),
            countedAtMillis == null ? "" : Long.toString(countedAtMillis),
            error == null ? "" : error,
            Long.toString(ttl.toSeconds()));
    if (changed != null && changed == 1L) {
      redis.opsForValue().set(tomb(jobId), tombstoneOf(jobId), ttl.plus(ttl));
      return true;
    }
    return false;
  }

  private String tombstoneOf(String jobId) {
    Map<String, String> fields = load(jobId);
    return fields.get(OFFICE) + "|" + fields.get(KIND);
  }

  void rememberResult(
      CountJobKind kind, long officeId, String condition, String jobId, Duration ttl) {
    redis.opsForValue().set(last(kind, officeId, condition), jobId, ttl);
  }

  Optional<String> recentResult(CountJobKind kind, long officeId, String condition) {
    return Optional.ofNullable(redis.opsForValue().get(last(kind, officeId, condition)));
  }
}
