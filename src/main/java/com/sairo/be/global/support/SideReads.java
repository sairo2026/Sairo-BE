package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Component
public class SideReads implements DisposableBean {

  static final int EXTRA_READERS = 6;
  static final Duration LIMIT = Duration.ofSeconds(10);
  private static final long NANOS_PER_SECOND = TimeUnit.SECONDS.toNanos(1);
  private static final String QUERY_CANCELED = "57014";
  private static final int RETRY_SECONDS = 2;

  private static final Logger log = LoggerFactory.getLogger(SideReads.class);

  private final Semaphore extraReaders = new Semaphore(EXTRA_READERS);
  private final AtomicInteger connecting = new AtomicInteger();
  private final ExecutorService readers =
      Executors.newThreadPerTaskExecutor(
          Thread.ofVirtual().inheritInheritableThreadLocals(false).factory());
  private final PlatformTransactionManager transactions;
  private final DataSource dataSource;
  private final IntSupplier idleConnections;
  private final Duration limit;
  private final CancelSignal cancelSignal;

  @Autowired
  public SideReads(PlatformTransactionManager transactions, DataSource dataSource) {
    this(transactions, dataSource, LIMIT);
  }

  SideReads(PlatformTransactionManager transactions, DataSource dataSource, Duration limit) {
    this(transactions, dataSource, limit, PGConnection::cancelQuery);
  }

  SideReads(
      PlatformTransactionManager transactions,
      DataSource dataSource,
      Duration limit,
      CancelSignal cancelSignal) {
    this(transactions, dataSource, () -> idleConnections(dataSource), limit, cancelSignal);
  }

  public SideReads(PlatformTransactionManager transactions, IntSupplier idleConnections) {
    this(transactions, null, idleConnections, LIMIT, PGConnection::cancelQuery);
  }

  private SideReads(
      PlatformTransactionManager transactions,
      DataSource dataSource,
      IntSupplier idleConnections,
      Duration limit,
      CancelSignal cancelSignal) {
    this.transactions = transactions;
    this.dataSource = dataSource;
    this.idleConnections = idleConnections;
    this.limit = limit;
    this.cancelSignal = cancelSignal;
  }

  interface CancelSignal {
    void send(PGConnection connection) throws SQLException;
  }

  public interface Scope {
    <T> Supplier<T> beside(Supplier<T> read);
  }

  public static final Scope INLINE =
      new Scope() {
        @Override
        public <T> Supplier<T> beside(Supplier<T> read) {
          return inline(read);
        }
      };

  private final class Besides implements Scope {

    private final long deadline = System.nanoTime() + limit.toNanos();
    private final Queue<SideRead<?>> started = new ConcurrentLinkedQueue<>();

    @Override
    public <T> Supplier<T> beside(Supplier<T> read) {
      if (idleConnections.getAsInt() <= connecting.get() || !extraReaders.tryAcquire()) {
        return inline(read);
      }
      var side = new SideRead<>(read, deadline);
      connecting.incrementAndGet();
      try {
        readers.execute(() -> readBeside(side));
      } catch (RejectedExecutionException e) {
        connecting.decrementAndGet();
        extraReaders.release();
        return inline(read);
      }
      started.add(side);
      return side;
    }

    private <T> T finish(Function<Scope, T> work) {
      try {
        T result = work.apply(this);
        requireTime(deadline);
        return result;
      } catch (RuntimeException e) {
        if (System.nanoTime() >= deadline && timedOut(e)) {
          log.warn("나란히 읽는 조회가 마감 시각을 넘겨 멈췄습니다. 원인={}", e.getClass().getSimpleName());
          throw unavailable();
        }
        throw e;
      } finally {
        started.forEach(SideReads.this::abandon);
      }
    }
  }

  public <T> T run(Function<Scope, T> work) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      return work.apply(INLINE);
    }
    return readOnly(limit.toNanos()).execute(status -> new Besides().finish(work));
  }

  @Override
  public void destroy() {
    readers.close();
  }

  int freeReaders() {
    return extraReaders.availablePermits();
  }

  int connecting() {
    return connecting.get();
  }

  private void abandon(SideRead<?> side) {
    if (!side.abandon()) {
      return;
    }
    try {
      readers.execute(() -> side.cancel(cancelSignal));
    } catch (RejectedExecutionException e) {
      log.debug("종료 중이라 나란히 읽는 조회에 취소를 보내지 않습니다.", e);
    }
  }

  private static void requireTime(long deadline) {
    if (System.nanoTime() >= deadline) {
      log.warn("나란히 읽는 조회를 마감 시각까지 마치지 못했습니다.");
      throw unavailable();
    }
  }

  private TransactionTemplate readOnly(long nanos) {
    var template = new TransactionTemplate(transactions);
    template.setReadOnly(true);
    template.setTimeout((int) Math.max(1, Math.ceilDiv(nanos, NANOS_PER_SECOND)));
    return template;
  }

  private void readBeside(SideRead<?> side) {
    var waiting = new AtomicBoolean(true);
    try {
      readOnly(side.deadline - System.nanoTime())
          .executeWithoutResult(
              status -> {
                waiting.set(false);
                connecting.decrementAndGet();
                side.takeOn(dataSource);
                if (side.failed()) {
                  status.setRollbackOnly();
                }
              });
    } catch (RuntimeException e) {
      log.debug("나란히 읽는 거래를 끝내지 못했습니다.", e);
    } finally {
      if (waiting.get()) {
        connecting.decrementAndGet();
      }
      extraReaders.release();
    }
  }

  private static <T> Supplier<T> inline(Supplier<T> read) {
    T value = read.get();
    return () -> value;
  }

  private static boolean timedOut(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof TransactionTimedOutException
          || cause instanceof SQLException sql && QUERY_CANCELED.equals(sql.getSQLState())) {
        return true;
      }
    }
    return false;
  }

  private static BusinessException unavailable() {
    return BusinessException.withDetails(
        ErrorCode.SERVICE_UNAVAILABLE, Map.of("retryAfterSeconds", RETRY_SECONDS));
  }

  private static int idleConnections(DataSource dataSource) {
    try {
      if (!dataSource.isWrapperFor(HikariDataSource.class)) {
        return 0;
      }
      HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
      return pool == null ? 0 : pool.getIdleConnections();
    } catch (SQLException e) {
      return 0;
    }
  }

  private record Session(ConnectionHolder holder, PGConnection connection) {

    private static Session current(DataSource dataSource, Connection connection) {
      try {
        return TransactionSynchronizationManager.getResource(dataSource)
                    instanceof ConnectionHolder holder
                && connection.isWrapperFor(PGConnection.class)
            ? new Session(holder, connection.unwrap(PGConnection.class))
            : null;
      } catch (SQLException e) {
        return null;
      }
    }

    private void cancel(CancelSignal signal) {
      holder.setTimeoutInMillis(0);
      try {
        signal.send(connection);
      } catch (SQLException e) {
        log.debug("나란히 읽는 조회에 취소를 보내지 못했습니다.", e);
      }
    }
  }

  private static final class SideRead<T> implements Supplier<T> {

    private final Supplier<T> read;
    private final long deadline;
    private final AtomicBoolean taken = new AtomicBoolean();
    private final CompletableFuture<T> result = new CompletableFuture<>();
    private final ReentrantLock lock = new ReentrantLock();
    private Session session;

    private SideRead(Supplier<T> read, long deadline) {
      this.read = read;
      this.deadline = deadline;
    }

    private void takeOn(DataSource dataSource) {
      if (dataSource == null) {
        take();
        return;
      }
      Connection connection = DataSourceUtils.getConnection(dataSource);
      try {
        hold(Session.current(dataSource, connection));
        take();
      } finally {
        hold(null);
        DataSourceUtils.releaseConnection(connection, dataSource);
      }
    }

    private void hold(Session current) {
      lock.lock();
      try {
        session = current;
      } finally {
        lock.unlock();
      }
    }

    private boolean abandon() {
      return taken.getAndSet(true) && !result.isDone();
    }

    private void cancel(CancelSignal signal) {
      lock.lock();
      try {
        if (session != null) {
          session.cancel(signal);
        }
      } finally {
        lock.unlock();
      }
    }

    private void take() {
      if (!taken.compareAndSet(false, true)) {
        return;
      }
      try {
        result.complete(read.get());
      } catch (RuntimeException | Error e) {
        result.completeExceptionally(e);
      }
    }

    private boolean failed() {
      return result.isCompletedExceptionally();
    }

    @Override
    public T get() {
      requireTime(deadline);
      take();
      try {
        return result.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      } catch (ExecutionException e) {
        if (e.getCause() instanceof RuntimeException cause) {
          throw cause;
        }
        if (e.getCause() instanceof Error cause) {
          throw cause;
        }
        throw new IllegalStateException(e.getCause());
      } catch (TimeoutException e) {
        requireTime(deadline);
        throw unavailable();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw unavailable();
      }
    }
  }
}
