package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.TraceIds;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 비용이 큰 정확한 건수 계산을 사무소·조건별로 하나만 실행하고, 사무소의 고객·매물마다 한 번에 하나, 전체로는 정해진 수까지만 계산한다. 끝난 결과는 계산 시각과 함께 짧게
 * 보관해 같은 조건의 반복 요청에 다시 쓰고, 자리가 없으면 요청 스레드를 오래 붙잡지 않고 429로 돌려보낸다.
 */
@Component
public class ExactCountGate {

  public record Key(String scope, long officeId, Object criteria) {}

  public record Counted(long value, Instant countedAt) {}

  record Cached(Counted counted, long expiresAt) {}

  record Lane(String scope, long officeId) {}

  @Name("agency.sairo.ExactCountStages")
  @StackTrace(false)
  static final class ExactCountStages extends Event {
    String scope;
    long officeId;
    String traceId;
    boolean follower;

    @Timespan(Timespan.NANOSECONDS)
    long officeWait;

    @Timespan(Timespan.NANOSECONDS)
    long globalWait;

    @Timespan(Timespan.NANOSECONDS)
    long permitWait;

    @Timespan(Timespan.NANOSECONDS)
    long compute;

    boolean complete;
  }

  private static final long RETRY_AFTER_SECONDS = 5;
  private static final long CANCELED_RETRY_AFTER_SECONDS = 60;
  private static final String QUERY_CANCELED = "57014";
  private static final int MAX_CACHED = 4_096;

  private final Semaphore permits;
  private final long waitMillis;
  private final long followMillis;
  private final long cacheNanos;
  private final int maxWaiters;
  private final LongSupplier nanoTime;
  private final Supplier<Instant> wallClock;
  private final ConcurrentHashMap<Key, CompletableFuture<Counted>> inflight =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Lane, Semaphore> lanes = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Key, Cached> results = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Key, Long> canceledUntil = new ConcurrentHashMap<>();
  private final AtomicInteger waiters = new AtomicInteger();

  @Autowired
  public ExactCountGate(
      @Value("${sairo.count.exact-concurrency:2}") int concurrency,
      @Value("${sairo.count.exact-wait-ms:2000}") long waitMillis,
      @Value("${sairo.count.exact-follow-ms:15000}") long followMillis,
      @Value("${sairo.count.exact-cache-ms:30000}") long cacheMillis,
      @Value("${sairo.count.exact-max-waiters:16}") int maxWaiters) {
    this(concurrency, waitMillis, followMillis, cacheMillis, maxWaiters, System::nanoTime);
  }

  ExactCountGate(
      int concurrency,
      long waitMillis,
      long followMillis,
      long cacheMillis,
      int maxWaiters,
      LongSupplier nanoTime) {
    this(concurrency, waitMillis, followMillis, cacheMillis, maxWaiters, nanoTime, Instant::now);
  }

  ExactCountGate(
      int concurrency,
      long waitMillis,
      long followMillis,
      long cacheMillis,
      int maxWaiters,
      LongSupplier nanoTime,
      Supplier<Instant> wallClock) {
    if (concurrency < 1
        || waitMillis < 1
        || followMillis < 1
        || cacheMillis < 0
        || maxWaiters < 0) {
      throw new IllegalArgumentException("정확한 건수 계산의 동시 실행 수, 대기 시간, 보관 시간 설정이 올바르지 않다");
    }
    this.permits = new Semaphore(concurrency, true);
    this.waitMillis = waitMillis;
    this.followMillis = followMillis;
    this.cacheNanos = TimeUnit.MILLISECONDS.toNanos(cacheMillis);
    this.maxWaiters = maxWaiters;
    this.nanoTime = nanoTime;
    this.wallClock = wallClock;
  }

  public long count(Key key, LongSupplier compute) {
    return countWithTime(key, compute).value();
  }

  public Counted countWithTime(Key key, LongSupplier compute) {
    Counted cached = cached(key);
    if (cached != null) {
      return cached;
    }
    rejectRecentlyCanceled(key);
    CompletableFuture<Counted> mine = new CompletableFuture<>();
    CompletableFuture<Counted> running = inflight.putIfAbsent(key, mine);
    if (running != null) {
      var event = startTiming(key);
      event.follower = true;
      try {
        Counted value = follow(running);
        event.complete = true;
        return value;
      } finally {
        event.commit();
      }
    }
    try {
      return lead(key, mine, compute);
    } finally {
      inflight.remove(key, mine);
    }
  }

  private Counted lead(Key key, CompletableFuture<Counted> mine, LongSupplier compute) {
    Counted cached = cached(key);
    if (cached != null) {
      mine.complete(cached);
      return cached;
    }
    Semaphore lane =
        lanes.computeIfAbsent(
            new Lane(key.scope(), key.officeId()), ignored -> new Semaphore(1, true));
    var event = startTiming(key);
    long started = System.nanoTime();
    long deadline = started + TimeUnit.MILLISECONDS.toNanos(waitMillis);
    try {
      if (!lane.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) {
        throw reject(mine);
      }
      try {
        long officeAcquired = System.nanoTime();
        event.officeWait = officeAcquired - started;
        long remaining = Math.max(0, deadline - officeAcquired);
        if (!permits.tryAcquire(remaining, TimeUnit.NANOSECONDS)) {
          throw reject(mine);
        }
        try {
          long computationStarted = System.nanoTime();
          event.permitWait = computationStarted - started;
          event.globalWait = computationStarted - officeAcquired;
          Counted value = new Counted(compute.getAsLong(), wallClock.get());
          event.compute = System.nanoTime() - computationStarted;
          event.complete = true;
          remember(key, value);
          mine.complete(value);
          return value;
        } finally {
          permits.release();
        }
      } finally {
        lane.release();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw reject(mine);
    } catch (Throwable e) {
      if (canceled(e)) {
        rememberCanceled(key);
        BusinessException busy = BusinessException.rateLimited(CANCELED_RETRY_AFTER_SECONDS);
        mine.completeExceptionally(busy);
        throw busy;
      }
      mine.completeExceptionally(e);
      throw e;
    } finally {
      event.commit();
    }
  }

  private static ExactCountStages startTiming(Key key) {
    var event = new ExactCountStages();
    event.scope = key.scope();
    event.officeId = key.officeId();
    event.traceId = org.slf4j.MDC.get(TraceIds.MDC_KEY);
    event.begin();
    return event;
  }

  private void rejectRecentlyCanceled(Key key) {
    Long until = canceledUntil.get(key);
    if (until == null) {
      return;
    }
    long remaining = until - nanoTime.getAsLong();
    if (remaining <= 0) {
      canceledUntil.remove(key, until);
      return;
    }
    throw BusinessException.rateLimited(
        Math.max(1, TimeUnit.NANOSECONDS.toSeconds(remaining + TimeUnit.SECONDS.toNanos(1) - 1)));
  }

  private void rememberCanceled(Key key) {
    long now = nanoTime.getAsLong();
    if (canceledUntil.size() >= MAX_CACHED) {
      canceledUntil.values().removeIf(until -> until - now <= 0);
      if (canceledUntil.size() >= MAX_CACHED) {
        canceledUntil.clear();
      }
    }
    canceledUntil.put(key, now + TimeUnit.SECONDS.toNanos(CANCELED_RETRY_AFTER_SECONDS));
  }

  public static long translateCanceled(LongSupplier compute) {
    try {
      return compute.getAsLong();
    } catch (RuntimeException e) {
      if (canceled(e)) {
        throw BusinessException.rateLimited(CANCELED_RETRY_AFTER_SECONDS);
      }
      throw e;
    }
  }

  private static boolean canceled(Throwable error) {
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && QUERY_CANCELED.equals(sql.getSQLState())) {
        return true;
      }
    }
    return false;
  }

  private Counted cached(Key key) {
    Cached cached = results.get(key);
    return cached != null && nanoTime.getAsLong() - cached.expiresAt() < 0
        ? cached.counted()
        : null;
  }

  private void remember(Key key, Counted value) {
    if (cacheNanos == 0) {
      return;
    }
    long now = nanoTime.getAsLong();
    if (results.size() >= MAX_CACHED) {
      results.values().removeIf(entry -> now - entry.expiresAt() >= 0);
      if (results.size() >= MAX_CACHED) {
        results.clear();
      }
    }
    results.put(key, new Cached(value, now + cacheNanos));
  }

  private static BusinessException reject(CompletableFuture<Counted> mine) {
    BusinessException busy = BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    mine.completeExceptionally(busy);
    return busy;
  }

  private Counted follow(CompletableFuture<Counted> running) {
    if (waiters.incrementAndGet() > maxWaiters) {
      waiters.decrementAndGet();
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    try {
      return running.get(followMillis, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    } catch (TimeoutException e) {
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof BusinessException busy
          && busy.getErrorCode() == ErrorCode.RATE_LIMITED) {
        throw BusinessException.rateLimited(
            busy.getDetails().get("retryAfterSeconds") instanceof Long seconds
                ? seconds
                : RETRY_AFTER_SECONDS);
      }
      if (e.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (e.getCause() instanceof Error error) {
        throw error;
      }
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    } finally {
      waiters.decrementAndGet();
    }
  }

  int availablePermits() {
    return permits.availablePermits();
  }

  int inflightCount() {
    return inflight.size();
  }

  int waiterCount() {
    return waiters.get();
  }

  int busyLanes() {
    return (int) lanes.values().stream().filter(lane -> lane.availablePermits() == 0).count();
  }
}
