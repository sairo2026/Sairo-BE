package com.sairo.be.domain.auth.service;

import com.sairo.be.global.error.BusinessException;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class AuthBackgroundTasks implements SmartLifecycle {

  public static final int CAPACITY = 5;
  static final Duration TASK_LIMIT = Duration.ofSeconds(25);
  static final int DATABASE_LIMIT_SECONDS = 5;
  static final Duration STOP_WAIT = Duration.ofSeconds(48);
  static final long RETRY_AFTER_SECONDS = 30;
  private static final int ROOM_AFTER_EXHAUSTION = 2;
  private static final Duration EXHAUSTED_AFTER = Duration.ofSeconds(30);

  private final boolean async;
  private final Duration taskLimit;
  private final Duration stopWait;
  private final Duration exhaustedAfter;
  private final Semaphore slots = new Semaphore(CAPACITY);
  private final Set<Thread> running = new HashSet<>();
  private volatile boolean stopping;
  private Long fullSince;

  @Autowired
  public AuthBackgroundTasks(@Value("${sairo.auth.background-dispatch:async}") String mode) {
    this(mode, TASK_LIMIT, STOP_WAIT, EXHAUSTED_AFTER);
  }

  AuthBackgroundTasks(String mode, Duration taskLimit, Duration stopWait, Duration exhaustedAfter) {
    this.async = !"sync".equals(mode);
    this.taskLimit = taskLimit;
    this.stopWait = stopWait;
    this.exhaustedAfter = exhaustedAfter;
  }

  public Slot reserve() {
    if (!slots.tryAcquire()) {
      refuse();
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    if (stopping) {
      slots.release();
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    return new Slot();
  }

  private synchronized void refuse() {
    log.warn("AUTH_BACKGROUND_FULL capacity={} stopping={}", CAPACITY, stopping);
    long now = System.nanoTime();
    if (stopping || fullSince == null) {
      fullSince = now;
    } else if (now - fullSince >= exhaustedAfter.toNanos()) {
      log.error("AUTH_BACKGROUND_EXHAUSTED capacity={}", CAPACITY);
      fullSince = now;
    }
  }

  private synchronized void release() {
    slots.release();
    if (slots.availablePermits() >= ROOM_AFTER_EXHAUSTION) {
      fullSince = null;
    }
  }

  public final class Slot implements AutoCloseable {

    private final AtomicBoolean returned = new AtomicBoolean();
    private boolean handedOver;

    private Slot() {}

    public void run(String name, Runnable task) {
      if (!async) {
        runGuarded(name, task);
        return;
      }
      Thread worker =
          Thread.ofPlatform().daemon().name("auth-background").unstarted(() -> work(name, task));
      begin(worker);
      handedOver = true;
      CompletableFuture.delayedExecutor(taskLimit.toMillis(), TimeUnit.MILLISECONDS, Runnable::run)
          .execute(() -> cut(name, worker));
    }

    private void work(String name, Runnable task) {
      try {
        runGuarded(name, task);
      } finally {
        finish(Thread.currentThread(), this);
      }
    }

    @Override
    public void close() {
      if (!handedOver) {
        giveBack();
      }
    }

    private void giveBack() {
      if (returned.compareAndSet(false, true)) {
        release();
      }
    }
  }

  private synchronized void begin(Thread worker) {
    if (stopping) {
      throw BusinessException.rateLimited(AuthRateLimits.RESEND_INTERVAL.toSeconds());
    }
    running.add(worker);
    boolean started = false;
    try {
      worker.start();
      started = true;
    } finally {
      if (!started) {
        running.remove(worker);
      }
    }
  }

  private synchronized void finish(Thread worker, Slot slot) {
    slot.giveBack();
    running.remove(worker);
    notifyAll();
  }

  private synchronized void cut(String name, Thread worker) {
    if (running.contains(worker)) {
      log.error("AUTH_BACKGROUND_TIMEOUT task={} seconds={}", name, taskLimit.toSeconds());
      worker.interrupt();
    }
  }

  private static void runGuarded(String name, Runnable task) {
    try {
      task.run();
    } catch (RuntimeException | Error e) {
      log.error("AUTH_BACKGROUND_FAILED task={} reason={}", name, e.getClass().getSimpleName());
    }
  }

  @Override
  public synchronized void start() {
    stopping = false;
  }

  @Override
  public void stop(Runnable callback) {
    synchronized (this) {
      stopping = true;
    }
    Thread.ofPlatform()
        .name("auth-background-stop")
        .start(
            () -> {
              try {
                stop();
              } finally {
                callback.run();
              }
            });
  }

  @Override
  public synchronized void stop() {
    stopping = true;
    long deadline = System.nanoTime() + stopWait.toNanos();
    try {
      long left = stopWait.toNanos();
      while (!running.isEmpty() && left > 0) {
        TimeUnit.NANOSECONDS.timedWait(this, left);
        left = deadline - System.nanoTime();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    if (!running.isEmpty()) {
      log.error("AUTH_BACKGROUND_DROPPED running={}", running.size());
      running.forEach(Thread::interrupt);
    }
  }

  @Override
  public boolean isRunning() {
    return !stopping;
  }

  @Override
  public int getPhase() {
    return WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE;
  }
}
