package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.entity.AttemptResult;
import com.sairo.be.domain.billing.entity.BillingChargeAttempt;
import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.RefundReasonCode;
import com.sairo.be.domain.billing.entity.RefundRequest;
import com.sairo.be.domain.billing.entity.RefundStatus;
import com.sairo.be.domain.billing.repository.BillingChargeAttemptRepository;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.RefundRequestRepository;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TokenGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 처리 중으로 바꾼 뒤 보내기 마감({@link RefundProcessingService#SEND_DEADLINE})이 지나 재개된 요청은 PG에 취소를 보내지 않는다. 멈춘
 * 처리 중 환불을 확인 중으로 옮겨 실패로 닫고 다시 열어 새 키로 보낸 취소와 겹쳐 두 번 취소되지 않게 하기 위해서다.
 */
class RefundSendDeadlineTest {

  private static final long REFUND_ID = 7L;
  private static final long INVOICE_ID = 70L;
  private static final Instant REQUESTED_AT = Instant.parse("2026-12-01T03:00:00Z");

  private final RefundRequestRepository refundRepository = mock(RefundRequestRepository.class);
  private final BillingInvoiceRepository invoiceRepository = mock(BillingInvoiceRepository.class);
  private final BillingChargeAttemptRepository attemptRepository =
      mock(BillingChargeAttemptRepository.class);
  private final PaymentGateway paymentGateway = mock(PaymentGateway.class);
  private final TokenGenerator tokenGenerator = mock(TokenGenerator.class);
  private final TransactionTemplate transactionTemplate = mock(TransactionTemplate.class);
  private final Clock clock = mock(Clock.class);
  private final RefundRequest refund = mock(RefundRequest.class);

  private RefundProcessingService service;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    when(transactionTemplate.execute(any()))
        .thenAnswer(
            invocation ->
                ((TransactionCallback<Object>) invocation.getArgument(0)).doInTransaction(null));
    when(refundRepository.findInvoiceIdById(REFUND_ID)).thenReturn(Optional.of(INVOICE_ID));
    when(refundRepository.findById(REFUND_ID)).thenReturn(Optional.of(refund));
    when(refund.getId()).thenReturn(REFUND_ID);
    when(refund.getInvoiceId()).thenReturn(INVOICE_ID);
    when(refund.getStatus()).thenReturn(RefundStatus.APPROVED);
    when(refund.getReasonCode()).thenReturn(RefundReasonCode.SERVICE_FAILURE);
    when(refund.getRefundAmount()).thenReturn(5_000L);
    when(refund.getPgIdempotencyKey()).thenReturn("key-12345678");
    when(refund.getPgRequestedAt()).thenReturn(REQUESTED_AT);
    BillingInvoice invoice = mock(BillingInvoice.class);
    when(invoice.isRefundableStatus()).thenReturn(true);
    when(invoice.getAmount()).thenReturn(30_000L);
    when(invoiceRepository.findById(INVOICE_ID)).thenReturn(Optional.of(invoice));
    BillingChargeAttempt attempt = mock(BillingChargeAttempt.class);
    when(attempt.getPgTransactionId()).thenReturn("paykey-1");
    when(attemptRepository.findFirstByInvoiceIdAndResultOrderByAttemptNoDesc(
            INVOICE_ID, AttemptResult.SUCCESS))
        .thenReturn(Optional.of(attempt));
    when(tokenGenerator.uuid()).thenReturn("key-12345678");
    when(paymentGateway.cancel(any()))
        .thenReturn(new PaymentResult(PaymentStatus.VERIFYING, null, null));
    service =
        new RefundProcessingService(
            refundRepository,
            invoiceRepository,
            attemptRepository,
            paymentGateway,
            tokenGenerator,
            mock(AdvisoryLock.class),
            transactionTemplate,
            mock(BillingNoticeDispatcher.class),
            clock);
  }

  @Test
  void 처리_중으로_바꾼_뒤_보내기_마감이_지나_재개되면_PG에_취소를_보내지_않는다() {
    when(clock.instant())
        .thenReturn(
            REQUESTED_AT, REQUESTED_AT.plus(RefundProcessingService.SEND_DEADLINE).plusSeconds(1));

    service.execute(REFUND_ID, 1L);

    verify(paymentGateway, never()).cancel(any());
  }

  @Test
  void 보내기_마감_안이면_PG에_취소를_보낸다() {
    when(clock.instant()).thenReturn(REQUESTED_AT, REQUESTED_AT.plusSeconds(1));

    service.execute(REFUND_ID, 1L);

    verify(paymentGateway).cancel(any());
  }

  @Test
  void 보내기_마감은_멈춘_처리_중_판정보다_토스_연결_응답_제한을_더해도_충분히_앞선다() {
    Duration tossConnectAndRequest = Duration.ofSeconds(5 + 15);

    assertThat(RefundProcessingService.SEND_DEADLINE.plus(tossConnectAndRequest))
        .isLessThan(RefundProcessingService.STALE_PROCESSING_AFTER.dividedBy(2));
  }
}
