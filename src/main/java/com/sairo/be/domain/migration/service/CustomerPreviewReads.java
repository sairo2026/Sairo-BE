package com.sairo.be.domain.migration.service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Overlap independent snapshot reads, never the authoritative checks made at execution. */
final class CustomerPreviewReads {
  private final Semaphore extraReader = new Semaphore(1);

  record Results<T, R>(T classification, R candidates) {}

  <T, R> Results<T, R> read(boolean largePreview, Supplier<T> classify, Supplier<R> candidates) {
    if (!largePreview
        || TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()
        || !extraReader.tryAcquire()) {
      return new Results<>(classify.get(), candidates.get());
    }
    // Only the names and explicit office scope cross threads. Close waits for the query
    // even if classification failed, before either the extra reader or preview slot is returned.
    try (var executor =
        Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().inheritInheritableThreadLocals(false).factory())) {
      var lookup = CompletableFuture.supplyAsync(candidates, executor);
      T result = classify.get();
      try {
        return new Results<>(result, lookup.join());
      } catch (CompletionException e) {
        if (e.getCause() instanceof RuntimeException cause) {
          throw cause;
        }
        if (e.getCause() instanceof Error cause) {
          throw cause;
        }
        throw e;
      }
    } finally {
      extraReader.release();
    }
  }
}
