package com.sairo.be.global.port.prod;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender.MailMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.AccountSuspendedException;
import software.amazon.awssdk.services.sesv2.model.BadRequestException;
import software.amazon.awssdk.services.sesv2.model.InternalServiceErrorException;
import software.amazon.awssdk.services.sesv2.model.MessageRejectedException;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;
import software.amazon.awssdk.services.sesv2.model.SendEmailResponse;
import software.amazon.awssdk.services.sesv2.model.TooManyRequestsException;

class SesMailSenderTest {
  private static final String RECIPIENT = "person.name@example.test";

  private final HtmlMailRenderer renderer =
      new HtmlMailRenderer(
          "https://app.sairo.agency/email/sairo-logo.png", "https://app.sairo.agency");

  private SesMailSender sender(SesV2Client client, String configurationSet) {
    return new SesMailSender(client, "noreply@example.test", "SAIRO", configurationSet, renderer);
  }

  private static MailMessage message() {
    return new MailMessage(RECIPIENT, "제목", "본문");
  }

  @Test
  void 구성_세트_이름이_있으면_발송_요청에_담는다() {
    SesV2Client client = mock(SesV2Client.class);
    when(client.sendEmail(any(SendEmailRequest.class)))
        .thenReturn(SendEmailResponse.builder().messageId("test-ses-message").build());
    sender(client, " transactional-set ").send(message());

    ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
    verify(client).sendEmail(captor.capture());
    SendEmailRequest request = captor.getValue();
    assertThat(request.configurationSetName()).isEqualTo("transactional-set");
    assertThat(request.destination().toAddresses()).containsExactly(RECIPIENT);
    assertThat(request.content().simple().subject().data()).isEqualTo("제목");
    assertThat(request.content().simple().body().text().data()).isEqualTo("본문");
    assertThat(request.content().simple().body().html().data()).contains("본문");
    assertThat(request.fromEmailAddress()).isEqualTo("\"SAIRO\" <noreply@example.test>");
  }

  @Test
  void 구성_세트가_비어_있으면_현행_요청과_같이_구성_세트를_싣지_않는다() {
    SesV2Client client = mock(SesV2Client.class);
    when(client.sendEmail(any(SendEmailRequest.class)))
        .thenReturn(SendEmailResponse.builder().messageId("test-ses-message").build());
    sender(client, "").send(message());
    sender(client, null).send(message());

    ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
    verify(client, org.mockito.Mockito.times(2)).sendEmail(captor.capture());
    assertThat(captor.getAllValues())
        .allSatisfy(request -> assertThat(request.configurationSetName()).isNull());
  }

  @Test
  void 메시지_ID가_없는_SES_응답은_결과_불명으로_처리한다() {
    SesV2Client client = mock(SesV2Client.class);
    when(client.sendEmail(any(SendEmailRequest.class)))
        .thenReturn(SendEmailResponse.builder().build());

    assertThatThrownBy(() -> sender(client, "set").send(message()))
        .isInstanceOfSatisfying(
            MailDeliveryException.class,
            e -> {
              assertThat(e.outcomeUnknown()).isTrue();
              assertThat(e.code()).isEqualTo("SES_RESPONSE_MISSING_MESSAGE_ID");
            });
    verify(client).sendEmail(any(SendEmailRequest.class));
  }

  @Test
  void 수신처가_거절되면_영구_실패이고_공급자_메시지와_주소를_남기지_않는다() {
    SesV2Client client = mock(SesV2Client.class);
    when(client.sendEmail(any(SendEmailRequest.class)))
        .thenThrow(
            MessageRejectedException.builder()
                .message("Email address " + RECIPIENT + " is not valid")
                .awsErrorDetails(AwsErrorDetails.builder().errorCode("MessageRejected").build())
                .statusCode(400)
                .build());

    assertThatThrownBy(() -> sender(client, "set").send(message()))
        .isInstanceOfSatisfying(
            MailDeliveryException.class,
            e -> {
              assertThat(e.isPermanent()).isTrue();
              assertThat(e.providerResponded()).isTrue();
              assertThat(e.code()).isEqualTo("MessageRejectedException");
              assertThat(e.getCause()).isNull();
              assertThat(e.getMessage()).doesNotContain("person.name");
              assertThat(e).hasNoSuppressedExceptions();
            });
  }

  @Test
  void 잘못된_요청도_영구_실패다() {
    SesV2Client client = mock(SesV2Client.class);
    when(client.sendEmail(any(SendEmailRequest.class)))
        .thenThrow(BadRequestException.builder().message(RECIPIENT).statusCode(400).build());

    assertThatThrownBy(() -> sender(client, "set").send(message()))
        .isInstanceOfSatisfying(
            MailDeliveryException.class, e -> assertThat(e.isPermanent()).isTrue());
  }

  @Test
  void 한도_계정_서버_연결_문제는_일시_실패로_분류한다() {
    for (RuntimeException failure :
        new RuntimeException[] {
          TooManyRequestsException.builder().message(RECIPIENT).statusCode(429).build(),
          AccountSuspendedException.builder().message(RECIPIENT).statusCode(400).build(),
          InternalServiceErrorException.builder().message(RECIPIENT).statusCode(500).build(),
          SdkClientException.builder().message("connect " + RECIPIENT).build()
        }) {
      SesV2Client client = mock(SesV2Client.class);
      when(client.sendEmail(any(SendEmailRequest.class))).thenThrow(failure);

      assertThatThrownBy(() -> sender(client, "set").send(message()))
          .isInstanceOfSatisfying(
              MailDeliveryException.class,
              e -> {
                assertThat(e.isPermanent()).as(failure.getClass().getSimpleName()).isFalse();
                assertThat(e.providerResponded())
                    .as(failure.getClass().getSimpleName())
                    .isEqualTo(!(failure instanceof SdkClientException));
                if (failure instanceof InternalServiceErrorException) {
                  assertThat(e.outcomeUnknown()).isTrue();
                }
                assertThat(e.getCause()).isNull();
                assertThat(e.getMessage()).doesNotContain("person.name");
              });
    }
  }
}
