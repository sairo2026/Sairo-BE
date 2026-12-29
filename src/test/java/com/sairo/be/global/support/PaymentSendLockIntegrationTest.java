package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class PaymentSendLockIntegrationTest {

  @Autowired private JdbcConnectionDetails connectionDetails;
  @Autowired private AdvisoryLock advisoryLock;
  @Autowired private TransactionTemplate transactions;
  @Autowired private JdbcTemplate jdbcTemplate;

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
    } finally {
      lock.destroy();
    }
    assertThat(finished("test:sender:1")).isTrue();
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
}
