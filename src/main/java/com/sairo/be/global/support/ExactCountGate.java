package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 비용이 큰 정확한 건수 계산을 사무소·조건별로 하나만 실행하고, 사무소마다 한 번에 하나, 전체로는 정해진 수까지만 계산한다. 끝난 결과는 짧게 보관해 같은 조건의 반복
 * 요청에 다시 쓰고, 자리가 없으면 요청 스레드를 오래 붙잡지 않고 429로 돌려보낸다.
 */
@Component
public class ExactCountGate {

  public record Key(String scope, long officeId, Object criteria) {}

  record Cached(long value, long expiresAt) {}

  private static final long RETRY_AFTER_SECONDS = 5;
  private static final int MAX_CACHED = 4_096;

  private final Semaphore permits;
  private final long waitMillis;
  private final long followMillis;
  private final long cacheNanos;
  private final int maxWaiters;
  private final LongSupplier nanoTime;
  private final ConcurrentHashMap<Key, CompletableFuture<Long>> inflight =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Key> officeLeaders = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Key, Cached> results = new ConcurrentHashMap<>();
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
  }

  public long count(Key key, LongSupplier compute) {
    Cached cached = results.get(key);
    if (cached != null && nanoTime.getAsLong() - cached.expiresAt() < 0) {
      return cached.value();
    }
    CompletableFuture<Long> mine = new CompletableFuture<>();
    CompletableFuture<Long> running = inflight.putIfAbsent(key, mine);
    if (running != null) {
      return follow(running);
    }
    try {
      return lead(key, mine, compute);
    } finally {
      inflight.remove(key, mine);
    }
  }

  private long lead(Key key, CompletableFuture<Long> mine, LongSupplier compute) {
    if (officeLeaders.putIfAbsent(key.officeId(), key) != null) {
      throw reject(mine);
    }
    try {
      if (!permits.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) {
        throw reject(mine);
      }
      try {
        long value = compute.getAsLong();
        remember(key, value);
        mine.complete(value);
        return value;
      } finally {
        permits.release();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw reject(mine);
    } catch (RuntimeException | Error e) {
      mine.completeExceptionally(e);
      throw e;
    } finally {
      officeLeaders.remove(key.officeId(), key);
    }
  }

  private void remember(Key key, long value) {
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

  private static BusinessException reject(CompletableFuture<Long> mine) {
    BusinessException busy = BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    mine.completeExceptionally(busy);
    return busy;
  }

  private long follow(CompletableFuture<Long> running) {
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

  int activeOffices() {
    return officeLeaders.size();
  }
}
