package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sairo.be.domain.home.service.ApplicationMailFeedbackStore;
import com.sairo.be.domain.visit.service.GuestEmailFeedbackStore.Outcome;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesResponse;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;
import tools.jackson.databind.json.JsonMapper;

class SesGuestFeedbackConsumerTest {
  private static final String TOPIC = "arn:aws:sns:ap-northeast-2:111111111111:ses-feedback";
  private static final String ADDRESS = "test@example.invalid";
  private static final String MESSAGE_ID = "ses-test-message";
  private static final UUID TAG = UUID.fromString("f3800744-0572-49d4-b599-a84f52a19c5a");
  private final JsonMapper mapper = JsonMapper.builder().build();

  @Test
  void acceptsDeliveryWithAnOpaqueCorrelationTag() {
    var event =
        Map.of(
            "eventType", "Delivery",
            "mail",
                Map.of(
                    "messageId",
                    MESSAGE_ID,
                    "tags",
                    Map.of("sairo-guest-feedback", List.of(TAG.toString()))),
            "delivery", Map.of("recipients", List.of(ADDRESS)));
    assertThat(SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, event)))
        .containsExactly(
            new SesGuestFeedbackConsumer.Feedback(
                TAG, null, MESSAGE_ID, ADDRESS, Outcome.DELIVERED));
  }

  @Test
  void keepsApplicationAndGuestCorrelationsSeparate() {
    var tags = Map.of("sairo-application-feedback", List.of(TAG.toString()));
    var event =
        Map.of(
            "eventType", "Delivery",
            "mail", Map.of("messageId", MESSAGE_ID, "tags", tags),
            "delivery", Map.of("recipients", List.of(ADDRESS)));
    assertThat(SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, event)))
        .containsExactly(
            new SesGuestFeedbackConsumer.Feedback(
                null, TAG, MESSAGE_ID, ADDRESS, Outcome.DELIVERED));

    var mixedTags =
        Map.of(
            "sairo-application-feedback",
            List.of(TAG.toString()),
            "sairo-guest-feedback",
            List.of(TAG.toString()));
    var mixed =
        Map.of(
            "eventType",
            "Delivery",
            "mail",
            Map.of("messageId", MESSAGE_ID, "tags", mixedTags),
            "delivery",
            Map.of("recipients", List.of(ADDRESS)));
    assertThatThrownBy(() -> SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, mixed)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void classifiesIdentityFeedbackWithoutTags() {
    var permanent = bounce("Permanent");
    var transientBounce = bounce("Transient");
    var complaint =
        Map.of(
            "notificationType",
            "Complaint",
            "mail",
            Map.of("messageId", MESSAGE_ID),
            "complaint",
            Map.of("complainedRecipients", List.of(Map.of("emailAddress", ADDRESS))));
    assertThat(SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, permanent)))
        .containsExactly(
            new SesGuestFeedbackConsumer.Feedback(
                null, null, MESSAGE_ID, ADDRESS, Outcome.PERMANENT_BOUNCE));
    assertThat(SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, transientBounce)))
        .containsExactly(
            new SesGuestFeedbackConsumer.Feedback(
                null, null, MESSAGE_ID, ADDRESS, Outcome.TEMPORARY_BOUNCE));
    assertThat(SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, complaint)))
        .containsExactly(
            new SesGuestFeedbackConsumer.Feedback(
                null, null, MESSAGE_ID, ADDRESS, Outcome.COMPLAINT));
  }

  @Test
  void rejectsAnUntrustedTopicAndIgnoresUntrackedEvents() {
    assertThatThrownBy(
            () ->
                SesGuestFeedbackConsumer.parse(
                    mapper,
                    TOPIC,
                    envelope("arn:aws:sns:ap-northeast-2:222222222222:other", bounce("Permanent"))))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(
            SesGuestFeedbackConsumer.parse(
                mapper, TOPIC, envelope(TOPIC, Map.of("eventType", "Send"))))
        .isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"Delivery", "Complaint", "Bounce"})
  void leavesRecognizedEventsWithMissingOrMalformedRecipientsForRedrive(String type) {
    String property =
        switch (type) {
          case "Delivery" -> "recipients";
          case "Complaint" -> "complainedRecipients";
          default -> "bouncedRecipients";
        };
    String section = type.toLowerCase(java.util.Locale.ROOT);
    for (Object recipients : List.of(List.of(), ADDRESS, List.of(Map.of("emailAddress", "")))) {
      var event =
          Map.of(
              "eventType",
              type,
              "mail",
              Map.of("messageId", MESSAGE_ID),
              section,
              Map.of("bounceType", "Permanent", property, recipients));
      assertThatThrownBy(
              () -> SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, event)))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageNotContaining(ADDRESS);
    }
  }

  @Test
  void rejectsAMalformedRecipientBeforeAnyRecipientFromTheSameEventCanBeRecorded() {
    var event =
        Map.of(
            "eventType", "Delivery",
            "mail", Map.of("messageId", MESSAGE_ID),
            "delivery", Map.of("recipients", List.of(ADDRESS, "")));
    assertThatThrownBy(() -> SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, event)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void keepsTheDocumentedUndeterminedBounceAndRejectsAnUnrecognizedSubtype() {
    assertThat(
            SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, bounce("Undetermined"))))
        .containsExactly(
            new SesGuestFeedbackConsumer.Feedback(
                null, null, MESSAGE_ID, ADDRESS, Outcome.TEMPORARY_BOUNCE));
    assertThatThrownBy(
            () -> SesGuestFeedbackConsumer.parse(mapper, TOPIC, envelope(TOPIC, bounce(""))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void leavesMalformedInnerJsonToQueueRedriveAndOnlyLogsItsClassification() {
    var sqs = mock(SqsClient.class);
    var store = mock(GuestEmailFeedbackStore.class);
    var applicationStore = mock(ApplicationMailFeedbackStore.class);
    when(sqs.getQueueAttributes(
            org.mockito.ArgumentMatchers.<Consumer<GetQueueAttributesRequest.Builder>>any()))
        .thenReturn(
            GetQueueAttributesResponse.builder()
                .attributes(
                    Map.of(
                        QueueAttributeName.REDRIVE_POLICY,
                        "{\"deadLetterTargetArn\":\"arn:aws:sqs:ap-northeast-2:111111111111:ses-dlq\","
                            + "\"maxReceiveCount\":5}",
                        QueueAttributeName.SQS_MANAGED_SSE_ENABLED,
                        "true"))
                .build());
    String malformed = "{\"recipient\":\"" + ADDRESS + "\",\"fixture-address\":";
    when(sqs.receiveMessage(
            org.mockito.ArgumentMatchers.<Consumer<ReceiveMessageRequest.Builder>>any()))
        .thenReturn(
            ReceiveMessageResponse.builder()
                .messages(Message.builder().body(rawEnvelope(TOPIC, malformed)).build())
                .build());
    var consumer =
        new SesGuestFeedbackConsumer(
            mapper,
            store,
            applicationStore,
            Clock.systemUTC(),
            "https://sqs.ap-northeast-2.amazonaws.com/111111111111/feedback",
            TOPIC,
            sqs);
    Logger logger = (Logger) LoggerFactory.getLogger(SesGuestFeedbackConsumer.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      consumer.poll();
      verifyNoInteractions(store, applicationStore);
      verify(sqs, never())
          .deleteMessage(
              org.mockito.ArgumentMatchers.<Consumer<DeleteMessageRequest.Builder>>any());
      assertThat(appender.list)
          .singleElement()
          .satisfies(
              event -> {
                assertThat(event.getFormattedMessage())
                    .contains("INVALID_SES_MESSAGE_JSON")
                    .doesNotContain(ADDRESS, "fixture-address");
                assertThat(event.getThrowableProxy()).isNull();
              });
    } finally {
      logger.detachAppender(appender);
      appender.stop();
      sqs.close();
    }
  }

  @Test
  void reportsMalformedOuterJsonWithoutExposingItsContent() {
    assertThatThrownBy(() -> SesGuestFeedbackConsumer.parse(mapper, TOPIC, "invalid " + ADDRESS))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("INVALID_SNS_ENVELOPE_JSON")
        .hasNoCause();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "null", "[]", "{\"eventType\":\"Send\"} false"})
  void rejectsEmptyNonObjectAndTrailingInnerJson(String message) {
    assertThatThrownBy(
            () -> SesGuestFeedbackConsumer.parse(mapper, TOPIC, rawEnvelope(TOPIC, message)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("INVALID_SES_MESSAGE_JSON")
        .hasNoCause();
  }

  private Map<String, Object> bounce(String type) {
    return Map.of(
        "notificationType",
        "Bounce",
        "mail",
        Map.of("messageId", MESSAGE_ID),
        "bounce",
        Map.of("bounceType", type, "bouncedRecipients", List.of(Map.of("emailAddress", ADDRESS))));
  }

  private String envelope(String topic, Map<String, Object> event) {
    return rawEnvelope(topic, mapper.writeValueAsString(event));
  }

  private String rawEnvelope(String topic, String message) {
    return mapper.writeValueAsString(
        Map.of("Type", "Notification", "TopicArn", topic, "Message", message));
  }
}
