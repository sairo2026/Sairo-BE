package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.InvoiceIssuer;
import java.time.Clock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class OpsRetryBlockedReasonService {

  public static final String UNKNOWN = "UNKNOWN";

  private final SubscriptionRepository subscriptions;
  private final InvoiceIssuer invoiceIssuer;
  private final Clock clock;
  private final TransactionTemplate reads;

  public OpsRetryBlockedReasonService(
      SubscriptionRepository subscriptions,
      InvoiceIssuer invoiceIssuer,
      Clock clock,
      PlatformTransactionManager transactionManager) {
    this.subscriptions = subscriptions;
    this.invoiceIssuer = invoiceIssuer;
    this.clock = clock;
    this.reads = new TransactionTemplate(transactionManager);
    this.reads.setReadOnly(true);
  }

  public String find(long officeId) {
    try {
      return reads.execute(
          status ->
              subscriptions
                  .findByOfficeId(officeId)
                  .flatMap(
                      subscription ->
                          invoiceIssuer.retryBlockedReasonShownToOwner(
                              subscription, clock.instant()))
                  .map(Enum::name)
                  .orElse(null));
    } catch (RuntimeException e) {
      log.warn("다시 결제할 수 없는 까닭을 계산하지 못했습니다. officeId={}", officeId, e);
      return UNKNOWN;
    }
  }
}
