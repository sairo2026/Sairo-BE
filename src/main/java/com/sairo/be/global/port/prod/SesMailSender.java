package com.sairo.be.global.port.prod;

import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.BadRequestException;
import software.amazon.awssdk.services.sesv2.model.Body;
import software.amazon.awssdk.services.sesv2.model.Content;
import software.amazon.awssdk.services.sesv2.model.Destination;
import software.amazon.awssdk.services.sesv2.model.EmailContent;
import software.amazon.awssdk.services.sesv2.model.Message;
import software.amazon.awssdk.services.sesv2.model.MessageRejectedException;
import software.amazon.awssdk.services.sesv2.model.MessageTag;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;
import software.amazon.awssdk.services.sesv2.model.SesV2Exception;

@Component
@Profile("prod")
@ConditionalOnProperty(
    name = "sairo.delivery.mail.provider",
    havingValue = "ses",
    matchIfMissing = true)
class SesMailSender implements MailSender {
  private final SesV2Client client;
  private final String from;
  private final String configurationSet;
  private final HtmlMailRenderer htmlRenderer;

  SesMailSender(
      SesV2Client client,
      @Value("${sairo.delivery.mail.from}") String from,
      @Value("${sairo.delivery.mail.from-name:사이로(SAIRO)}") String fromName,
      @Value("${sairo.delivery.mail.ses-configuration-set:}") String configurationSet,
      HtmlMailRenderer htmlRenderer) {
    this.client = client;
    this.htmlRenderer = htmlRenderer;
    this.from = MailFromFormatter.asciiDisplay(from, fromName);
    this.configurationSet = configurationSet == null ? "" : configurationSet.strip();
  }

  @Override
  public void send(MailMessage message) {
    sendTracked(message);
  }

  @Override
  public String sendTracked(MailMessage message) {
    SendEmailRequest request = request(message);
    try {
      var response = client.sendEmail(request);
      return response == null ? null : response.messageId();
    } catch (SdkException e) {
      throw classify(e);
    }
  }

  SendEmailRequest request(MailMessage message) {
    SendEmailRequest.Builder builder =
        SendEmailRequest.builder()
            .fromEmailAddress(from)
            .destination(Destination.builder().toAddresses(message.to()).build())
            .content(
                EmailContent.builder()
                    .simple(
                        Message.builder()
                            .subject(
                                Content.builder().data(message.subject()).charset("UTF-8").build())
                            .body(
                                Body.builder()
                                    .text(
                                        Content.builder()
                                            .data(message.body())
                                            .charset("UTF-8")
                                            .build())
                                    .html(
                                        Content.builder()
                                            .data(htmlRenderer.render(message.body()))
                                            .charset("UTF-8")
                                            .build())
                                    .build())
                            .build())
                    .build());
    if (!configurationSet.isEmpty()) {
      builder.configurationSetName(configurationSet);
    }
    if (message.feedbackId() != null) {
      builder.emailTags(
          MessageTag.builder()
              .name("sairo-guest-feedback")
              .value(message.feedbackId().toString())
              .build());
    }
    return builder.build();
  }

  /** 공급자 예외를 형식과 상태 코드로만 분류한다. 메시지에는 수신자 주소가 들어갈 수 있어 읽지 않는다. */
  static MailDeliveryException classify(SdkException e) {
    if (e instanceof MessageRejectedException || e instanceof BadRequestException) {
      return new MailDeliveryException(true, true, e.getClass().getSimpleName());
    }
    if (e instanceof SesV2Exception ses) {
      return new MailDeliveryException(false, true, "SES_" + ses.statusCode());
    }
    return new MailDeliveryException(
        false, false, MailNetworkFailure.requestNotSent(e), e.getClass().getSimpleName());
  }
}
