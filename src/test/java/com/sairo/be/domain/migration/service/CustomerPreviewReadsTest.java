package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class CustomerPreviewReadsTest {
  private final CustomerPreviewReads reads = new CustomerPreviewReads();

  private static void await(CountDownLatch barrier) {
    try {
      assertThat(barrier.await(4, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  @Test
  void overlapsWithoutSharingThreadContextOrAddingAnotherReaderForTheNextPreview() {
    var caller = Thread.currentThread();
    var began = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    var inherited = new InheritableThreadLocal<String>();
    inherited.set("first");
    try {
      var result =
          reads.read(
              true,
              () -> {
                await(began);
                try {
                  var second = reads.read(true, () -> 2, Thread::currentThread);
                  assertThat(second.candidates()).isSameAs(caller);
                  return 1;
                } finally {
                  finish.countDown();
                }
              },
              () -> {
                began.countDown();
                await(finish);
                assertThat(inherited.get()).isNull();
                return Thread.currentThread();
              });
      assertThat(result.classification()).isEqualTo(1);
      assertThat(result.candidates()).isNotSameAs(caller);
    } finally {
      inherited.remove();
    }
  }

  @Test
  void executeOrExistingTransactionStaysOnTheCaller() {
    assertSerial(false);
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertSerial(true);
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    TransactionSynchronizationManager.initSynchronization();
    try {
      assertSerial(true);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  private void assertSerial(boolean large) {
    var result = reads.read(large, Thread::currentThread, Thread::currentThread);
    assertThat(result.classification()).isSameAs(Thread.currentThread());
    assertThat(result.candidates()).isSameAs(Thread.currentThread());
  }

  @Test
  void failedCandidateLookupCannotBecomeAnEmptyResult() {
    var error = new IllegalStateException();
    assertThatThrownBy(
            () ->
                reads.read(
                    true,
                    () -> 1,
                    () -> {
                      throw error;
                    }))
        .isSameAs(error);
    assertThat(reads.read(true, () -> 2, Thread::currentThread).candidates())
        .isNotSameAs(Thread.currentThread());
  }

  @Test
  void failureOnTheCallerDrainsTheReadAndReleasesThePermit() {
    var error = new IllegalArgumentException();
    var started = new CountDownLatch(1);
    var go = new CountDownLatch(1);
    var done = new AtomicBoolean();
    assertThatThrownBy(
            () ->
                reads.read(
                    true,
                    () -> {
                      await(started);
                      go.countDown();
                      throw error;
                    },
                    () -> {
                      started.countDown();
                      await(go);
                      done.set(true);
                      return 1;
                    }))
        .isSameAs(error);
    assertThat(done).isTrue();
    assertThat(reads.read(true, () -> 3, Thread::currentThread).candidates())
        .isNotSameAs(Thread.currentThread());
  }
}
