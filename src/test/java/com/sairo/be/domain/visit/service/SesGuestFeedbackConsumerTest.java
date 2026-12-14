package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.visit.service.GuestEmailFeedbackStore.Outcome;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
    return mapper.writeValueAsString(
        Map.of(
            "Type",
            "Notification",
            "TopicArn",
            topic,
            "Message",
            mapper.writeValueAsString(event)));
  }
}
