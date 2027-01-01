package com.sairo.be.global.support;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Component
public class SideReads implements DisposableBean {

  static final int EXTRA_READERS = 6;
  static final int SPLIT_FROM = 10;

  private static final Logger log = LoggerFactory.getLogger(SideReads.class);

  private final Semaphore extraReaders = new Semaphore(EXTRA_READERS);
  private final AtomicInteger connecting = new AtomicInteger();
  private final ExecutorService readers =
      Executors.newThreadPerTaskExecutor(
          Thread.ofVirtual().inheritInheritableThreadLocals(false).factory());
  private final TransactionTemplate readOnly;
  private final IntSupplier idleConnections;

  @Autowired
  public SideReads(PlatformTransactionManager transactions, DataSource dataSource) {
    this(transactions, () -> idleConnections(dataSource));
  }

  public SideReads(PlatformTransactionManager transactions, IntSupplier idleConnections) {
    this.readOnly = new TransactionTemplate(transactions);
    this.readOnly.setReadOnly(true);
    this.idleConnections = idleConnections;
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

  private final Scope besides =
      new Scope() {
        @Override
        public <T> Supplier<T> beside(Supplier<T> read) {
          return submit(read);
        }
      };

  public <T> T run(Function<Scope, T> work) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      return work.apply(INLINE);
    }
    return readOnly.execute(status -> work.apply(besides));
  }

  public static <K, T> Map<K, T> inHalves(
      Scope scope, List<K> ids, Runnable prepare, Function<List<K>, Map<K, T>> read) {
    if (scope == INLINE || ids.size() < SPLIT_FROM) {
      return read.apply(ids);
    }
    int middle = ids.size() / 2;
    Supplier<Map<K, T>> first =
        scope.beside(
            () -> {
              prepare.run();
              return read.apply(ids.subList(0, middle));
            });
    Map<K, T> all = new HashMap<>(read.apply(ids.subList(middle, ids.size())));
    all.putAll(first.get());
    return all;
  }

  @Override
  public void destroy() {
    readers.close();
  }

  int freeReaders() {
    return extraReaders.availablePermits();
  }

  private <T> Supplier<T> submit(Supplier<T> read) {
    if (idleConnections.getAsInt() <= connecting.get() || !extraReaders.tryAcquire()) {
      return inline(read);
    }
    var side = new SideRead<>(read);
    connecting.incrementAndGet();
    readers.execute(() -> readBeside(side));
    return side;
  }

  private void readBeside(SideRead<?> side) {
    var waiting = new AtomicBoolean(true);
    try {
      readOnly.executeWithoutResult(
          status -> {
            waiting.set(false);
            connecting.decrementAndGet();
            side.take();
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

  private static final class SideRead<T> implements Supplier<T> {

    private final Supplier<T> read;
    private final AtomicBoolean taken = new AtomicBoolean();
    private final CompletableFuture<T> result = new CompletableFuture<>();

    private SideRead(Supplier<T> read) {
      this.read = read;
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
      take();
      try {
        return result.join();
      } catch (CompletionException e) {
        if (e.getCause() instanceof RuntimeException cause) {
          throw cause;
        }
        if (e.getCause() instanceof Error cause) {
          throw cause;
        }
        throw e;
      }
    }
  }
}
