package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class PendingImportFileTest {
  private final List<String> kept = new ArrayList<>();

  private PendingImportFile pending(AtomicInteger calls) {
    return new PendingImportFile(calls::incrementAndGet, () -> "17", kept::add);
  }

  @Test
  void noTransactionRemovesTheStagedObject() {
    var calls = new AtomicInteger();
    try (var file = pending(calls)) {
      assertThatIllegalStateException().isThrownBy(file::bind);
    }
    assertThat(calls.get()).isOne();
  }

  @Test
  void aFailureAfterCommitStartedDoesNotProveRollback() {
    var calls = new AtomicInteger();
    var file = pending(calls);
    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      file.bind();
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
    file.beforeCommit(false);
    file.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
    assertThat(calls.get()).isZero();
    assertThat(kept).containsExactly("17");
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        TransactionSynchronization.STATUS_ROLLED_BACK,
        TransactionSynchronization.STATUS_COMMITTED,
        TransactionSynchronization.STATUS_UNKNOWN
      })
  void aDiscardedObjectIsAlwaysRemoved(int result) {
    var calls = new AtomicInteger();
    var file = pending(calls);
    file.discard();
    file.beforeCommit(false);
    file.afterCompletion(result);
    assertThat(calls.get()).isOne();
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        TransactionSynchronization.STATUS_ROLLED_BACK,
        TransactionSynchronization.STATUS_COMMITTED,
        TransactionSynchronization.STATUS_UNKNOWN
      })
  void anExceptionAloneDoesNotProveRollback(int result) {
    var calls = new AtomicInteger();
    TransactionSynchronizationManager.initSynchronization();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatIllegalStateException()
          .isThrownBy(
              () -> {
                try (var file = pending(calls)) {
                  file.bind();
                  throw new IllegalStateException("no response");
                }
              });
      assertThat(calls.get()).isZero();
      var callbacks = TransactionSynchronizationManager.getSynchronizations();
      assertThat(callbacks).hasSize(1);
      callbacks.getFirst().afterCompletion(result);
      assertThat(calls.get())
          .isEqualTo(result == TransactionSynchronization.STATUS_ROLLED_BACK ? 1 : 0);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }
}
