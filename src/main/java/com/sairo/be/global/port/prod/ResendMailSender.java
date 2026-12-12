package com.sairo.be.global.port.prod;

import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
@Profile("prod")
@ConditionalOnExpression(
    "'${sairo.delivery.mail.provider:ses}' == 'resend'"
        + " and !'${sairo.delivery.mail.resend.api-key:}'.isBlank()")
class ResendMailSender implements MailSender {
  private static final JsonMapper MAPPER = JsonMapper.builder().build();

  private final HttpClient client =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final URI endpoint;
  private final String apiKey;
  private final String from;
  private final HtmlMailRenderer htmlRenderer;

  ResendMailSender(
      @Value("${sairo.delivery.mail.resend.base-url:https://api.resend.com}") String baseUrl,
      @Value("${sairo.delivery.mail.resend.api-key}") String apiKey,
      @Value("${sairo.delivery.mail.from}") String from,
      @Value("${sairo.delivery.mail.from-name:사이로(SAIRO)}") String fromName,
      HtmlMailRenderer htmlRenderer) {
    this.htmlRenderer = htmlRenderer;
    this.endpoint = URI.create(baseUrl.replaceAll("/+$", "") + "/emails");
    this.apiKey = apiKey;
    this.from = MailFromFormatter.display(from, fromName);
  }

  @Override
  public boolean supportsIdempotency() {
    return true;
  }

  @Override
  public void send(MailMessage message) {
    String payload =
        MAPPER.writeValueAsString(
            Map.of(
                "from", from,
                "to", List.of(message.to()),
                "subject", message.subject(),
                "html", htmlRenderer.render(message.body()),
                "text", message.body()));
    HttpRequest.Builder request =
        HttpRequest.newBuilder(endpoint)
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload));
    if (message.idempotencyKey() != null) {
      request.header("Idempotency-Key", message.idempotencyKey());
    }
    try {
      HttpResponse<Void> response =
          client.send(request.build(), HttpResponse.BodyHandlers.discarding());
      if (response.statusCode() / 100 != 2) {
        throw classify(response.statusCode());
      }
    } catch (IOException e) {
      throw new MailDeliveryException(
          false, false, MailNetworkFailure.requestNotSent(e), "RESEND_IO");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new MailDeliveryException(false, false, "RESEND_INTERRUPTED");
    }
  }

  static MailDeliveryException classify(int status) {
    boolean retryable =
        status == 401
            || status == 403
            || status == 408
            || status == 409
            || status == 425
            || status == 429;
    boolean permanent = status / 100 == 4 && !retryable;
    return new MailDeliveryException(permanent, true, "RESEND_" + status);
  }
}
