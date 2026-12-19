package com.sairo.be.domain.billing.service;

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
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.RepresentativeAuthority;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TokenGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PG 취소는 청구서 잠금을 다시 잡은 뒤 환불이 여전히 처리 중이고 멱등키가 같을 때만 보낸다. 멈췄다가 늦게 재개된 요청이 그 사이 확인 중으로 옮겨지거나 다시 열려 새
 * 키를 받은 환불에 취소를 보내 두 번 취소되지 않게 하기 위해서다.
 */
class RefundSendFenceTest {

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
    BillingInvoice invoice = mock(BillingInvoice.class);
    when(invoice.isRefundableStatus()).thenReturn(true);
    when(invoice.getAmount()).thenReturn(30_000L);
    when(invoiceRepository.findById(INVOICE_ID)).thenReturn(Optional.of(invoice));
    BillingChargeAttempt attempt = mock(BillingChargeAttempt.class);
    when(attempt.getPgTransactionId()).thenReturn("paykey-1");
    when(attempt.provenance()).thenReturn(StubPaymentGateway.PROVENANCE);
    when(paymentGateway.provenance()).thenReturn(StubPaymentGateway.PROVENANCE);
    when(attemptRepository.findFirstByInvoiceIdAndResultOrderByAttemptNoDesc(
            INVOICE_ID, AttemptResult.SUCCESS))
        .thenReturn(Optional.of(attempt));
    when(tokenGenerator.uuid()).thenReturn("key-12345678");
    when(clock.instant()).thenReturn(REQUESTED_AT);
    when(paymentGateway.cancel(any()))
        .thenReturn(new PaymentResult(PaymentStatus.VERIFYING, null, null));
    service =
        new RefundProcessingService(
            refundRepository,
            invoiceRepository,
            attemptRepository,
            new PaymentGatewayRouter(List.of(paymentGateway), false),
            tokenGenerator,
            mock(AdvisoryLock.class),
            transactionTemplate,
            mock(BillingNoticeDispatcher.class),
            mock(RepresentativeAuthority.class),
            mock(RefundSubscriptionEndService.class),
            mock(com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.class),
            mock(WithdrawalOriginalService.class),
            clock);
  }

  @Test
  void 잠금을_잡았을_때_이미_처리_중이_아니면_PG에_취소를_보내지_않는다() {
    when(refund.getStatus()).thenReturn(RefundStatus.APPROVED, RefundStatus.VERIFYING);

    service.execute(REFUND_ID, 1L);

    verify(paymentGateway, never()).cancel(any());
  }

  @Test
  void 잠금을_잡았을_때_멱등키가_바뀌었으면_PG에_취소를_보내지_않는다() {
    when(refund.getStatus()).thenReturn(RefundStatus.APPROVED, RefundStatus.PROCESSING);
    when(refund.getPgIdempotencyKey()).thenReturn("key-12345678", "key-12345678", "key-reopened");

    service.execute(REFUND_ID, 1L);

    verify(paymentGateway, never()).cancel(any());
  }

  @Test
  void 처리_중이고_멱등키가_같으면_PG에_취소를_보낸다() {
    when(refund.getStatus()).thenReturn(RefundStatus.APPROVED, RefundStatus.PROCESSING);

    service.execute(REFUND_ID, 1L);

    verify(paymentGateway).cancel(any());
  }
}
