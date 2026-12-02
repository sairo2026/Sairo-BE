package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TextCipher;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class BillingKeyCleanup {

  private final JdbcClient jdbc;
  private final PaymentGateway gateway;
  private final TextCipher cipher;
  private final BillingCustomerRepository customers;
  private final AdvisoryLock advisoryLock;
  private final TransactionTemplate transaction;

  BillingKeyCleanup(
      JdbcClient jdbc,
      PaymentGateway gateway,
      BillingCustomerRepository customers,
      AdvisoryLock advisoryLock,
      TransactionTemplate transaction,
      @Qualifier("billingKeyCipher") TextCipher cipher) {
    this.jdbc = jdbc;
    this.gateway = gateway;
    this.cipher = cipher;
    this.customers = customers;
    this.advisoryLock = advisoryLock;
    this.transaction = transaction;
  }

  <T> T withOfficeLock(long officeId, Supplier<T> work) {
    return transaction.execute(
        status -> {
          if (!advisoryLock.tryLockForTransaction("billing-key-gateway:" + officeId)) {
            throw new BusinessException(ErrorCode.INVALID_TRANSITION);
          }
          return work.get();
        });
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
  private void deleteLocked(long id, long officeId) {
    var item =
        jdbc.sql(
                """
                SELECT p.encrypted_key, c.billing_key_encrypted FROM billing_pending_key_deletion p
                LEFT JOIN billing_customer c ON c.office_id = p.office_id
                WHERE p.id = :id AND p.office_id = :office AND p.next_attempt_at <= now()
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
    advisoryLock.lockForTransaction(BillingKeyService.lockKey(officeId));
    customers
        .findByOfficeId(officeId)
        .ifPresent(customer -> customer.forgetPreviousBillingKey(keys.retired()));
    jdbc.sql("DELETE FROM billing_pending_key_deletion WHERE id = :id").param("id", id).update();
  }

  void deleteIfReady(Long id, long officeId) {
    if (id == null) {
      return;
    }
    try {
      withOfficeLock(
          officeId,
          () -> {
            deleteLocked(id, officeId);
            return null;
          });
    } catch (RuntimeException e) {
      if (!(e instanceof BusinessException business)
          || business.getErrorCode() != ErrorCode.INVALID_TRANSITION) {
        log.warn("빌링키 폐기 작업 보류 officeId={} reason={}", officeId, e.getClass().getSimpleName());
      }
    }
  }

  void recoverIssued(long officeId, String encrypted) {
    try {
      deleteIfReady(enqueue(officeId, encrypted), officeId);
    } catch (RuntimeException e) {
      log.error(
          "발급 후 미등록 빌링키의 폐기 기록을 남기지 못했습니다. officeId={} reason={}",
          officeId,
          e.getClass().getSimpleName());
    }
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
      deleteIfReady(item.id(), item.officeId());
    }
  }

  private record Keys(String retired, String current) {}

  private record Pending(long id, long officeId) {}
}
