package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TextCipher;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class BillingKeyCleanup {

  private static final Duration LEASE = Duration.ofMinutes(2);
  private final LockProvider locks;
  private final JdbcClient jdbc;
  private final PaymentGateway gateway;
  private final TextCipher cipher;
  private final BillingCustomerRepository customers;
  private final AdvisoryLock advisoryLock;
  private final TransactionTemplate transaction;

  BillingKeyCleanup(
      DataSource dataSource,
      JdbcClient jdbc,
      PaymentGateway gateway,
      BillingCustomerRepository customers,
      AdvisoryLock advisoryLock,
      TransactionTemplate transaction,
      @Qualifier("billingKeyCipher") TextCipher cipher) {
    this.locks =
        new JdbcTemplateLockProvider(
            JdbcTemplateLockProvider.Configuration.builder()
                .withJdbcTemplate(new JdbcTemplate(dataSource))
                .usingDbTime()
                .build());
    this.jdbc = jdbc;
    this.gateway = gateway;
    this.cipher = cipher;
    this.customers = customers;
    this.advisoryLock = advisoryLock;
    this.transaction = transaction;
  }

  <T> T withOfficeLease(long officeId, Supplier<T> work) {
    var lock =
        locks.lock(
            new LockConfiguration(
                Instant.now(), "billing-key-gateway:" + officeId, LEASE, Duration.ZERO));
    if (lock.isEmpty()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    try {
      return work.get();
    } finally {
      try {
        lock.get().unlock();
      } catch (RuntimeException e) {
        log.warn("빌링키 작업 잠금 해제 실패 officeId={} reason={}", officeId, e.getClass().getSimpleName());
      }
    }
  }

  long enqueue(long officeId, String encrypted) {
    return jdbc.sql(
            """
            INSERT INTO billing_pending_key_deletion (office_id, encrypted_key)
              VALUES (:office, :key)
              ON CONFLICT (office_id, encrypted_key) DO UPDATE SET encrypted_key = excluded.encrypted_key
              RETURNING id
            """)
        .param("office", officeId)
        .param("key", encrypted)
        .query(Long.class)
        .single();
  }

  /** 등록·해제·배치가 같은 사무소의 결제사 잠금을 잡은 동안에만 호출한다. */
  void delete(long id, long officeId) {
    var item =
        jdbc.sql(
                """
                SELECT p.encrypted_key, c.billing_key_encrypted FROM billing_pending_key_deletion p
                LEFT JOIN billing_customer c ON c.office_id = p.office_id
                WHERE p.id = :id AND p.office_id = :office
                """)
            .param("id", id)
            .param("office", officeId)
            .query((rs, n) -> new Keys(rs.getString(1), rs.getString(2)))
            .optional();
    if (item.isEmpty()) {
      return;
    }
    Keys keys = item.get();
    try {
      String old = cipher.decrypt(keys.retired());
      if (keys.current() == null || !old.equals(cipher.decrypt(keys.current()))) {
        gateway.deleteBillingKey(old);
      }
    } catch (RuntimeException e) {
      log.warn("결제사 빌링키 폐기 실패 officeId={} reason={}", officeId, e.getClass().getSimpleName());
      jdbc.sql(
              "UPDATE billing_pending_key_deletion SET next_attempt_at = now() + interval '5 minutes' WHERE id = :id")
          .param("id", id)
          .update();
      return;
    }
    transaction.executeWithoutResult(
        status -> {
          advisoryLock.lockForTransaction(BillingKeyService.lockKey(officeId));
          customers
              .findByOfficeId(officeId)
              .ifPresent(customer -> customer.forgetPreviousBillingKey(keys.retired()));
          jdbc.sql("DELETE FROM billing_pending_key_deletion WHERE id = :id")
              .param("id", id)
              .update();
        });
  }

  public void retryDue() {
    var due =
        jdbc.sql(
                """
                SELECT id, office_id FROM billing_pending_key_deletion WHERE next_attempt_at <= now()
                ORDER BY next_attempt_at, id LIMIT 10
                """)
            .query((rs, n) -> new Pending(rs.getLong(1), rs.getLong(2)))
            .list();
    for (Pending item : due) {
      try {
        withOfficeLease(
            item.officeId(),
            () -> {
              delete(item.id(), item.officeId());
              return null;
            });
      } catch (BusinessException e) {
        if (e.getErrorCode() != ErrorCode.INVALID_TRANSITION) {
          throw e;
        }
      }
    }
  }

  private record Keys(String retired, String current) {}

  private record Pending(long id, long officeId) {}
}
