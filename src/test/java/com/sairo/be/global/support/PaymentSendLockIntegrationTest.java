package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class PaymentSendLockIntegrationTest {

  @Autowired private JdbcConnectionDetails connectionDetails;
  @Autowired private AdvisoryLock advisoryLock;
  @Autowired private TransactionTemplate transactions;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private ConfigurableListableBeanFactory beans;

  private boolean finished(String key) {
    return Boolean.TRUE.equals(
        transactions.execute(status -> advisoryLock.tryLockForTransaction(key)));
  }

  private List<Integer> sessionsHolding(String key) {
    return jdbcTemplate.queryForList(
        "SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND granted AND objsubid = 1"
            + " AND ((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0)",
        Integer.class,
        key);
  }

  @Test
  void 동시에_많은_결제를_보내도_접속_하나로_잠그고_끝난_결제만_풀린다() {
    PaymentSendLock lock = new PaymentSendLock(connectionDetails);
    try {
      List<PaymentSendLock.Held> held = new ArrayList<>();
      List<Integer> sessions = new ArrayList<>();
      for (int sender = 0; sender < 50; sender++) {
        held.add(lock.hold("test:sender:" + sender));
        sessions.addAll(sessionsHolding("test:sender:" + sender));
      }
      PaymentSendLock.Held second = lock.hold("test:sender:0");

      assertThat(sessions).hasSize(50);
      assertThat(sessions.stream().distinct()).hasSize(1);
      held.getFirst().close();
      assertThat(finished("test:sender:0")).isFalse();
      second.close();
      assertThat(finished("test:sender:0")).isTrue();
      assertThat(finished("test:sender:1")).isFalse();
      held.subList(1, held.size()).forEach(PaymentSendLock.Held::close);
      assertThat(finished("test:sender:1")).isTrue();
    } finally {
      lock.destroy();
    }
  }

  @Test
  void 전용_접속이_끊기면_다음_결제에서_다시_연결한다() {
    PaymentSendLock lock = new PaymentSendLock(connectionDetails);
    try {
      PaymentSendLock.Held lost = lock.hold("test:lost");
      jdbcTemplate.queryForObject(
          "SELECT pg_terminate_backend(?)", Boolean.class, sessionsHolding("test:lost").getFirst());

      try (PaymentSendLock.Held next = lock.hold("test:next")) {
        assertThat(finished("test:next")).isFalse();
        lost.close();
        assertThat(finished("test:next")).isFalse();
      }
      assertThat(finished("test:next")).isTrue();
    } finally {
      lock.destroy();
    }
  }

  private void terminate(String key) {
    jdbcTemplate.queryForObject(
        "SELECT pg_terminate_backend(?)", Boolean.class, sessionsHolding(key).getFirst());
  }

  @Test
  void 한_결제의_잠금_오류는_다른_결제가_쥔_잠금을_풀지_않는다() {
    PaymentSendLock lock = new PaymentSendLock(connectionDetails);
    try (PaymentSendLock.Held held = lock.hold("test:healthy")) {
      assertThatThrownBy(() -> lock.hold("test:\u0000"))
          .isInstanceOf(BusinessException.class)
          .extracting("errorCode")
          .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);

      assertThat(finished("test:healthy")).isFalse();
    } finally {
      lock.destroy();
    }
    assertThat(finished("test:healthy")).isTrue();
  }

  @Test
  void 새_접속이_느려도_다른_결제가_잠금을_끝내는_일을_막지_않는다() throws Exception {
    CountDownLatch connecting = new CountDownLatch(1);
    CountDownLatch connect = new CountDownLatch(1);
    AtomicBoolean slow = new AtomicBoolean();
    JdbcConnectionDetails slowDetails =
        new JdbcConnectionDetails() {
          @Override
          public String getUsername() {
            return connectionDetails.getUsername();
          }

          @Override
          public String getPassword() {
            return connectionDetails.getPassword();
          }

          @Override
          public String getJdbcUrl() {
            if (slow.get()) {
              connecting.countDown();
              try {
                connect.await(20, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            return connectionDetails.getJdbcUrl();
          }
        };
    PaymentSendLock lock = new PaymentSendLock(slowDetails);
    PaymentSendLock.Held lost = lock.hold("test:lost");
    terminate("test:lost");
    slow.set(true);
    CompletableFuture<PaymentSendLock.Held> next =
        CompletableFuture.supplyAsync(() -> lock.hold("test:slow"));
    try {
      assertThat(connecting.await(20, TimeUnit.SECONDS)).isTrue();
      CompletableFuture.runAsync(lost::close).get(5, TimeUnit.SECONDS);
    } finally {
      connect.countDown();
      next.get(20, TimeUnit.SECONDS).close();
      lock.destroy();
    }
  }

  @Test
  void 종료할_때는_새_결제를_받지_않고_진행_중인_결제가_끝난_뒤_접속을_닫는다() throws Exception {
    PaymentSendLock lock = new PaymentSendLock(connectionDetails);
    PaymentSendLock.Held held = lock.hold("test:stopping");
    CompletableFuture<Void> stopping = CompletableFuture.runAsync(lock::destroy);
    try {
      assertThatThrownBy(() -> stopping.get(2, TimeUnit.SECONDS))
          .isInstanceOf(TimeoutException.class);
      assertThat(finished("test:stopping")).isFalse();
      assertThatThrownBy(() -> lock.hold("test:late"))
          .isInstanceOf(BusinessException.class)
          .extracting("errorCode")
          .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    } finally {
      held.close();
    }
    stopping.get(20, TimeUnit.SECONDS);
    assertThat(finished("test:stopping")).isTrue();
  }

  @Test
  void 종료할_때_업무_접속보다_먼저_정리되어_결과를_저장할_수_있다() {
    assertThat(beans.getDependenciesForBean("paymentSendLock"))
        .contains("dataSource", "entityManagerFactory");
  }
}
