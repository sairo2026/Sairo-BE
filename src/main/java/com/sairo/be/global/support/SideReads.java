package com.sairo.be.global.support;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Component
public class SideReads {

  static final int EXTRA_READERS = 6;

  private final Semaphore extraReaders = new Semaphore(EXTRA_READERS);
  private final TransactionTemplate readOnly;

  public SideReads(PlatformTransactionManager transactions) {
    this.readOnly = new TransactionTemplate(transactions);
    this.readOnly.setReadOnly(true);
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

  public <T> T run(Function<Scope, T> work) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      return work.apply(INLINE);
    }
    try (var executor =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().inheritInheritableThreadLocals(false).factory())) {
      Scope scope =
          new Scope() {
            @Override
            public <R> Supplier<R> beside(Supplier<R> read) {
              return submit(executor, read);
            }
          };
      return readOnly.execute(status -> work.apply(scope));
    }
  }

  private <T> Supplier<T> submit(Executor executor, Supplier<T> read) {
    if (!extraReaders.tryAcquire()) {
      return inline(read);
    }
    var result =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return readOnly.execute(status -> read.get());
              } finally {
                extraReaders.release();
              }
            },
            executor);
    return () -> join(result);
  }

  private static <T> Supplier<T> inline(Supplier<T> read) {
    T value = read.get();
    return () -> value;
  }

  private static <T> T join(CompletableFuture<T> result) {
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
