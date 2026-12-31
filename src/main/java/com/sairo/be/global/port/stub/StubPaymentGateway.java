package com.sairo.be.global.port.stub;

import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!prod & !migrate")
@ConditionalOnExpression(
    "'${sairo.toss.secret-key:}'.trim() == '' && '${sairo.toss.live-secret-key:}'.trim() == ''")
@Component
public class StubPaymentGateway implements PaymentGateway {

  private static final String DEFAULT_MASKED_CARD_NUMBER = "1234-****-****-5678";

  public static final String MERCHANT_ID = "sairo-stub";
  public static final String CREDENTIAL_REF = "sairo-stub-credential";
  public static final PgProvenance PROVENANCE =
      new PgProvenance(PgEnvironment.TEST, MERCHANT_ID, CREDENTIAL_REF);

  private final List<ChargeCommand> charges = new CopyOnWriteArrayList<>();
  private final List<ConfirmCommand> confirms = new CopyOnWriteArrayList<>();
  private final AtomicReference<PaymentStatus> nextStatus =
      new AtomicReference<>(PaymentStatus.SUCCEEDED);

  private final AtomicBoolean failNextIssue = new AtomicBoolean(false);
  private final List<String> issuedCustomerKeys = new CopyOnWriteArrayList<>();
  private final List<String> deletedBillingKeys = new CopyOnWriteArrayList<>();
  private final Map<String, PaymentResult> orders = new ConcurrentHashMap<>();
  private final AtomicReference<RuntimeException> chargeFailure = new AtomicReference<>();
  private final AtomicReference<String> failureCode = new AtomicReference<>("STUB_DECLINED");
  private final List<CancelCommand> cancels = new CopyOnWriteArrayList<>();
  private final AtomicReference<PaymentStatus> nextCancelStatus =
      new AtomicReference<>(PaymentStatus.SUCCEEDED);
  private final AtomicBoolean blockNextIssue = new AtomicBoolean();
  private final AtomicReference<RuntimeException> cancelFailure = new AtomicReference<>();
  private final Map<String, Long> approvedAmounts = new ConcurrentHashMap<>();
  private final Map<String, Integer> approvals = new ConcurrentHashMap<>();
  private final Map<String, String> approvedKeys = new ConcurrentHashMap<>();
  private final Map<String, Long> cancelledAmounts = new ConcurrentHashMap<>();
  private final Map<String, String> orderByPaymentKey = new ConcurrentHashMap<>();
  private final Map<String, List<CancelRecord>> cancelRecords = new ConcurrentHashMap<>();
  private final java.util.concurrent.atomic.AtomicLong cancelSequence =
      new java.util.concurrent.atomic.AtomicLong();
  private final AtomicBoolean loseNextCancelResponse = new AtomicBoolean();
  private final Map<String, PaymentResult> cancelReplies = new ConcurrentHashMap<>();
  private final AtomicReference<Runnable> beforeNextCancel = new AtomicReference<>();
  private final List<ListedTransaction> listedTransactions = new CopyOnWriteArrayList<>();
  private final AtomicReference<RuntimeException> listFailure = new AtomicReference<>();
  private final AtomicBoolean listingSupported = new AtomicBoolean();

  private final AtomicReference<String> maskedCardNumber =
      new AtomicReference<>(DEFAULT_MASKED_CARD_NUMBER);
  private final AtomicBoolean failNextDelete = new AtomicBoolean();

  private final java.util.concurrent.atomic.AtomicLong chargeDelayMillis =
      new java.util.concurrent.atomic.AtomicLong();

  /** 시험용으로 승인 요청 응답을 늦춰 동시 실행이 겹치게 한다. */
  public void delayCharges(long millis) {
    chargeDelayMillis.set(millis);
  }

  @Override
  public PgProvenance provenance() {
    return PROVENANCE;
  }

  public void respondWith(PaymentStatus status) {
    nextStatus.set(status);
  }

  public void failNextBillingKeyIssue() {
    failNextIssue.set(true);
  }

  public void blockNextBillingKeyIssue() {
    blockNextIssue.set(true);
  }

  /** 시험용으로 빌링키 발급 응답의 마스킹 카드 번호를 바꾼다. */
  public void maskCardNumberAs(String masked) {
    maskedCardNumber.set(masked);
  }

  public void failNextBillingKeyDelete() {
    failNextDelete.set(true);
  }

  public void failWithCode(String code) {
    failureCode.set(code);
  }

  public void throwOnNextCharge(RuntimeException exception) {
    chargeFailure.set(exception);
  }

  public void resolve(String orderId, PaymentStatus status) {
    resolve(orderId, status, null);
  }

  public void resolve(String orderId, PaymentStatus status, java.time.Instant approvedAt) {
    PaymentResult previous = orders.get(orderId);
    String paymentKey = previous == null ? "stub-payment-" + orderId : previous.paymentKey();
    orders.put(
        orderId,
        new PaymentResult(
            status,
            paymentKey,
            status == PaymentStatus.FAILED ? "STUB_DECLINED" : null,
            null,
            null,
            approvedAt));
    if (status == PaymentStatus.SUCCEEDED) {
      orderByPaymentKey.put(paymentKey, orderId);
    }
  }

  public void recordCanceledApproval(String orderId, long amount) {
    recordApproval(orderId, "stub-payment-" + orderId, amount);
    orders.put(orderId, new PaymentResult(PaymentStatus.FAILED, null, "CANCELED"));
    cancelledAmounts.put(orderId, amount);
  }

  /** 시험용으로 결제대행사가 주문을 모르는 상태를 만든다. 주문 조회가 404가 된다. */
  public void forgetOrder(String orderId) {
    PaymentResult removed = orders.remove(orderId);
    approvedAmounts.remove(orderId);
    if (removed != null && removed.paymentKey() != null) {
      orderByPaymentKey.remove(removed.paymentKey());
    }
  }

  /** 다음 취소는 결제대행사에서 처리되지만 응답이 유실된다. */
  public void loseNextCancelResponse() {
    loseNextCancelResponse.set(true);
  }

  /** 다음 취소를 처리하기 직전에 한 번 실행할 일을 정한다. 보내는 도중에 다른 작업이 끼어드는 경우를 시험한다. */
  public void beforeNextCancel(Runnable hook) {
    beforeNextCancel.set(hook);
  }

  /** 시험용으로 PG 거래 목록에 한 건을 남긴다. 한 번이라도 남기면 목록 조회를 지원하는 것으로 본다. */
  public void recordListedTransaction(
      String orderId, String status, long amount, java.time.Instant at) {
    listingSupported.set(true);
    listedTransactions.add(
        new ListedTransaction(orderId, status, amount, "stub-tx-" + orderId + "-" + status, at));
  }

  /** 시험용으로 목록 조회를 지원하는 상태로 만든다. 거래가 없어도 빈 목록을 돌려준다. */
  public void supportListing() {
    listingSupported.set(true);
  }

  public void failNextListing(RuntimeException exception) {
    listingSupported.set(true);
    listFailure.set(exception);
  }

  @Override
  public List<ListedTransaction> listTransactions(java.time.Instant from, java.time.Instant to) {
    RuntimeException failure = listFailure.getAndSet(null);
    if (failure != null) {
      throw failure;
    }
    if (!listingSupported.get()) {
      return null;
    }
    return listedTransactions.stream()
        .filter(t -> t.transactedAt() != null && !t.transactedAt().isBefore(from))
        .filter(t -> t.transactedAt().isBefore(to))
        .toList();
  }

  /** 시험용 승인 거래를 남긴다. 대사 조회가 이 금액을 돌려준다. */
  public void recordApproval(String orderId, String paymentKey, long amount) {
    orders.put(orderId, new PaymentResult(PaymentStatus.SUCCEEDED, paymentKey, null));
    approvedAmounts.put(orderId, amount);
    orderByPaymentKey.put(paymentKey, orderId);
    approve(orderId, "recorded");
  }

  public void respondToCancelWith(PaymentStatus status) {
    nextCancelStatus.set(status);
  }

  public void throwOnNextCancel(RuntimeException exception) {
    cancelFailure.set(exception);
  }

  public List<CancelCommand> cancels() {
    return List.copyOf(cancels);
  }

  public List<String> issuedCustomerKeys() {
    return List.copyOf(issuedCustomerKeys);
  }

  public List<ConfirmCommand> confirms() {
    return List.copyOf(confirms);
  }

  public List<String> deletedBillingKeys() {
    return List.copyOf(deletedBillingKeys);
  }

  public int approvals() {
    return approvals.values().stream().mapToInt(Integer::intValue).sum();
  }

  private PaymentResult replayIfApproved(String orderId, String idempotencyKey) {
    PaymentResult known = orders.get(orderId);
    if (!approvals.containsKey(orderId)
        || known == null
        || known.status() != PaymentStatus.SUCCEEDED) {
      return null;
    }
    return idempotencyKey.equals(approvedKeys.get(orderId))
        ? known
        : new PaymentResult(PaymentStatus.VERIFYING, known.paymentKey(), null);
  }

  private void approve(String orderId, String idempotencyKey) {
    approvals.merge(orderId, 1, Integer::sum);
    approvedKeys.put(orderId, idempotencyKey);
  }

  public List<ChargeCommand> charges() {
    return List.copyOf(charges);
  }

  public void reset() {
    charges.clear();
    confirms.clear();
    issuedCustomerKeys.clear();
    deletedBillingKeys.clear();
    orders.clear();
    cancels.clear();
    approvedAmounts.clear();
    approvals.clear();
    approvedKeys.clear();
    cancelledAmounts.clear();
    orderByPaymentKey.clear();
    cancelRecords.clear();
    listedTransactions.clear();
    listFailure.set(null);
    listingSupported.set(false);
    cancelReplies.clear();
    loseNextCancelResponse.set(false);
    beforeNextCancel.set(null);
    cancelFailure.set(null);
    nextCancelStatus.set(PaymentStatus.SUCCEEDED);
    chargeFailure.set(null);
    chargeDelayMillis.set(0);
    failureCode.set("STUB_DECLINED");
    failNextIssue.set(false);
    blockNextIssue.set(false);
    failNextDelete.set(false);
    maskedCardNumber.set(DEFAULT_MASKED_CARD_NUMBER);
    nextStatus.set(PaymentStatus.SUCCEEDED);
  }

  @Override
  public BillingKeyResult issueBillingKey(String authKey, String customerKey) {
    if (blockNextIssue.getAndSet(false)) {
      throw new PaymentGatewayUnavailableException("API_KEY_ACCESS_DENIED");
    }
    if (failNextIssue.getAndSet(false)) {
      throw new BillingKeyIssueException("stub issue failure");
    }
    issuedCustomerKeys.add(customerKey);
    return new BillingKeyResult("stub-billing-" + customerKey, "STUB", maskedCardNumber.get());
  }

  @Override
  public void deleteBillingKey(String billingKey) {
    if (failNextDelete.getAndSet(false)) {
      throw new IllegalStateException("stub delete failure");
    }
    deletedBillingKeys.add(billingKey);
  }

  @Override
  public PaymentResult charge(ChargeCommand command) {
    charges.add(command);
    long delay = chargeDelayMillis.get();
    if (delay > 0) {
      try {
        Thread.sleep(delay);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    RuntimeException failure = chargeFailure.getAndSet(null);
    if (failure != null) {
      orders.put(
          command.orderId(),
          new PaymentResult(PaymentStatus.VERIFYING, "stub-payment-" + command.orderId(), null));
      throw failure;
    }
    PaymentResult replayed = replayIfApproved(command.orderId(), command.idempotencyKey());
    if (replayed != null) {
      return replayed;
    }
    PaymentStatus status = nextStatus.get();
    String code = status == PaymentStatus.FAILED ? failureCode.get() : null;
    PaymentResult result = new PaymentResult(status, "stub-payment-" + command.orderId(), code);
    orders.put(command.orderId(), result);
    if (status == PaymentStatus.SUCCEEDED) {
      approve(command.orderId(), command.idempotencyKey());
      approvedAmounts.put(command.orderId(), command.amount());
      orderByPaymentKey.put(result.paymentKey(), command.orderId());
    }
    return result;
  }

  @Override
  public PaymentResult confirm(ConfirmCommand command) {
    confirms.add(command);
    RuntimeException failure = chargeFailure.getAndSet(null);
    if (failure != null) {
      orders.put(
          command.orderId(),
          new PaymentResult(PaymentStatus.VERIFYING, command.paymentKey(), null));
      throw failure;
    }
    PaymentResult replayed = replayIfApproved(command.orderId(), command.orderId());
    if (replayed != null) {
      return replayed;
    }
    PaymentStatus status = nextStatus.get();
    String code = status == PaymentStatus.FAILED ? failureCode.get() : null;
    PaymentResult result = new PaymentResult(status, command.paymentKey(), code);
    orders.put(command.orderId(), result);
    if (status == PaymentStatus.SUCCEEDED) {
      approve(command.orderId(), command.orderId());
    }
    return result;
  }

  @Override
  public PaymentResult inquire(String orderId) {
    PaymentResult found = orders.get(orderId);
    return found == null ? new PaymentResult(PaymentStatus.FAILED, null, ORDER_NOT_FOUND) : found;
  }

  @Override
  public PaymentResult inquire(String orderId, long expectedAmount) {
    return inquire(orderId);
  }

  @Override
  public TransactionSnapshot lookup(String orderId) {
    PaymentResult found = orders.get(orderId);
    if (found == null) {
      return new TransactionSnapshot(PaymentStatus.FAILED, null, null);
    }
    boolean approved =
        found.status() == PaymentStatus.SUCCEEDED || "CANCELED".equals(found.failureCode());
    return new TransactionSnapshot(
        approved ? PaymentStatus.SUCCEEDED : found.status(),
        approvedAmounts.get(orderId),
        approved ? cancelledAmounts.getOrDefault(orderId, 0L) : null,
        cancelRecords.getOrDefault(orderId, List.of()));
  }

  @Override
  public PaymentResult cancel(String paymentKey, String reason) {
    return cancel(new CancelCommand(paymentKey, reason, null, null));
  }

  @Override
  public PaymentResult cancel(CancelCommand command) {
    Runnable hook = beforeNextCancel.getAndSet(null);
    if (hook != null) {
      hook.run();
    }
    cancels.add(command);
    // 토스처럼 같은 멱등키로 다시 보내면 실제로 처리하지 않고 첫 응답을 그대로 돌려준다.
    PaymentResult replay =
        command.idempotencyKey() == null ? null : cancelReplies.get(command.idempotencyKey());
    if (replay != null) {
      return replay;
    }
    RuntimeException failure = cancelFailure.getAndSet(null);
    if (failure != null) {
      throw failure;
    }
    PaymentStatus status = nextCancelStatus.get();
    if (status == PaymentStatus.SUCCEEDED && command.amount() != null) {
      String orderId = orderByPaymentKey.get(command.paymentKey());
      if (orderId != null) {
        cancelledAmounts.merge(orderId, command.amount(), Long::sum);
        cancelRecords
            .computeIfAbsent(orderId, key -> new CopyOnWriteArrayList<>())
            .add(
                new CancelRecord(
                    command.amount(),
                    "stub-cancel-" + cancelSequence.incrementAndGet(),
                    command.reason()));
      }
    }
    String code = status == PaymentStatus.FAILED ? "STUB_CANCEL_DECLINED" : null;
    PaymentResult result = new PaymentResult(status, command.paymentKey(), code);
    if (command.idempotencyKey() != null) {
      cancelReplies.put(command.idempotencyKey(), result);
    }
    if (status == PaymentStatus.SUCCEEDED && loseNextCancelResponse.getAndSet(false)) {
      throw new IllegalStateException("stub cancel response lost");
    }
    return result;
  }
}
