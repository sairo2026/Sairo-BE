package com.sairo.be.domain.auth.service;

import com.sairo.be.global.error.BusinessException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class AuthBackgroundTasks implements SmartLifecycle {

  static final int CAPACITY = 202;
  static final long RETRY_AFTER_SECONDS = 30;
  private static final int THREADS = 2;
  private static final int THREADS_WHEN_BEHIND = 5;
  private static final int MAX_THREADS = 8;
  private static final Duration TASK_LIMIT = Duration.ofSeconds(60);
  private static final Duration WATCH_INTERVAL = Duration.ofSeconds(30);
  private static final Duration STOP_WAIT = Duration.ofSeconds(20);
  private static final int STOP_BEFORE_REDIS = 1;

  private final boolean async;
  private final Duration stopWait;
  private final Duration taskLimit;
  private final Duration watchInterval;
  private volatile Workers workers;

  @Autowired
  public AuthBackgroundTasks(@Value("${sairo.auth.background-dispatch:async}") String mode) {
    this(mode, STOP_WAIT, TASK_LIMIT, WATCH_INTERVAL);
  }

  AuthBackgroundTasks(String mode, Duration stopWait, Duration taskLimit, Duration watchInterval) {
    this.async = !"sync".equals(mode);
    this.stopWait = stopWait;
    this.taskLimit = taskLimit;
    this.watchInterval = watchInterval;
    this.workers = new Workers();
  }

  public Slot reserve() {
    Workers current = workers;
    if (!current.slots.tryAcquire()) {
      log.warn("AUTH_BACKGROUND_FULL capacity={} stopping={}", CAPACITY, current.stopping);
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    if (current.stopping) {
      current.slots.release();
      throw BusinessException.rateLimited(RETRY_AFTER_SECONDS);
    }
    return new Slot(current);
  }

  private final class Workers {

    private final Semaphore slots = new Semaphore(CAPACITY);
    private final Set<Running> running = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            THREADS,
            MAX_THREADS,
            0,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            daemon("auth-background"));
    private final ScheduledExecutorService watcher =
        Executors.newSingleThreadScheduledExecutor(daemon("auth-background-watch"));
    private volatile boolean stopping;
    private boolean wasFull;

    private Workers() {
      if (async) {
        watcher.scheduleWithFixedDelay(
            this::watch, watchInterval.toMillis(), watchInterval.toMillis(), TimeUnit.MILLISECONDS);
      }
    }

    private void execute(String name, Runnable task) {
      Running current = new Running(name);
      running.add(current);
      try {
        runGuarded(name, task);
      } finally {
        current.finish();
        running.remove(current);
      }
    }

    private synchronized void watch() {
      int overdue = 0;
      for (Running task : running) {
        if (task.interruptIfOlderThan(taskLimit)) {
          overdue++;
        }
      }
      boolean full = slots.availablePermits() == 0;
      if (full && wasFull) {
        log.error("AUTH_BACKGROUND_EXHAUSTED waiting={} overdue={}", waiting(), overdue);
      }
      wasFull = full;
      if (!stopping) {
        int base = waiting() > 0 ? THREADS_WHEN_BEHIND : THREADS;
        pool.setCorePoolSize(Math.min(MAX_THREADS, base + overdue));
      }
    }

    private int waiting() {
      return pool.getQueue().size();
    }

    private synchronized void hurry() {
      stopping = true;
      pool.setCorePoolSize(MAX_THREADS);
    }

    private void drop() {
      int active = pool.getActiveCount();
      int dropped = pool.shutdownNow().size();
      slots.release(dropped);
      log.error("AUTH_BACKGROUND_DROPPED waiting={} running={}", dropped, active);
    }
  }

  private static final class Running {

    private final String name;
    private final Thread thread = Thread.currentThread();
    private final long startedAt = System.nanoTime();
    private boolean finished;

    private Running(String name) {
      this.name = name;
    }

    private synchronized boolean interruptIfOlderThan(Duration limit) {
      long elapsed = System.nanoTime() - startedAt;
      if (finished || elapsed < limit.toNanos()) {
        return false;
      }
      log.error(
          "AUTH_BACKGROUND_STUCK task={} seconds={}",
          name,
          TimeUnit.NANOSECONDS.toSeconds(elapsed));
      thread.interrupt();
      return true;
    }

    private synchronized void finish() {
      finished = true;
    }
  }

  private static ThreadFactory daemon(String name) {
    return runnable -> {
      Thread thread = new Thread(runnable, name);
      thread.setDaemon(true);
      return thread;
    };
  }

  public final class Slot implements AutoCloseable {

    private final Workers owner;
    private final AtomicBoolean returned = new AtomicBoolean();
    private boolean handedOver;

    private Slot(Workers owner) {
      this.owner = owner;
    }

    public void run(String name, Runnable task) {
      if (!async) {
        runGuarded(name, task);
        return;
      }
      try {
        owner.pool.execute(
            () -> {
              try {
                owner.execute(name, task);
              } finally {
                giveBack();
              }
            });
        handedOver = true;
      } catch (RejectedExecutionException e) {
        log.warn("AUTH_BACKGROUND_REJECTED task={}", name);
        throw BusinessException.rateLimited(AuthRateLimits.RESEND_INTERVAL.toSeconds());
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
        owner.slots.release();
      }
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
    if (!isRunning()) {
      workers = new Workers();
    }
  }

  @Override
  public synchronized void stop() {
    if (!isRunning()) {
      return;
    }
    Workers current = workers;
    current.hurry();
    try {
      if (!current.slots.tryAcquire(CAPACITY, stopWait.toMillis(), TimeUnit.MILLISECONDS)) {
        current.drop();
      }
    } catch (InterruptedException e) {
      current.drop();
      Thread.currentThread().interrupt();
    }
    current.pool.shutdown();
    current.watcher.shutdownNow();
  }

  @Override
  public boolean isRunning() {
    return !workers.pool.isShutdown();
  }

  @Override
  public int getPhase() {
    return STOP_BEFORE_REDIS;
  }
}
