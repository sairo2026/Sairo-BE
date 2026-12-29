package com.sairo.be.domain.migration.service;

import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class ImportSupportPaymentScheduler {

  private final ImportSupportPaymentService paymentService;

  public ImportSupportPaymentScheduler(ImportSupportPaymentService paymentService) {
    this.paymentService = paymentService;
  }

  @Scheduled(initialDelayString = "PT2M", fixedDelayString = "PT5M")
  @SchedulerLock(
      name = "import-support-payment-settle",
      lockAtMostFor = "PT30M",
      lockAtLeastFor = "PT30S")
  public void settle() {
    int settled = paymentService.settleUnfinished();
    if (settled > 0) {
      log.info("확인 중 도입 지원 결제를 확정했습니다. count={}", settled);
    }
  }
}
