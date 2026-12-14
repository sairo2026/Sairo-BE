package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.entity.RefundRequest;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository.RetentionClass;
import com.sairo.be.domain.billing.repository.WithdrawalOriginalRepository.Source;
import com.sairo.be.domain.billing.service.WithdrawalOriginalService.Registration;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.support.TextCipher;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;

class WithdrawalOriginalProductionPolicyTest {
  private final WithdrawalOriginalRepository store = mock(WithdrawalOriginalRepository.class);
  private final TextCipher cipher = new TextCipher("unit-fixture-only");
  private final Instant now = Instant.parse("2026-12-14T09:00:00Z");
  private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);

  @Test
  void realStatutoryRetentionRequiresARecordedApplicabilitySchedule() {
    var environment = new StandardEnvironment();
    environment.setActiveProfiles("prod");
    var service = new WithdrawalOriginalService(store, cipher, clock, environment, true);
    RefundRequest refund = mock(RefundRequest.class);
    when(refund.getRequestedAt()).thenReturn(now);

    for (RetentionClass retention :
        new RetentionClass[] {RetentionClass.TRANSACTION, RetentionClass.COMPLAINT}) {
      assertThatThrownBy(
              () ->
                  service.attach(
                      refund,
                      1,
                      new Registration(
                          Source.APP_RECEIPT, null, null, retention, null, null, true)))
          .isInstanceOf(BusinessException.class);
    }
    verifyNoInteractions(store);
  }
}
