package com.sairo.be.global.port.toss;

import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.PaymentGatewayUnavailableException;
import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.support.HmacSupport;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Profile("!migrate")
@ConditionalOnExpression("'${sairo.toss.secret-key:}'.trim() != ''")
@EnableConfigurationProperties(TossProperties.class)
@Component
public class TossPaymentGateway implements PaymentGateway {

  private static final Set<String> FAILED_PAYMENT_STATUSES =
      Set.of("CANCELED", "ABORTED", "EXPIRED");
  private static final Set<String> APPROVED_STATUSES =
      Set.of("DONE", "PARTIAL_CANCELED", "CANCELED");
  private static final Set<String> UNDETERMINED_CODES =
      Set.of(
          "IDEMPOTENT_REQUEST_PROCESSING",
          "DUPLICATED_ORDER_ID",
          "ALREADY_PROCESSED_PAYMENT",
          "FAILED_INTERNAL_SYSTEM_PROCESSING",
          "UNKNOWN_PAYMENT_ERROR");

  private static final Set<String> ACCESS_POLICY_CODES =
      Set.of("API_KEY_ACCESS_DENIED", "UNAUTHORIZED_KEY", "INVALID_API_KEY", "FORBIDDEN_REQUEST");
  private static final Set<String> BILLING_ISSUE_REJECTION_CODES =
      Set.of(
          "INVALID_AUTH_KEY",
          "INVALID_REQUEST",
          "INVALID_CARD_NUMBER",
          "NOT_SUPPORTED_CARD_TYPE",
          "INVALID_CARD_PASSWORD",
          "INVALID_CARD_EXPIRATION",
          "INVALID_CARD_IDENTITY",
          "INVALID_REJECT_CARD",
          "INVALID_STOPPED_CARD",
          "INVALID_BIRTH_DAY_FORMAT",
          "NOT_REGISTERED_CARD_COMPANY");

  private final HttpClient httpClient;
  private final Duration connectTimeout;
  private final ObjectMapper objectMapper;
  private final String baseUrl;
  private final String authorization;
  private final Duration requestTimeout;
  private final Duration approvalTimeout;
  private final PgProvenance provenance;

  @Autowired
  public TossPaymentGateway(TossProperties properties, ObjectMapper objectMapper) {
    this(properties, objectMapper, PgEnvironment.TEST);
  }

  /**
   * LIVE 자격증명 전용 게이트웨이다. 키 접두어(live_sk_)와 상점 아이디를 모두 요구하고, 기록된 결제 출처로 라우팅하는 {@link
   * com.sairo.be.global.port.PaymentGatewayRouter}에서만 쓴다.
   */
  public static TossPaymentGateway live(TossProperties properties, ObjectMapper objectMapper) {
    return new TossPaymentGateway(properties, objectMapper, PgEnvironment.LIVE);
  }

  private TossPaymentGateway(
      TossProperties properties, ObjectMapper objectMapper, PgEnvironment environment) {
    String pattern =
        environment == PgEnvironment.LIVE ? "live_sk_[A-Za-z0-9_-]+" : "test_sk_[A-Za-z0-9_-]+";
    if (properties.secretKey() == null || !properties.secretKey().matches(pattern)) {
      throw new IllegalStateException(
          environment == PgEnvironment.LIVE
              ? "The LIVE Toss gateway requires a LIVE secret."
              : "The single-credential Toss gateway requires a TEST secret. LIVE requires "
                  + "routing by the recorded payment environment and merchant.");
    }
    if (environment == PgEnvironment.LIVE
        && (properties.merchantId() == null || properties.merchantId().isBlank())) {
      throw new IllegalStateException("The LIVE Toss gateway requires a merchant id.");
    }
    this.objectMapper = objectMapper;
    this.provenance =
        new PgProvenance(
            environment,
            properties.merchantId(),
            HmacSupport.sha256Hex("sairo:toss-credential:" + properties.secretKey()));
    this.baseUrl = stripTrailingSlash(properties.baseUrl());
    this.authorization =
        "Basic "
            + Base64.getEncoder()
                .encodeToString((properties.secretKey() + ":").getBytes(StandardCharsets.UTF_8));
    this.requestTimeout = orDefault(properties.requestTimeout(), Duration.ofSeconds(15));
    this.approvalTimeout = orDefault(properties.approvalTimeout(), Duration.ofSeconds(65));
    this.connectTimeout = orDefault(properties.connectTimeout(), Duration.ofSeconds(5));
    this.httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
  }

  @Override
  public PgProvenance provenance() {
    return provenance;
  }

  @Override
  public BillingKeyResult issueBillingKey(String authKey, String customerKey) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("authKey", authKey);
    body.put("customerKey", customerKey);
    Reply reply;
    try {
      reply = post("/v1/billing/authorizations/issue", body, null, requestTimeout);
    } catch (TossGatewayException e) {
      log.warn("Toss billing key issuance result unknown: reason=TRANSPORT_FAILURE");
      throw new PaymentGatewayUnavailableException("BILLING_KEY_ISSUE_UNCONFIRMED");
    }
    String code = reply.code("");
    if (reply.isAccessPolicyDenied()) {
      logAccessPolicyDenied("issueBillingKey", reply);
      throw new PaymentGatewayUnavailableException(
          ACCESS_POLICY_CODES.contains(code) ? code : "API_KEY_ACCESS_DENIED");
    }
    if (reply.status() != 200 || reply.body().path("billingKey").asString("").isBlank()) {
      if (reply.status() >= 400
          && reply.status() < 500
          && reply.status() != 408
          && reply.status() != 429
          && !UNDETERMINED_CODES.contains(code)) {
        String reason =
            BILLING_ISSUE_REJECTION_CODES.contains(code) ? code : "BILLING_KEY_ISSUE_FAILED";
        log.warn(
            "Toss billing key issuance rejected: status={}, reason={}", reply.status(), reason);
        throw new BillingKeyIssueException(reason);
      }
      log.warn("Toss billing key issuance result unknown: status={}", reply.status());
      throw new PaymentGatewayUnavailableException("BILLING_KEY_ISSUE_UNCONFIRMED");
    }
    JsonNode card = reply.body().path("card");
    String issuer = card.path("issuerCode").asString("");
    if (issuer.isBlank()) {
      issuer = reply.body().path("cardCompany").asString("");
    }
    String number = card.path("number").asString("");
    if (number.isBlank()) {
      number = reply.body().path("cardNumber").asString("");
    }
    return new BillingKeyResult(
        reply.body().path("billingKey").asString(), issuer, number, merchantId(reply.body()));
  }

  @Override
  public void deleteBillingKey(String billingKey) {
    Reply reply = send(newRequest("/v1/billing/" + encode(billingKey), requestTimeout).DELETE());
    if (reply.isAccessPolicyDenied()) {
      logAccessPolicyDenied("deleteBillingKey", reply);
    }
    String code = reply.code("UNKNOWN");
    boolean alreadyRemoved = reply.status() == 400 && "ALREADY_REMOVED_BILLING_KEY".equals(code);
    if (reply.status() != 200 && reply.status() != 404 && !alreadyRemoved) {
      throw new TossGatewayException("billing key delete failed: " + code);
    }
  }

  @Override
  public PaymentResult charge(ChargeCommand command) {
    return charge(command, () -> {});
  }

  @Override
  public PaymentResult charge(ChargeCommand command, Runnable beforeSending) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("amount", command.amount());
    body.put("customerKey", command.customerKey());
    body.put("orderId", command.orderId());
    body.put("orderName", command.orderName());
    Reply reply =
        post(
            "/v1/billing/" + encode(command.billingKey()),
            body,
            command.idempotencyKey(),
            approvalTimeout,
            beforeSending);
    if (reply.status() == 200) {
      String paymentKey = reply.body().path("paymentKey").asString(null);
      if ("DONE".equals(reply.body().path("status").asString(""))) {
        if (!matchesRequest(reply.body(), command.orderId(), command.amount())) {
          log.error("Toss approval response differs from the request: operation=charge");
          return new PaymentResult(
              PaymentStatus.VERIFYING, paymentKey, null, null, merchantId(reply.body()));
        }
        return new PaymentResult(
            PaymentStatus.SUCCEEDED,
            paymentKey,
            null,
            receiptUrl(reply.body()),
            merchantId(reply.body()),
            approvedAt(reply.body()));
      }
      return new PaymentResult(
          PaymentStatus.VERIFYING, paymentKey, null, null, merchantId(reply.body()));
    }
    return failureOrVerifying("charge", reply, null);
  }

  @Override
  public PaymentResult confirm(ConfirmCommand command) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("paymentKey", command.paymentKey());
    body.put("orderId", command.orderId());
    body.put("amount", command.amount());
    Reply reply =
        post("/v1/payments/confirm", body, "confirm-" + command.orderId(), approvalTimeout);
    if (reply.status() == 200) {
      String paymentKey = reply.body().path("paymentKey").asString(command.paymentKey());
      if ("DONE".equals(reply.body().path("status").asString(""))) {
        if (!matchesRequest(reply.body(), command.orderId(), command.amount())) {
          log.error("Toss approval response differs from the request: operation=confirm");
          return new PaymentResult(
              PaymentStatus.VERIFYING, paymentKey, null, null, merchantId(reply.body()));
        }
        return new PaymentResult(
            PaymentStatus.SUCCEEDED,
            paymentKey,
            null,
            receiptUrl(reply.body()),
            merchantId(reply.body()),
            approvedAt(reply.body()));
      }
      return new PaymentResult(
          PaymentStatus.VERIFYING, paymentKey, null, null, merchantId(reply.body()));
    }
    if ("ALREADY_PROCESSED_PAYMENT".equals(reply.code(""))) {
      return inquire(command.orderId(), command.amount());
    }
    return failureOrVerifying("confirm", reply, command.paymentKey());
  }

  private static boolean matchesRequest(JsonNode body, String orderId, Long amount) {
    JsonNode responseOrderId = body.path("orderId");
    if (!responseOrderId.isString() || !responseOrderId.asString().equals(orderId)) {
      return false;
    }
    if (amount == null) {
      return true;
    }
    JsonNode totalAmount = body.path("totalAmount");
    return totalAmount.isIntegralNumber() && totalAmount.asLong() == amount;
  }

  @Override
  public PaymentResult cancel(String paymentKey, String reason) {
    return cancel(new CancelCommand(paymentKey, reason, null, null));
  }

  @Override
  public PaymentResult cancel(CancelCommand command) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("cancelReason", command.reason());
    if (command.amount() != null) {
      body.put("cancelAmount", command.amount());
    }
    Reply reply =
        post(
            "/v1/payments/" + encode(command.paymentKey()) + "/cancel",
            body,
            command.idempotencyKey(),
            requestTimeout);
    if (reply.status() == 200) {
      String paymentKey = reply.body().path("paymentKey").asString(command.paymentKey());
      List<CancelRecord> cancels = cancels(reply.body());
      String cancelKey = cancels.isEmpty() ? null : cancels.getLast().transactionKey();
      return new PaymentResult(
          PaymentStatus.SUCCEEDED, cancelKey == null ? paymentKey : cancelKey, null);
    }
    return failureOrVerifying("cancel", reply, command.paymentKey());
  }

  @Override
  public PaymentResult inquire(String orderId) {
    return inquireChecked(orderId, null);
  }

  @Override
  public PaymentResult inquire(String orderId, long expectedAmount) {
    return inquireChecked(orderId, expectedAmount);
  }

  private PaymentResult inquireChecked(String orderId, Long expectedAmount) {
    Reply reply = send(newRequest("/v1/payments/orders/" + encode(orderId), requestTimeout).GET());
    if (reply.status() == 404) {
      return new PaymentResult(PaymentStatus.FAILED, null, ORDER_NOT_FOUND);
    }
    if (reply.status() != 200) {
      if (reply.isAccessPolicyDenied()) {
        logAccessPolicyDenied("inquire", reply);
      } else {
        logUndetermined("inquire", reply);
      }
      return new PaymentResult(PaymentStatus.VERIFYING, null, null);
    }
    String status = reply.body().path("status").asString("");
    String paymentKey = reply.body().path("paymentKey").asString(null);
    String merchantId = merchantId(reply.body());
    if ("DONE".equals(status)) {
      if (!matchesRequest(reply.body(), orderId, expectedAmount)) {
        log.error("Toss approval response differs from the request: operation=inquire");
        return new PaymentResult(PaymentStatus.VERIFYING, paymentKey, null, null, merchantId);
      }
      return new PaymentResult(
          PaymentStatus.SUCCEEDED,
          paymentKey,
          null,
          receiptUrl(reply.body()),
          merchantId,
          approvedAt(reply.body()));
    }
    if (FAILED_PAYMENT_STATUSES.contains(status)) {
      return new PaymentResult(PaymentStatus.FAILED, paymentKey, status, null, merchantId);
    }
    return new PaymentResult(
        PaymentStatus.VERIFYING,
        paymentKey,
        PARTIAL_CANCELED.equals(status) ? status : null,
        null,
        merchantId);
  }

  @Override
  public TransactionSnapshot lookup(String orderId) {
    Reply reply = send(newRequest("/v1/payments/orders/" + encode(orderId), requestTimeout).GET());
    if (reply.status() == 404) {
      return new TransactionSnapshot(PaymentStatus.FAILED, null, null);
    }
    if (reply.status() != 200) {
      if (reply.isAccessPolicyDenied()) {
        logAccessPolicyDenied("lookup", reply);
      } else {
        logUndetermined("lookup", reply);
      }
      return new TransactionSnapshot(PaymentStatus.VERIFYING, null, null);
    }
    String status = reply.body().path("status").asString("");
    if (APPROVED_STATUSES.contains(status)) {
      long total = reply.body().path("totalAmount").asLong(0);
      JsonNode balance = reply.body().path("balanceAmount");
      Long cancelled =
          balance.isNumber()
              ? Long.valueOf(total - balance.asLong())
              : "DONE".equals(status) ? Long.valueOf(0) : null;
      return new TransactionSnapshot(
          PaymentStatus.SUCCEEDED, total, cancelled, cancels(reply.body()));
    }
    if (FAILED_PAYMENT_STATUSES.contains(status)) {
      return new TransactionSnapshot(PaymentStatus.FAILED, null, null);
    }
    return new TransactionSnapshot(PaymentStatus.VERIFYING, null, null);
  }

  /** 한 페이지에 읽는 거래 수와 읽는 페이지 상한이다. 상한에 닿거나 커서가 나아가지 않으면 다 읽지 못한 것이므로 예외로 알려 대사를 실패로 남긴다. */
  static final int TRANSACTION_PAGE_SIZE = 1000;

  static final int TRANSACTION_MAX_PAGES = 20;

  private static final java.time.ZoneId KST = java.time.ZoneId.of("Asia/Seoul");
  private static final java.time.format.DateTimeFormatter TRANSACTION_TIME =
      java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

  @Override
  public List<ListedTransaction> listTransactions(Instant from, Instant to) {
    List<ListedTransaction> all = new ArrayList<>();
    String after = null;
    for (int page = 0; page < TRANSACTION_MAX_PAGES; page++) {
      String path =
          "/v1/transactions?startDate="
              + encode(TRANSACTION_TIME.format(java.time.LocalDateTime.ofInstant(from, KST)))
              + "&endDate="
              + encode(TRANSACTION_TIME.format(java.time.LocalDateTime.ofInstant(to, KST)))
              + "&limit="
              + TRANSACTION_PAGE_SIZE
              + (after == null ? "" : "&startingAfter=" + encode(after));
      Reply reply = send(newRequest(path, requestTimeout).GET());
      if (reply.status() != 200) {
        if (reply.isAccessPolicyDenied()) {
          logAccessPolicyDenied("transactions", reply);
        } else {
          logUndetermined("transactions", reply);
        }
        throw new TossGatewayException("transactions list failed: status=" + reply.status());
      }
      JsonNode items = reply.body();
      String pageStart = after;
      int count = 0;
      for (JsonNode item : items) {
        count++;
        String orderId = item.path("orderId").asString("");
        String transactionKey = item.path("transactionKey").asString("");
        if (!transactionKey.isBlank()) {
          after = transactionKey;
        }
        if (orderId.isBlank()) {
          continue;
        }
        all.add(
            new ListedTransaction(
                orderId,
                item.path("status").asString(""),
                item.path("amount").asLong(0),
                transactionKey.isBlank() ? null : transactionKey,
                transactedAt(item.path("transactionAt").asString(""))));
      }
      if (count < TRANSACTION_PAGE_SIZE) {
        return all;
      }
      if (after == null || after.equals(pageStart)) {
        log.warn("Toss transactions list cursor did not advance: page={}", page);
        throw new TossGatewayException("transactions list cursor did not advance");
      }
    }
    log.warn("Toss transactions list exceeded the page limit: pages={}", TRANSACTION_MAX_PAGES);
    throw new TossGatewayException("transactions list exceeded the page limit");
  }

  private static Instant transactedAt(String raw) {
    try {
      return java.time.OffsetDateTime.parse(raw).toInstant();
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * 결제 객체의 cancels 가운데 완료된 취소만 순서대로 돌려준다. 토스 문서의 cancelStatus는 DONE만 완료다. 빌링 결제는 cancelRequestId가 늘
   * null이고 멱등키도 응답에 없으므로, 요청 때 보낸 cancelReason을 함께 담아 환불별로 가릴 수 있게 한다.
   */
  private static List<CancelRecord> cancels(JsonNode payment) {
    List<CancelRecord> cancels = new ArrayList<>();
    for (JsonNode cancel : payment.path("cancels")) {
      String cancelStatus = cancel.path("cancelStatus").asString("DONE");
      if (!"DONE".equals(cancelStatus)) {
        continue;
      }
      String transactionKey = cancel.path("transactionKey").asString("");
      String reason = cancel.path("cancelReason").asString("");
      cancels.add(
          new CancelRecord(
              cancel.path("cancelAmount").asLong(0),
              transactionKey.isBlank() ? null : transactionKey,
              reason.isBlank() ? null : reason));
    }
    return cancels;
  }

  private PaymentResult failureOrVerifying(String operation, Reply reply, String paymentKey) {
    if (reply.isAccessPolicyDenied()) {
      logAccessPolicyDenied(operation, reply);
      return new PaymentResult(PaymentStatus.VERIFYING, paymentKey, null);
    }
    boolean undetermined =
        reply.status() >= 500
            || reply.status() == 408
            || reply.status() == 429
            || UNDETERMINED_CODES.contains(reply.code(""));
    if (undetermined) {
      logUndetermined(operation, reply);
      return new PaymentResult(PaymentStatus.VERIFYING, paymentKey, null);
    }
    return new PaymentResult(PaymentStatus.FAILED, paymentKey, reply.code("UNKNOWN"));
  }

  /** 서버 오류·요청 과다·처리 중 응답처럼 결과를 알 수 없는 응답이다. 결제 키·주문 번호·응답 본문은 남기지 않는다. */
  private static void logUndetermined(String operation, Reply reply) {
    log.warn(
        "Toss API response undetermined: operation={}, status={}, reason={}",
        operation,
        reply.status(),
        reply.code("UNKNOWN"));
  }

  private static void logAccessPolicyDenied(String operation, Reply reply) {
    log.error(
        "Toss API key access policy denied: operation={}, status={}, reason={}",
        operation,
        reply.status(),
        ACCESS_POLICY_CODES.contains(reply.code("")) ? reply.code("") : "UNKNOWN");
  }

  private Reply post(String path, Object body, String idempotencyKey, Duration timeout) {
    return post(path, body, idempotencyKey, timeout, () -> {});
  }

  private Reply post(
      String path, Object body, String idempotencyKey, Duration timeout, Runnable beforeSending) {
    String json = objectMapper.writeValueAsString(body);
    HttpRequest.Builder builder =
        newRequest(path, timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
    if (idempotencyKey != null && !idempotencyKey.isBlank()) {
      builder.header("Idempotency-Key", idempotencyKey);
    }
    return send(builder, beforeSending);
  }

  private HttpRequest.Builder newRequest(String path, Duration timeout) {
    return HttpRequest.newBuilder(URI.create(baseUrl + path))
        .timeout(timeout)
        .header("Authorization", authorization)
        .header("Accept", "application/json");
  }

  /**
   * 요청을 보내고 응답 본문까지 받는다. HttpRequest의 시간 제한은 응답 헤더까지만 걸리므로, 본문 수신까지 포함한 전체 대기를 연결 제한과 요청 제한을 더한
   * 시간으로 묶는다. 넘기면 요청을 취소하고 결과를 모르는 실패로 던진다. 환불 취소는 이 호출을 청구서 잠금과 DB 트랜잭션 안에서 하므로 상한이 없으면 잠금과 연결이 계속
   * 묶인다.
   */
  private Reply send(HttpRequest.Builder builder) {
    return send(builder, () -> {});
  }

  private Reply send(HttpRequest.Builder builder, Runnable beforeSending) {
    HttpRequest request = builder.build();
    Duration total = connectTimeout.plus(request.timeout().orElse(requestTimeout));
    beforeSending.run();
    CompletableFuture<HttpResponse<String>> pending =
        httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    try {
      HttpResponse<String> response = pending.get(total.toMillis(), TimeUnit.MILLISECONDS);
      return new Reply(response.statusCode(), parse(response.body()));
    } catch (TimeoutException e) {
      pending.cancel(true);
      throw new TossGatewayException("payment gateway call timed out", e);
    } catch (ExecutionException e) {
      throw new TossGatewayException("payment gateway call failed", e.getCause());
    } catch (InterruptedException e) {
      pending.cancel(true);
      Thread.currentThread().interrupt();
      throw new TossGatewayException("payment gateway call interrupted", e);
    }
  }

  private JsonNode parse(String raw) {
    if (raw == null || raw.isBlank()) {
      return objectMapper.createObjectNode();
    }
    try {
      return objectMapper.readTree(raw);
    } catch (RuntimeException e) {
      return objectMapper.createObjectNode();
    }
  }

  private static String encode(String segment) {
    return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
  }

  // 요청 또는 재조회 시각으로 승인 시각을 추정하지 않는다.
  private static Instant approvedAt(JsonNode body) {
    String value = body.path("approvedAt").asString(null);
    if (value == null) {
      return null;
    }
    try {
      return OffsetDateTime.parse(value).toInstant();
    } catch (DateTimeParseException ignored) {
      return null;
    }
  }

  private static String merchantId(JsonNode body) {
    String value = body.path("mId").asString("");
    return value.isBlank() || value.length() > 100 ? null : value;
  }

  private static String receiptUrl(JsonNode payment) {
    String value = payment.path("receipt").path("url").asString("");
    if (value.isBlank()
        || value.length() > 2048
        || value.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
      return null;
    }
    try {
      URI url = URI.create(value);
      String host = url.getHost();
      if (!"https".equalsIgnoreCase(url.getScheme())
          || host == null
          || url.getUserInfo() != null
          || url.getPort() != -1 && url.getPort() != 443
          || !("tosspayments.com".equalsIgnoreCase(host)
              || host.toLowerCase(java.util.Locale.ROOT).endsWith(".tosspayments.com"))) {
        return null;
      }
      return value;
    } catch (IllegalArgumentException ignored) {
      return null;
    }
  }

  private static String stripTrailingSlash(String url) {
    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }

  private static Duration orDefault(Duration value, Duration fallback) {
    return value == null ? fallback : value;
  }

  private record Reply(int status, JsonNode body) {

    boolean isAccessPolicyDenied() {
      return status == 401 || ACCESS_POLICY_CODES.contains(code(""));
    }

    String code(String fallback) {
      String code = body.path("code").asString("");
      return code.isBlank() ? fallback : code;
    }
  }
}
