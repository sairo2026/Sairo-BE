package com.sairo.be.global.port.prod;

import com.sairo.be.global.port.ApplicationMailFeedbackJournal;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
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
@Slf4j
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
  private final ApplicationMailFeedbackJournal applicationFeedback;

  @Autowired
  SesMailSender(
      SesV2Client client,
      @Value("${sairo.delivery.mail.from}") String from,
      @Value("${sairo.delivery.mail.from-name:사이로(SAIRO)}") String fromName,
      @Value("${sairo.delivery.mail.ses-configuration-set:}") String configurationSet,
      HtmlMailRenderer htmlRenderer,
      @Value("${sairo.delivery.mail.application-feedback.enabled:false}")
          boolean applicationFeedbackEnabled,
      @Value("${sairo.delivery.mail.feedback.enabled:false}") boolean queueFeedbackEnabled,
      Optional<ApplicationMailFeedbackJournal> applicationFeedback) {
    if (applicationFeedbackEnabled && !queueFeedbackEnabled) {
      throw new IllegalStateException("서비스 이메일 전달 추적에는 SES 피드백 큐가 필요합니다.");
    }
    this.client = client;
    this.htmlRenderer = htmlRenderer;
    this.from = MailFromFormatter.asciiDisplay(from, fromName);
    this.configurationSet = configurationSet == null ? "" : configurationSet.strip();
    this.applicationFeedback =
        applicationFeedbackEnabled
            ? applicationFeedback.orElseThrow(
                () -> new IllegalStateException("서비스 이메일 전달 추적에는 발송 기록 저장소가 필요합니다."))
            : null;
  }

  SesMailSender(
      SesV2Client client,
      String from,
      String fromName,
      String configurationSet,
      HtmlMailRenderer htmlRenderer) {
    this(client, from, fromName, configurationSet, htmlRenderer, false, false, Optional.empty());
  }

  @Override
  public void send(MailMessage message) {
    sendTracked(message);
  }

  @Override
  public String sendTracked(MailMessage message) {
    UUID applicationId = reserveApplicationMail(message);
    SendEmailRequest request = request(message, applicationId);
    try {
      var response = client.sendEmail(request);
      String messageId = response == null ? null : response.messageId();
      if (messageId == null || messageId.isBlank()) {
        completeApplicationMail(applicationId, null, false, true);
        throw MailDeliveryException.uncertainProviderOutcome("SES_RESPONSE_MISSING_MESSAGE_ID");
      }
      completeApplicationMail(applicationId, messageId, true, false);
      return messageId;
    } catch (SdkException e) {
      MailDeliveryException error = classify(e);
      completeApplicationMail(applicationId, null, false, error.outcomeUnknown());
      throw error;
    }
  }

  SendEmailRequest request(MailMessage message) {
    return request(message, null);
  }

  private UUID reserveApplicationMail(MailMessage message) {
    if (applicationFeedback == null || message.feedbackId() != null) {
      return null;
    }
    try {
      return applicationFeedback.reserve(
          message.to(), message.eventCode(), message.notificationDeliveryId());
    } catch (MailDeliveryException e) {
      throw e;
    } catch (RuntimeException e) {
      log.warn("메일 피드백 사전 기록 실패 유형={}", e.getClass().getSimpleName());
      throw new MailDeliveryException(false, false, true, "APPLICATION_FEEDBACK_UNAVAILABLE");
    }
  }

  private void completeApplicationMail(
      UUID id, String providerMessageId, boolean submitted, boolean unknown) {
    if (id == null) {
      return;
    }
    try {
      applicationFeedback.complete(id, providerMessageId, submitted, unknown);
    } catch (RuntimeException e) {
      log.warn("메일 피드백 결과 기록 실패 유형={}", e.getClass().getSimpleName());
    }
  }

  private SendEmailRequest request(MailMessage message, UUID applicationId) {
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
    } else if (applicationId != null) {
      builder.emailTags(
          MessageTag.builder()
              .name("sairo-application-feedback")
              .value(applicationId.toString())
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
      if (ses.statusCode() >= 500) {
        return MailDeliveryException.uncertainProviderOutcome("SES_" + ses.statusCode());
      }
      return new MailDeliveryException(false, true, "SES_" + ses.statusCode());
    }
    return new MailDeliveryException(
        false, false, MailNetworkFailure.requestNotSent(e), e.getClass().getSimpleName());
  }
}
