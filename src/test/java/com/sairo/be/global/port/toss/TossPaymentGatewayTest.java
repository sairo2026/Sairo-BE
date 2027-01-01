package com.sairo.be.global.port.toss;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.BillingKeyIssueException;
import com.sairo.be.global.port.PaymentGateway.BillingKeyResult;
import com.sairo.be.global.port.PaymentGateway.CancelCommand;
import com.sairo.be.global.port.PaymentGateway.CancelRecord;
import com.sairo.be.global.port.PaymentGateway.ChargeCommand;
import com.sairo.be.global.port.PaymentGateway.ConfirmCommand;
import com.sairo.be.global.port.PaymentGateway.PaymentGatewayUnavailableException;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGateway.TransactionSnapshot;
import com.sairo.be.global.port.PgEnvironment;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

class TossPaymentGatewayTest {

  private record Captured(
      String method, String path, String authorization, String idempotencyKey, String body) {}

  private HttpServer server;
  private final List<Captured> captured = new CopyOnWriteArrayList<>();
  private volatile int nextStatus = 200;
  private volatile String nextBody = "{}";
  private volatile java.util.function.UnaryOperator<String> bodyByQuery;
  private final java.util.concurrent.ConcurrentLinkedQueue<Object[]> script =
      new java.util.concurrent.ConcurrentLinkedQueue<>();
  private TossPaymentGateway gateway;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          String body =
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          captured.add(
              new Captured(
                  exchange.getRequestMethod(),
                  exchange.getRequestURI().getRawPath(),
                  exchange.getRequestHeaders().getFirst("Authorization"),
                  exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                  body));
          java.util.function.UnaryOperator<String> byQuery = bodyByQuery;
          Object[] scripted = script.poll();
          int replyStatus = scripted == null ? nextStatus : (Integer) scripted[0];
          String reply =
              scripted != null
                  ? (String) scripted[1]
                  : byQuery == null
                      ? nextBody
                      : byQuery.apply(String.valueOf(exchange.getRequestURI().getRawQuery()));
          byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(replyStatus, bytes.length == 0 ? -1 : bytes.length);
          if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
          }
          exchange.close();
        });
    server.start();
    gateway = gatewayFor("http://127.0.0.1:" + server.getAddress().getPort() + "/");
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private static TossPaymentGateway gatewayFor(String baseUrl) {
    return new TossPaymentGateway(
        new TossProperties(
            "test_sk_fake", baseUrl, Duration.ofSeconds(1), Duration.ofSeconds(2), null, null),
        JsonMapper.builder().build());
  }

  private void thenRespond(int status, String body) {
    script.add(new Object[] {status, body});
  }

  private void respond(int status, String body) {
    nextStatus = status;
    nextBody = body;
  }

  private Captured last() {
    return captured.get(captured.size() - 1);
  }

  @Test
  void 단일_게이트웨이는_라이브와_다른_종류의_키를_거부한다() {
    for (String credential : List.of("live_sk_fake", "live_gsk_fake", "test_ck_fake")) {
      var properties =
          new TossProperties(
              credential,
              "http://127.0.0.1:" + server.getAddress().getPort(),
              Duration.ofSeconds(1),
              Duration.ofSeconds(2),
              null,
              null);

      assertThatThrownBy(() -> new TossPaymentGateway(properties, JsonMapper.builder().build()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("LIVE requires routing")
          .hasMessageNotContaining(credential);
    }
    assertThat(captured).isEmpty();
  }

  @Test
  void 라이브_게이트웨이는_라이브_키와_상점_아이디를_모두_요구한다() {
    var base = "http://127.0.0.1:" + server.getAddress().getPort();
    var timeout = Duration.ofSeconds(1);
    for (String credential : List.of("test_sk_fake", "live_gsk_fake", "live_ck_fake", "", "x")) {
      var properties = new TossProperties(credential, base, timeout, timeout, null, "mid_live");
      assertThatThrownBy(() -> TossPaymentGateway.live(properties, JsonMapper.builder().build()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageNotContaining(credential.isEmpty() ? "\u0000" : credential);
    }
    for (String merchant : new String[] {null, "", "  "}) {
      var properties = new TossProperties("live_sk_fake", base, timeout, timeout, null, merchant);
      assertThatThrownBy(() -> TossPaymentGateway.live(properties, JsonMapper.builder().build()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("merchant");
    }
    assertThat(captured).isEmpty();
  }

  @Test
  void 라이브_게이트웨이의_출처는_LIVE이고_지문에_비밀_키를_담지_않는다() {
    var properties =
        new TossProperties(
            "live_sk_fake",
            "http://127.0.0.1:" + server.getAddress().getPort(),
            Duration.ofSeconds(1),
            Duration.ofSeconds(2),
            null,
            "mid_live");

    var provenance = TossPaymentGateway.live(properties, JsonMapper.builder().build()).provenance();

    assertThat(provenance.environment()).isEqualTo(PgEnvironment.LIVE);
    assertThat(provenance.merchantId()).isEqualTo("mid_live");
    assertThat(provenance.credentialRef()).hasSize(64).doesNotContain("live_sk_fake");
    assertThat(provenance.credentialRef()).isNotEqualTo(gateway.provenance().credentialRef());
  }

  @Test
  void 단일_게이트웨이의_출처는_TEST이고_지문에_비밀_키를_담지_않는다() {
    var properties =
        new TossProperties(
            "test_sk_fake",
            "http://127.0.0.1:" + server.getAddress().getPort(),
            Duration.ofSeconds(1),
            Duration.ofSeconds(2),
            null,
            "configured-mid");

    var provenance = new TossPaymentGateway(properties, JsonMapper.builder().build()).provenance();

    assertThat(provenance.environment()).isEqualTo(PgEnvironment.TEST);
    assertThat(provenance.merchantId()).isEqualTo("configured-mid");
    assertThat(provenance.credentialRef()).hasSize(64).doesNotContain("test_sk_fake");
    assertThat(gateway.provenance().merchantId()).isNull();
    assertThat(gateway.provenance().credentialRef()).isEqualTo(provenance.credentialRef());
  }

  @Test
  void 승인과_지연_재조회에서_원승인_시각을_같이_보존한다() {
    respond(
        200,
        """
        {"paymentKey":"pk_1","status":"DONE","orderId":"order-1","totalAmount":100,
         "approvedAt":"2027-01-01T00:00:01+09:00"}
        """);
    Instant expected = Instant.parse("2026-12-31T15:00:01Z");
    assertThat(
            gateway
                .charge(new ChargeCommand("bk", "ck", "order-1", 100, "상품", "idem-1"))
                .approvedAt())
        .isEqualTo(expected);
    assertThat(gateway.inquire("order-1", 100).approvedAt()).isEqualTo(expected);
    assertThat(gateway.inquire("order-1", 101).approvedAt()).isNull();
  }

  @Test
  void 승인_시각이_비었거나_시차가_없으면_재조회_시각을_대입하지_않는다() {
    for (String value : new String[] {"null", "\"2027-01-01T00:00:00\"", "\"bad\""}) {
      respond(
          200,
          """
          {"paymentKey":"pk_1","status":"DONE","orderId":"order-1","totalAmount":100,"approvedAt":%s}
          """
              .formatted(value));
      assertThat(gateway.inquire("order-1", 100).approvedAt()).isNull();
    }
  }

  @Test
  void 응답의_상점_아이디를_결과에_담는다() {
    respond(
        200,
        "{\"mId\":\"tosspayments\",\"billingKey\":\"bk_1\",\"card\":{\"number\":\"4330****\"}}");
    assertThat(gateway.issueBillingKey("auth-1", "customer-key-0000000001").merchantId())
        .isEqualTo("tosspayments");

    respond(
        200,
        "{\"mId\":\"tosspayments\",\"paymentKey\":\"pk_1\",\"status\":\"DONE\","
            + "\"orderId\":\"order-1\",\"totalAmount\":100}");
    assertThat(
            gateway
                .charge(new ChargeCommand("bk", "ck", "order-1", 100, "상품", "idem-1"))
                .merchantId())
        .isEqualTo("tosspayments");
    assertThat(gateway.inquire("order-1").merchantId()).isEqualTo("tosspayments");

    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\","
            + "\"totalAmount\":100}");
    assertThat(gateway.inquire("order-1").merchantId()).isNull();
  }

  @Test
  void 빌링키_발급은_인증키와_고객키를_보내고_카드_정보를_돌려준다() {
    respond(
        200,
        "{\"billingKey\":\"bk_1\",\"customerKey\":\"ck\",\"card\":{\"issuerCode\":\"11\","
            + "\"number\":\"43301234****123*\"}}");

    BillingKeyResult result = gateway.issueBillingKey("auth-1", "customer-key-0000000001");

    assertThat(result.billingKey()).isEqualTo("bk_1");
    assertThat(result.cardIssuer()).isEqualTo("11");
    assertThat(result.maskedCardNumber()).isEqualTo("43301234****123*");
    assertThat(last().method()).isEqualTo("POST");
    assertThat(last().path()).isEqualTo("/v1/billing/authorizations/issue");
    assertThat(last().authorization())
        .isEqualTo(
            "Basic "
                + Base64.getEncoder()
                    .encodeToString("test_sk_fake:".getBytes(StandardCharsets.UTF_8)));
    assertThat(last().body())
        .contains("\"authKey\":\"auth-1\"")
        .contains("\"customerKey\":\"customer-key-0000000001\"");
  }

  @Test
  void 빌링키_발급_실패는_오류코드를_담은_예외로_바뀐다() {
    respond(400, "{\"code\":\"INVALID_AUTH_KEY\",\"message\":\"bad\"}");

    assertThatThrownBy(() -> gateway.issueBillingKey("auth-1", "customer-key-0000000001"))
        .isInstanceOf(BillingKeyIssueException.class)
        .hasMessage("INVALID_AUTH_KEY");
  }

  @Test
  void 자동결제_승인은_멱등키_헤더와_주문_정보를_보낸다() {
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-000001\","
            + "\"totalAmount\":39900}");

    PaymentResult result =
        gateway.charge(
            new ChargeCommand(
                "bk/1", "customer-key-0000000001", "order-000001", 39_900, "사이로 월 구독", "idem-1"));

    assertThat(result).isEqualTo(new PaymentResult(PaymentStatus.SUCCEEDED, "pk_1", null));
    assertThat(last().path()).isEqualTo("/v1/billing/bk%2F1");
    assertThat(last().idempotencyKey()).isEqualTo("idem-1");
    assertThat(last().body())
        .contains("\"amount\":39900")
        .contains("\"orderId\":\"order-000001\"")
        .contains("\"orderName\":\"사이로 월 구독\"")
        .contains("\"customerKey\":\"customer-key-0000000001\"");
  }

  @Test
  void 승인_응답의_금액이나_주문번호가_요청과_다르면_성공으로_보지_않고_확인_중으로_둔다() {
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\",\"totalAmount\":1}");
    PaymentResult charged =
        gateway.charge(new ChargeCommand("bk", "ck", "order-1", 39_900, "상품", "idem-1"));
    assertThat(charged.status()).isEqualTo(PaymentStatus.VERIFYING);

    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"other\",\"totalAmount\":39900}");
    PaymentResult otherOrder =
        gateway.charge(new ChargeCommand("bk", "ck", "order-1", 39_900, "상품", "idem-2"));
    assertThat(otherOrder.status()).isEqualTo(PaymentStatus.VERIFYING);

    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\",\"totalAmount\":2}");
    PaymentResult confirmed = gateway.confirm(new ConfirmCommand("pk_1", "order-1", 39_900));
    assertThat(confirmed.status()).isEqualTo(PaymentStatus.VERIFYING);

    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\",\"totalAmount\":39900}");
    assertThat(
            gateway
                .charge(new ChargeCommand("bk", "ck", "order-1", 39_900, "상품", "idem-3"))
                .status())
        .isEqualTo(PaymentStatus.SUCCEEDED);
    assertThat(gateway.confirm(new ConfirmCommand("pk_1", "order-1", 39_900)).status())
        .isEqualTo(PaymentStatus.SUCCEEDED);
  }

  @Test
  void 승인_응답에_주문번호나_금액이_없으면_확정하지_않고_확인_중으로_둔다() {
    respond(200, "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"totalAmount\":39900}");
    assertThat(
            gateway
                .charge(new ChargeCommand("bk", "ck", "order-1", 39_900, "상품", "idem-1"))
                .status())
        .isEqualTo(PaymentStatus.VERIFYING);

    respond(200, "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\"}");
    assertThat(gateway.confirm(new ConfirmCommand("pk_1", "order-1", 39_900)).status())
        .isEqualTo(PaymentStatus.VERIFYING);

    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\","
            + "\"totalAmount\":\"39900\"}");
    assertThat(gateway.confirm(new ConfirmCommand("pk_1", "order-1", 39_900)).status())
        .isEqualTo(PaymentStatus.VERIFYING);

    respond(200, "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\"}");
    assertThat(gateway.inquire("order-1").status()).isEqualTo(PaymentStatus.VERIFYING);
  }

  @Test
  void 주문_조회는_응답의_주문번호가_다르면_성공으로_보지_않고_금액을_알면_금액도_대조한다() {
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"other\","
            + "\"totalAmount\":39900}");
    assertThat(gateway.inquire("order-1", 39_900).status()).isEqualTo(PaymentStatus.VERIFYING);

    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\","
            + "\"totalAmount\":100}");
    assertThat(gateway.inquire("order-1", 39_900).status()).isEqualTo(PaymentStatus.VERIFYING);

    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\","
            + "\"totalAmount\":39900}");
    assertThat(gateway.inquire("order-1", 39_900).status()).isEqualTo(PaymentStatus.SUCCEEDED);
  }

  @Test
  void 이미_처리된_결제의_확정은_조회_응답의_금액과_주문번호도_대조한다() {
    thenRespond(409, "{\"code\":\"ALREADY_PROCESSED_PAYMENT\"}");
    thenRespond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\","
            + "\"totalAmount\":1}");
    assertThat(gateway.confirm(new ConfirmCommand("pk_1", "order-1", 39_900)).status())
        .isEqualTo(PaymentStatus.VERIFYING);
    assertThat(last().path()).isEqualTo("/v1/payments/orders/order-1");

    thenRespond(409, "{\"code\":\"ALREADY_PROCESSED_PAYMENT\"}");
    thenRespond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\","
            + "\"totalAmount\":39900}");
    assertThat(gateway.confirm(new ConfirmCommand("pk_1", "order-1", 39_900)).status())
        .isEqualTo(PaymentStatus.SUCCEEDED);
  }

  @Test
  void 승인된_카드_매출전표_링크만_결제_결과에_포함한다() {
    String receipt = "https://dashboard.tosspayments.com/sales-slip?transactionId=example";
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\","
            + "\"totalAmount\":100,\"receipt\":{\"url\":\""
            + receipt
            + "\"}}");
    PaymentResult approved =
        gateway.charge(new ChargeCommand("bk", "ck", "order-1", 100, "상품", "idem-1"));
    assertThat(approved.receiptUrl()).isEqualTo(receipt);

    for (String rejected :
        List.of(
            "javascript:alert(1)",
            "https://dashboard.tosspayments.com.evil.example/sales-slip",
            "https://user@dashboard.tosspayments.com/sales-slip",
            "https://dashboard.tosspayments.com:444/sales-slip",
            "https://dashboard.tosspayments.com/" + "a".repeat(2050))) {
      respond(
          200,
          "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\","
              + "\"receipt\":{\"url\":\""
              + rejected
              + "\"}}");
      assertThat(gateway.inquire("order-1").receiptUrl()).isNull();
    }

    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"ABORTED\",\"receipt\":{\"url\":\""
            + receipt
            + "\"}}");
    PaymentResult failed = gateway.inquire("order-1");
    assertThat(failed.receiptUrl()).isNull();
  }

  @Test
  void 일반_결제_확정도_승인_응답의_매출전표_링크를_전달한다() {
    String receipt = "https://merchants.tosspayments.com/web/serve/merchant/test/receipt/1";
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-1\","
            + "\"totalAmount\":100,\"receipt\":{\"url\":\""
            + receipt
            + "\"}}");

    PaymentResult confirmed = gateway.confirm(new ConfirmCommand("pk_1", "order-1", 100));

    assertThat(confirmed.receiptUrl()).isEqualTo(receipt);
  }

  @Test
  void 자동결제_승인이_거절되면_실패와_오류코드를_돌려준다() {
    respond(403, "{\"code\":\"REJECT_CARD_PAYMENT\",\"message\":\"한도 초과\"}");

    PaymentResult result =
        gateway.charge(new ChargeCommand("bk", "ck", "order-000001", 100, "상품", "idem-2"));

    assertThat(result)
        .isEqualTo(new PaymentResult(PaymentStatus.FAILED, null, "REJECT_CARD_PAYMENT"));
  }

  private static final String ACCESS_DENIED =
      "{\"code\":\"API_KEY_ACCESS_DENIED\",\"message\":\"API 키 접근 정책에 의해 허용되지 않은 요청입니다. 요청 IP:"
          + " 203.0.113.7\"}";

  @Test
  void API_키_접근_정책_거절은_승인에서_확정_실패가_아니라_확인_중이다() {
    respond(403, ACCESS_DENIED);

    PaymentResult result =
        gateway.charge(new ChargeCommand("bk", "ck", "order-000001", 100, "상품", "idem-4"));

    assertThat(result.status()).isEqualTo(PaymentStatus.VERIFYING);
    assertThat(result.failureCode()).isNull();
  }

  @Test
  void API_키_접근_정책_거절은_취소와_조회에서도_확인_중이다() {
    respond(403, ACCESS_DENIED);

    assertThat(gateway.cancel(new CancelCommand("pk_1", "사유", null, "idem-5")).status())
        .isEqualTo(PaymentStatus.VERIFYING);
    assertThat(gateway.inquire("order-000001").status()).isEqualTo(PaymentStatus.VERIFYING);
    assertThat(gateway.lookup("order-000001").status()).isEqualTo(PaymentStatus.VERIFYING);
  }

  @Test
  void API_키_접근_정책_거절은_빌링키_발급에서_카드_실패와_다른_예외다() {
    respond(403, ACCESS_DENIED);

    assertThatThrownBy(() -> gateway.issueBillingKey("auth-1", "customer-key-0000000001"))
        .isInstanceOf(PaymentGatewayUnavailableException.class)
        .hasMessage("API_KEY_ACCESS_DENIED");
  }

  @Test
  void 빌링키_발급은_명확한_카드_거절과_발급_결과_미확인을_구분한다() {
    respond(400, "{\"code\":\"NOT_SUPPORTED_CARD_TYPE\",\"message\":\"provider text\"}");
    assertThatThrownBy(() -> gateway.issueBillingKey("auth-1", "customer-key-0000000001"))
        .isInstanceOf(BillingKeyIssueException.class)
        .hasMessage("NOT_SUPPORTED_CARD_TYPE");

    respond(400, "{\"code\":\"UNLISTED_PROVIDER_CODE\",\"message\":\"provider text\"}");
    assertThatThrownBy(() -> gateway.issueBillingKey("auth-1", "customer-key-0000000001"))
        .isInstanceOf(BillingKeyIssueException.class)
        .hasMessage("BILLING_KEY_ISSUE_FAILED");

    respond(429, "{}");
    assertThatThrownBy(() -> gateway.issueBillingKey("auth-1", "customer-key-0000000001"))
        .isInstanceOf(PaymentGatewayUnavailableException.class)
        .hasMessage("BILLING_KEY_ISSUE_UNCONFIRMED");

    respond(500, "{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\"}");
    assertThatThrownBy(() -> gateway.issueBillingKey("auth-1", "customer-key-0000000001"))
        .isInstanceOf(PaymentGatewayUnavailableException.class)
        .hasMessage("BILLING_KEY_ISSUE_UNCONFIRMED");

    respond(200, "{}");
    assertThatThrownBy(() -> gateway.issueBillingKey("auth-1", "customer-key-0000000001"))
        .isInstanceOf(PaymentGatewayUnavailableException.class)
        .hasMessage("BILLING_KEY_ISSUE_UNCONFIRMED");
  }

  @Test
  void 서버_오류와_처리_중_응답은_확인_중으로_본다() {
    respond(500, "{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\"}");
    assertThat(
            gateway
                .charge(new ChargeCommand("bk", "ck", "order-000001", 100, "상품", "idem-3"))
                .status())
        .isEqualTo(PaymentStatus.VERIFYING);

    respond(409, "{\"code\":\"IDEMPOTENT_REQUEST_PROCESSING\"}");
    assertThat(
            gateway
                .charge(new ChargeCommand("bk", "ck", "order-000001", 100, "상품", "idem-3"))
                .status())
        .isEqualTo(PaymentStatus.VERIFYING);

    respond(200, "{\"paymentKey\":\"pk\",\"status\":\"IN_PROGRESS\"}");
    assertThat(
            gateway
                .charge(new ChargeCommand("bk", "ck", "order-000001", 100, "상품", "idem-3"))
                .status())
        .isEqualTo(PaymentStatus.VERIFYING);
  }

  @Test
  void 주문_조회_자체가_실패하면_결제_실패가_아니라_확인_중이다() {
    for (int status : new int[] {400, 401, 408, 409, 429, 500, 503}) {
      respond(status, "{\"code\":\"INVALID_REQUEST\"}");

      assertThat(gateway.inquire("order-000001").status()).isEqualTo(PaymentStatus.VERIFYING);
      assertThat(gateway.inquire("order-000001", 100).status()).isEqualTo(PaymentStatus.VERIFYING);
    }
  }

  @Test
  void 승인_요청의_시간_초과와_이미_승인된_주문번호는_확인_중으로_본다() {
    ChargeCommand command = new ChargeCommand("bk", "ck", "order-000001", 100, "상품", "idem-3");
    respond(408, "{}");
    assertThat(gateway.charge(command).status()).isEqualTo(PaymentStatus.VERIFYING);

    respond(400, "{\"code\":\"DUPLICATED_ORDER_ID\"}");
    assertThat(gateway.charge(command).status()).isEqualTo(PaymentStatus.VERIFYING);

    respond(400, "{\"code\":\"ALREADY_PROCESSED_PAYMENT\"}");
    assertThat(gateway.charge(command).status()).isEqualTo(PaymentStatus.VERIFYING);
  }

  @Test
  void 전송_직전_확인이_거절하면_승인_요청을_보내지_않는다() {
    ChargeCommand command = new ChargeCommand("bk", "ck", "order-000001", 100, "상품", "idem-3");
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-000001\",\"totalAmount\":100}");
    IllegalStateException refused = new IllegalStateException("기한이 지남");

    assertThatThrownBy(
            () ->
                gateway.charge(
                    command,
                    () -> {
                      throw refused;
                    }))
        .isSameAs(refused);
    assertThat(captured).isEmpty();

    java.util.List<Integer> sentWhenChecked = new java.util.ArrayList<>();
    assertThat(gateway.charge(command, () -> sentWhenChecked.add(captured.size())).status())
        .isEqualTo(PaymentStatus.SUCCEEDED);
    assertThat(sentWhenChecked).containsExactly(0);
    assertThat(captured).hasSize(1);
  }

  @Test
  void 연결할_수_없으면_예외를_던져_호출자가_확인_중으로_처리하게_한다() {
    TossPaymentGateway unreachable = gatewayFor("http://127.0.0.1:1/");

    assertThatThrownBy(
            () ->
                unreachable.charge(
                    new ChargeCommand("bk", "ck", "order-000001", 100, "상품", "idem-4")))
        .isInstanceOf(TossGatewayException.class);
  }

  @Test
  void 응답_본문이_중간에_멈추면_연결_제한과_요청_제한을_더한_시간_안에_예외로_끝난다() throws IOException {
    HttpServer stalling = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    stalling.createContext(
        "/",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, 1_000);
          exchange.getResponseBody().write("{\"status\":".getBytes(StandardCharsets.UTF_8));
          exchange.getResponseBody().flush();
          try {
            Thread.sleep(12_000);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          exchange.close();
        });
    stalling.start();
    try {
      TossPaymentGateway stalled =
          gatewayFor("http://127.0.0.1:" + stalling.getAddress().getPort() + "/");
      long started = System.nanoTime();

      assertThatThrownBy(
              () -> stalled.cancel(new CancelCommand("pay-1", "사이로 구독 이용료 환불", 1_000L, "idem-1")))
          .isInstanceOf(TossGatewayException.class);

      // 이 시험 설정의 연결 제한 1초 + 요청 제한 2초 = 3초 안에 끝난다. 상한이 없으면 서버가 12초 동안 붙잡는다.
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(8));
    } finally {
      stalling.stop(0);
    }
  }

  @Test
  void 결제_취소는_사유와_금액과_멱등키를_보낸다() {
    respond(200, "{\"paymentKey\":\"pk_1\",\"status\":\"CANCELED\"}");

    PaymentResult result = gateway.cancel(new CancelCommand("pk_1", "고객 요청", 10_000L, "idem-5"));

    assertThat(result.status()).isEqualTo(PaymentStatus.SUCCEEDED);
    assertThat(last().path()).isEqualTo("/v1/payments/pk_1/cancel");
    assertThat(last().idempotencyKey()).isEqualTo("idem-5");
    assertThat(last().body()).contains("\"cancelReason\":\"고객 요청\"").contains("10000");
  }

  @Test
  void 일부만_취소된_주문의_조회는_확정하지_않고_일부_취소임을_알린다() {
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"PARTIAL_CANCELED\",\"orderId\":\"order-1\","
            + "\"totalAmount\":39900,\"balanceAmount\":29900}");

    PaymentResult found = gateway.inquire("order-1", 39_900);

    assertThat(found.status()).isEqualTo(PaymentStatus.VERIFYING);
    assertThat(found.failureCode()).isEqualTo(PaymentGateway.PARTIAL_CANCELED);
  }

  @Test
  void 결제_취소_성공은_마지막_취소_거래_키를_돌려준다() {
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"PARTIAL_CANCELED\",\"totalAmount\":39900,"
            + "\"balanceAmount\":19900,\"cancels\":[{\"cancelAmount\":10000,\"transactionKey\":\"tx_1\","
            + "\"cancelStatus\":\"DONE\"},{\"cancelAmount\":10000,\"transactionKey\":\"tx_2\","
            + "\"cancelStatus\":\"DONE\"}]}");

    PaymentResult result = gateway.cancel(new CancelCommand("pk_1", "사유", 10_000L, "idem-7"));

    assertThat(result).isEqualTo(new PaymentResult(PaymentStatus.SUCCEEDED, "tx_2", null));
  }

  @Test
  void 대사_조회는_취소_누계와_완료된_취소_거래를_돌려준다() {
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"CANCELED\",\"totalAmount\":39900,"
            + "\"balanceAmount\":0,\"cancels\":[{\"cancelAmount\":39900,\"transactionKey\":\"tx_9\","
            + "\"cancelStatus\":\"DONE\"}]}");

    TransactionSnapshot snapshot = gateway.lookup("order-000001");

    assertThat(snapshot.status()).isEqualTo(PaymentStatus.SUCCEEDED);
    assertThat(snapshot.approvedAmount()).isEqualTo(39_900L);
    assertThat(snapshot.cancelledAmount()).isEqualTo(39_900L);
    assertThat(snapshot.cancels()).containsExactly(new CancelRecord(39_900L, "tx_9"));
    assertThat(snapshot.lastCancelTransactionKey()).isEqualTo("tx_9");
  }

  @ParameterizedTest
  @CsvSource(
      nullValues = "없음",
      value = {"CANCELED,없음", "PARTIAL_CANCELED,없음", "DONE,0"})
  void 대사_조회는_취소된_결제의_잔액이_응답에_없으면_취소액을_모른다고_알린다(String status, Long cancelled) {
    respond(200, "{\"paymentKey\":\"pk_1\",\"status\":\"" + status + "\",\"totalAmount\":39900}");

    TransactionSnapshot snapshot = gateway.lookup("order-000001");

    assertThat(snapshot.status()).isEqualTo(PaymentStatus.SUCCEEDED);
    assertThat(snapshot.approvedAmount()).isEqualTo(39_900L);
    assertThat(snapshot.cancelledAmount()).isEqualTo(cancelled);
  }

  @Test
  void 대사_조회는_취소마다_요청_때_보낸_취소_사유를_함께_돌려준다() {
    respond(
        200,
        "{\"paymentKey\":\"pk_1\",\"status\":\"PARTIAL_CANCELED\",\"totalAmount\":30000,"
            + "\"balanceAmount\":22000,\"cancels\":[{\"cancelAmount\":3000,\"transactionKey\":\"tx_1\",\"cancelReason\":\"사이로"
            + " 구독 이용료 환불 [환불 R1-aaaaaaaa]\",\"cancelStatus\":\"DONE\"},"
            + "{\"cancelAmount\":5000,\"transactionKey\":\"tx_2\",\"cancelStatus\":\"DONE\"}]}");

    TransactionSnapshot snapshot = gateway.lookup("order-000001");

    assertThat(snapshot.cancels())
        .containsExactly(
            new CancelRecord(3_000L, "tx_1", "사이로 구독 이용료 환불 [환불 R1-aaaaaaaa]"),
            new CancelRecord(5_000L, "tx_2", null));
  }

  @Test
  void 전액_취소는_취소_금액을_보내지_않는다() {
    respond(200, "{\"paymentKey\":\"pk_1\",\"status\":\"CANCELED\"}");

    gateway.cancel("pk_1", "중복 결제");

    assertThat(last().body()).doesNotContain("cancelAmount");
  }

  @Test
  void 이미_취소된_결제는_실패로_돌려준다() {
    respond(400, "{\"code\":\"ALREADY_CANCELED_PAYMENT\"}");

    PaymentResult result = gateway.cancel(new CancelCommand("pk_1", "사유", null, "idem-6"));

    assertThat(result)
        .isEqualTo(new PaymentResult(PaymentStatus.FAILED, "pk_1", "ALREADY_CANCELED_PAYMENT"));
  }

  @Test
  void 주문_조회는_상태를_결제_결과로_바꾼다() {
    respond(200, "{\"paymentKey\":\"pk_1\",\"status\":\"DONE\",\"orderId\":\"order-000001\"}");
    assertThat(gateway.inquire("order-000001").status()).isEqualTo(PaymentStatus.SUCCEEDED);
    assertThat(last().method()).isEqualTo("GET");
    assertThat(last().path()).isEqualTo("/v1/payments/orders/order-000001");

    respond(200, "{\"paymentKey\":\"pk_1\",\"status\":\"ABORTED\"}");
    assertThat(gateway.inquire("order-000001").status()).isEqualTo(PaymentStatus.FAILED);

    respond(200, "{\"paymentKey\":\"pk_1\",\"status\":\"IN_PROGRESS\"}");
    assertThat(gateway.inquire("order-000001").status()).isEqualTo(PaymentStatus.VERIFYING);

    respond(404, "{\"code\":\"NOT_FOUND_PAYMENT\"}");
    assertThat(gateway.inquire("order-000001"))
        .isEqualTo(new PaymentResult(PaymentStatus.FAILED, null, "NOT_FOUND"));
  }

  @Test
  void 빌링키_삭제는_삭제_요청을_보내고_이미_없는_키도_성공으로_본다() {
    respond(200, "{}");
    gateway.deleteBillingKey("bk_1");
    assertThat(last().method()).isEqualTo("DELETE");
    assertThat(last().path()).isEqualTo("/v1/billing/bk_1");

    respond(404, "{\"code\":\"NOT_FOUND\"}");
    gateway.deleteBillingKey("bk_1");

    respond(500, "{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\"}");
    assertThatThrownBy(() -> gateway.deleteBillingKey("bk_1"))
        .isInstanceOf(TossGatewayException.class);
  }

  @Test
  void 이미_삭제된_빌링키의_공식_응답만_400이어도_폐기_완료로_본다() {
    respond(400, "{\"code\":\"ALREADY_REMOVED_BILLING_KEY\"}");
    gateway.deleteBillingKey("bk_1");

    respond(400, "{\"code\":\"INVALID_BILL_KEY_REQUEST\"}");
    assertThatThrownBy(() -> gateway.deleteBillingKey("bk_1"))
        .isInstanceOf(TossGatewayException.class);

    respond(500, "{\"code\":\"ALREADY_REMOVED_BILLING_KEY\"}");
    assertThatThrownBy(() -> gateway.deleteBillingKey("bk_1"))
        .isInstanceOf(TossGatewayException.class);
  }

  @Test
  void 거래_목록_조회는_KST_기간과_한도를_보내고_주문_상태_금액을_돌려준다() {
    respond(
        200,
        "[{\"orderId\":\"ORD-1\",\"transactionKey\":\"tk1\",\"status\":\"DONE\","
            + "\"amount\":33000,\"transactionAt\":\"2026-11-30T12:00:00+09:00\"},"
            + "{\"orderId\":\"\",\"transactionKey\":\"tk2\",\"status\":\"DONE\","
            + "\"amount\":1,\"transactionAt\":\"2026-11-30T12:00:00+09:00\"}]");

    var listed =
        gateway.listTransactions(
            java.time.Instant.parse("2026-11-29T15:00:00Z"),
            java.time.Instant.parse("2026-11-30T15:00:00Z"));

    assertThat(listed).hasSize(1);
    assertThat(listed.get(0).orderId()).isEqualTo("ORD-1");
    assertThat(listed.get(0).status()).isEqualTo("DONE");
    assertThat(listed.get(0).amount()).isEqualTo(33_000L);
    assertThat(listed.get(0).transactedAt())
        .isEqualTo(java.time.Instant.parse("2026-11-30T03:00:00Z"));
    assertThat(last().method()).isEqualTo("GET");
    assertThat(last().path()).isEqualTo("/v1/transactions");
  }

  @Test
  void 거래_목록_조회가_거절되거나_실패하면_예외로_알린다() {
    respond(403, "{\"code\":\"FORBIDDEN_REQUEST\",\"message\":\"허용되지 않은 IP\"}");

    assertThatThrownBy(
            () ->
                gateway.listTransactions(
                    java.time.Instant.parse("2026-11-29T15:00:00Z"),
                    java.time.Instant.parse("2026-11-30T15:00:00Z")))
        .isInstanceOf(TossGatewayException.class);
  }

  private static String listedPage(String keyPrefix, int count) {
    StringBuilder body = new StringBuilder("[");
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        body.append(',');
      }
      body.append("{\"orderId\":\"ORD-")
          .append(keyPrefix)
          .append(i)
          .append("\",\"transactionKey\":\"")
          .append(keyPrefix)
          .append(i)
          .append("\",\"status\":\"DONE\",\"amount\":1000,")
          .append("\"transactionAt\":\"2026-11-30T12:00:00+09:00\"}");
    }
    return body.append(']').toString();
  }

  @Test
  void 거래_목록이_페이지_상한까지_계속_차_있으면_일부만_돌려주지_않고_예외로_알린다() {
    bodyByQuery =
        query -> listedPage("p" + captured.size() + "-", TossPaymentGateway.TRANSACTION_PAGE_SIZE);

    assertThatThrownBy(
            () ->
                gateway.listTransactions(
                    java.time.Instant.parse("2026-11-29T15:00:00Z"),
                    java.time.Instant.parse("2026-11-30T15:00:00Z")))
        .isInstanceOf(TossGatewayException.class)
        .hasMessageContaining("page limit");
    assertThat(captured).hasSize(TossPaymentGateway.TRANSACTION_MAX_PAGES);
  }

  @Test
  void 거래_목록_커서가_나아가지_않으면_같은_페이지를_되풀이하지_않고_예외로_알린다() {
    respond(200, listedPage("same-", TossPaymentGateway.TRANSACTION_PAGE_SIZE));

    assertThatThrownBy(
            () ->
                gateway.listTransactions(
                    java.time.Instant.parse("2026-11-29T15:00:00Z"),
                    java.time.Instant.parse("2026-11-30T15:00:00Z")))
        .isInstanceOf(TossGatewayException.class)
        .hasMessageContaining("cursor");
    assertThat(captured).hasSize(2);
  }

  @Test
  void 거래_목록이_여러_페이지면_커서로_이어_읽고_마지막_페이지에서_끝낸다() {
    bodyByQuery =
        query ->
            query.contains("startingAfter")
                ? listedPage("last-", 3)
                : listedPage("first-", TossPaymentGateway.TRANSACTION_PAGE_SIZE);

    var listed =
        gateway.listTransactions(
            java.time.Instant.parse("2026-11-29T15:00:00Z"),
            java.time.Instant.parse("2026-11-30T15:00:00Z"));

    assertThat(listed).hasSize(TossPaymentGateway.TRANSACTION_PAGE_SIZE + 3);
    assertThat(captured).hasSize(2);
    assertThat(last().path()).isEqualTo("/v1/transactions");
  }
}
