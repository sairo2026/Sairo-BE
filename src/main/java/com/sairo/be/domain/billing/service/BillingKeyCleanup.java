package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.PgAccess;
import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.port.PgRoute;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.TextCipher;
import java.util.Optional;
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
  private final PaymentGatewayRouter router;
  private final TextCipher cipher;
  private final BillingCustomerRepository customers;
  private final AdvisoryLock advisoryLock;
  private final TransactionTemplate transaction;

  BillingKeyCleanup(
      JdbcClient jdbc,
      PaymentGatewayRouter router,
      BillingCustomerRepository customers,
      AdvisoryLock advisoryLock,
      TransactionTemplate transaction,
      @Qualifier("billingKeyCipher") TextCipher cipher) {
    this.jdbc = jdbc;
    this.router = router;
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

  long enqueue(long officeId, String encrypted, PgProvenance provenance) {
    PgProvenance recorded = provenance == null ? PgProvenance.UNKNOWN : provenance;
    return jdbc.sql(
            """
            INSERT INTO billing_pending_key_deletion
              (office_id, encrypted_key, pg_environment, pg_merchant_id, pg_credential_ref)
              VALUES (:office, :key, :environment, :merchant, :credential)
              ON CONFLICT (office_id, encrypted_key) DO UPDATE SET encrypted_key = excluded.encrypted_key
              RETURNING id
            """)
        .param("office", officeId)
        .param("key", encrypted)
        .param("environment", recorded.environment().name())
        .param("merchant", recorded.merchantId())
        .param("credential", recorded.credentialRef())
        .query(Long.class)
        .single();
  }

  boolean isRetired(long officeId, String plainKey) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM billing_retired_key WHERE office_id = :office AND key_fingerprint = :fingerprint)")
        .param("office", officeId)
        .param("fingerprint", fingerprint(officeId, plainKey))
        .query(Boolean.class)
        .single();
  }

  private Optional<Keys> findDue(long id, long officeId) {
    return jdbc.sql(
            """
                SELECT p.encrypted_key, c.billing_key_encrypted, p.pg_environment, p.pg_merchant_id,
                  p.pg_credential_ref
                FROM billing_pending_key_deletion p
                LEFT JOIN billing_customer c ON c.office_id = p.office_id
                WHERE p.id = :id AND p.office_id = :office AND p.next_attempt_at <= now()
                """)
        .param("id", id)
        .param("office", officeId)
        .query(
            (rs, n) ->
                new Keys(
                    rs.getString(1),
                    rs.getString(2),
                    PgProvenance.of(
                        PgEnvironment.valueOf(rs.getString(3)), rs.getString(4), rs.getString(5))))
        .optional();
  }

  /** PG 호출이 살아 있는 동안 DB 연결이 끊겨도 폐기 대상의 재등록을 막는다. */
  private boolean markForRetirement(long id, long officeId) {
    Optional<Keys> item = findDue(id, officeId);
    if (item.isEmpty()) {
      return false;
    }
    Keys keys = item.get();
    String old = cipher.decrypt(keys.retired());
    if (keys.current() != null && old.equals(cipher.decrypt(keys.current()))) {
      finish(id, officeId, keys.retired());
      return false;
    }
    jdbc.sql(
            "INSERT INTO billing_retired_key (office_id, key_fingerprint) VALUES (:office, :fingerprint) ON CONFLICT DO NOTHING")
        .param("office", officeId)
        .param("fingerprint", fingerprint(officeId, old))
        .update();
    return true;
  }

  private void deleteLocked(long id, long officeId) {
    Optional<Keys> item = findDue(id, officeId);
    if (item.isEmpty()) {
      return;
    }
    String encrypted = item.get().retired();
    PgRoute route = router.forRecorded(item.get().provenance(), PgAccess.REVERSE);
    if (!route.isUsable()) {
      log.warn(
          "빌링키 출처와 맞는 자격증명이 없어 결제사 폐기를 보류합니다. officeId={} reason={}", officeId, route.decision());
      jdbc.sql(
              "UPDATE billing_pending_key_deletion SET next_attempt_at = now() + interval '1 day'"
                  + " WHERE id = :id")
          .param("id", id)
          .update();
      return;
    }
    try {
      route.gateway().deleteBillingKey(cipher.decrypt(encrypted));
    } catch (RuntimeException e) {
      log.warn("결제사 빌링키 폐기 실패 officeId={} reason={}", officeId, e.getClass().getSimpleName());
      jdbc.sql(
              "UPDATE billing_pending_key_deletion SET next_attempt_at = now() + interval '5 minutes' WHERE id = :id")
          .param("id", id)
          .update();
      return;
    }
    finish(id, officeId, encrypted);
  }

  private void finish(long id, long officeId, String encrypted) {
    advisoryLock.lockForTransaction(BillingKeyService.lockKey(officeId));
    customers
        .findByOfficeId(officeId)
        .ifPresent(customer -> customer.forgetPreviousBillingKey(encrypted));
    jdbc.sql("DELETE FROM billing_pending_key_deletion WHERE id = :id").param("id", id).update();
  }

  void deleteIfReady(Long id, long officeId) {
    if (id == null) {
      return;
    }
    try {
      if (withOfficeLock(officeId, () -> markForRetirement(id, officeId))) {
        withOfficeLock(
            officeId,
            () -> {
              deleteLocked(id, officeId);
              return null;
            });
      }
    } catch (RuntimeException e) {
      if (!(e instanceof BusinessException business)
          || business.getErrorCode() != ErrorCode.INVALID_TRANSITION) {
        log.warn("빌링키 폐기 작업 보류 officeId={} reason={}", officeId, e.getClass().getSimpleName());
      }
    }
  }

  void recoverIssued(long officeId, String plainKey, PgProvenance provenance) {
    try {
      deleteIfReady(enqueue(officeId, cipher.encrypt(plainKey), provenance), officeId);
    } catch (RuntimeException e) {
      log.error(
          "발급 후 미등록 빌링키의 폐기 기록을 남기지 못했습니다. officeId={} reason={}",
          officeId,
          e.getClass().getSimpleName());
    }
  }

  private static String fingerprint(long officeId, String plainKey) {
    return HmacSupport.sha256Hex("sairo:retired-billing-key:" + officeId + ":" + plainKey);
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

  private record Keys(String retired, String current, PgProvenance provenance) {}

  private record Pending(long id, long officeId) {}
}
