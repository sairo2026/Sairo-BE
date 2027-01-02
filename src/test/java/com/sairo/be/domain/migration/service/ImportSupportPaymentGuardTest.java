package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.migration.repository.ImportMappingItemRepository;
import com.sairo.be.domain.migration.repository.ImportMappingVersionRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportSupportLinkRepository;
import com.sairo.be.domain.migration.repository.ImportSupportPaymentRepository;
import com.sairo.be.domain.migration.repository.ImportSupportRequestRepository;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.PaymentSendLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class ImportSupportPaymentGuardTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-11-16T00:00:00Z"), ZoneOffset.UTC);

  @Test
  void paymentPathsAreClosedByDefault() {
    ImportSupportRequestRepository requestRepository = mock(ImportSupportRequestRepository.class);
    PaymentGatewayRouter gateway = mock(PaymentGatewayRouter.class);
    ImportSupportService service =
        new ImportSupportService(
            requestRepository,
            mock(ImportSupportLinkRepository.class),
            mock(ImportSupportJdbcRepository.class),
            mock(ImportGuard.class),
            mock(ImportMappingVersionRepository.class),
            mock(ImportMappingItemRepository.class),
            mock(ImportRowResultRepository.class),
            mock(ImportPreviewService.class),
            mock(ImportSupportPaymentRepository.class),
            mock(LiveChargingGuard.class),
            CLOCK,
            false,
            mock(OfficeConsentRestriction.class));

    ImportSupportPaymentService paymentService =
        paymentService(requestRepository, gateway, mock(LiveChargingGuard.class), false);

    assertThatThrownBy(() -> service.acceptQuote(mock(StaffPrincipal.class), 1L))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
    assertThatThrownBy(() -> paymentService.confirm(mock(StaffPrincipal.class), 1L, null))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
    verifyNoInteractions(gateway, requestRepository);
  }

  @Test
  void confirmPaymentThrowsBeforeGatewayWhileChargingBlocked() {
    ImportSupportRequestRepository requestRepository = mock(ImportSupportRequestRepository.class);
    PaymentGatewayRouter gateway = mock(PaymentGatewayRouter.class);
    LiveChargingGuard guard =
        new LiveChargingGuard(
            new BillingProperties(1000, Duration.ofMinutes(15), false, "", "", java.util.List.of()),
            "live_sk_example",
            CLOCK);
    ImportSupportPaymentService paymentService =
        paymentService(requestRepository, gateway, guard, true);

    assertThatThrownBy(() -> paymentService.confirm(mock(StaffPrincipal.class), 1L, null))
        .isInstanceOf(BusinessException.class)
        .extracting("errorCode")
        .isEqualTo(ErrorCode.INVALID_TRANSITION);
    verifyNoInteractions(gateway, requestRepository);
  }

  private static ImportSupportPaymentService paymentService(
      ImportSupportRequestRepository requestRepository,
      PaymentGatewayRouter gateway,
      LiveChargingGuard guard,
      boolean enabled) {
    return new ImportSupportPaymentService(
        requestRepository,
        mock(ImportSupportPaymentRepository.class),
        gateway,
        guard,
        mock(AdvisoryLock.class),
        mock(PaymentSendLock.class),
        mock(TransactionTemplate.class),
        CLOCK,
        enabled);
  }
}
