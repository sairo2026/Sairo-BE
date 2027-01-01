package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.home.service.ApplicationMailFeedbackStore;
import com.sairo.be.domain.visit.service.GuestEmailFeedbackStore.Outcome;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Profile("prod")
@Component
@ConditionalOnProperty(name = "sairo.delivery.mail.feedback.enabled", havingValue = "true")
@ConditionalOnProperty(name = "sairo.db.runtime-mode", havingValue = "MEMBER")
class SesGuestFeedbackConsumer {
  private static final Pattern TOPIC =
      Pattern.compile("arn:aws:sns:ap-northeast-2:([0-9]{12}):([A-Za-z0-9_-]{1,80})");
  private static final Pattern QUEUE =
      Pattern.compile(
          "https://sqs\\.ap-northeast-2\\.amazonaws\\.com/([0-9]{12})/([A-Za-z0-9_-]{1,80})");
  private static final String FEEDBACK_TAG = "sairo-guest-feedback";
  private static final String APPLICATION_TAG = "sairo-application-feedback";

  private final SqsClient sqs;
  private final ObjectMapper mapper;
  private final GuestEmailFeedbackStore store;
  private final ApplicationMailFeedbackStore applicationStore;
  private final Clock clock;
  private final String queue;
  private final String topic;
  private final ThreadPoolTaskScheduler executor = new ThreadPoolTaskScheduler();

  @Autowired
  SesGuestFeedbackConsumer(
      ObjectMapper mapper,
      GuestEmailFeedbackStore store,
      ApplicationMailFeedbackStore applicationStore,
      Clock clock,
      @Value("${sairo.delivery.mail.feedback.queue-url:}") String queue,
      @Value("${sairo.delivery.mail.feedback.topic-arn:}") String topic) {
    this(
        mapper,
        store,
        applicationStore,
        clock,
        queue,
        topic,
        SqsClient.builder()
            .region(Region.AP_NORTHEAST_2)
            .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(26)))
            .build());
  }

  SesGuestFeedbackConsumer(
      ObjectMapper mapper,
      GuestEmailFeedbackStore store,
      ApplicationMailFeedbackStore applicationStore,
      Clock clock,
      String queue,
      String topic,
      SqsClient sqs) {
    var topicMatch = TOPIC.matcher(topic);
    var queueMatch = QUEUE.matcher(queue);
    if (!topicMatch.matches()
        || !queueMatch.matches()
        || !topicMatch.group(1).equals(queueMatch.group(1))) {
      sqs.close();
      throw new IllegalStateException("서울 SES 피드백 주제와 큐 설정을 확인하세요.");
    }
    this.mapper = mapper;
    this.store = store;
    this.applicationStore = applicationStore;
    this.clock = clock;
    this.queue = queue;
    this.topic = topic;
    this.sqs = sqs;
    try {
      requireRedrive(queueMatch.group(1));
    } catch (RuntimeException e) {
      sqs.close();
      throw new IllegalStateException("서울 SES 피드백 큐를 사용할 수 없습니다.");
    }
  }

  private void requireRedrive(String account) {
    var attributes =
        sqs.getQueueAttributes(
                request ->
                    request
                        .queueUrl(queue)
                        .attributeNames(
                            QueueAttributeName.REDRIVE_POLICY,
                            QueueAttributeName.SQS_MANAGED_SSE_ENABLED,
                            QueueAttributeName.KMS_MASTER_KEY_ID))
            .attributes();
    JsonNode redrive =
        mapper.readTree(attributes.getOrDefault(QueueAttributeName.REDRIVE_POLICY, "{}"));
    if (!redrive
            .path("deadLetterTargetArn")
            .asText("")
            .matches("arn:aws:sqs:ap-northeast-2:" + account + ":[A-Za-z0-9_-]{1,80}")
        || redrive.path("maxReceiveCount").asInt(0) < 1
        || (!"true".equals(attributes.get(QueueAttributeName.SQS_MANAGED_SSE_ENABLED))
            && !attributes.containsKey(QueueAttributeName.KMS_MASTER_KEY_ID))) {
      throw new IllegalStateException("피드백 큐의 서울 DLQ 또는 저장 암호화가 필요합니다.");
    }
  }

  @PostConstruct
  void schedule() {
    executor.setThreadNamePrefix("ses-guest-feedback-");
    executor.setErrorHandler(e -> log.warn("고객 이메일 피드백 작업 실패 유형={}", e.getClass().getSimpleName()));
    executor.initialize();
    executor.scheduleWithFixedDelay(this::poll, Duration.ofSeconds(10));
    executor.schedule(this::purge, new CronTrigger("0 32 * * * *", ZoneId.of("Asia/Seoul")));
  }

  void poll() {
    List<Message> messages;
    try {
      messages =
          sqs.receiveMessage(
                  request ->
                      request
                          .queueUrl(queue)
                          .maxNumberOfMessages(1)
                          .waitTimeSeconds(20)
                          .visibilityTimeout(90))
              .messages();
    } catch (RuntimeException e) {
      log.warn("서울 SES 피드백 큐 조회 실패 유형={}", e.getClass().getSimpleName());
      return;
    }
    for (Message message : messages) {
      List<Feedback> events;
      try {
        events = parse(mapper, topic, message.body());
      } catch (InvalidFeedbackJson e) {
        log.warn("서울 SES 피드백 JSON 해석 실패 코드={}", e.failure);
        continue;
      } catch (RuntimeException e) {
        log.warn("서울 SES 피드백 해석 실패 유형={}", e.getClass().getSimpleName());
        continue;
      }
      List<Feedback> unlinked = new ArrayList<>();
      try {
        if (!events.isEmpty()) {
          store.recordFromQueue(
              () -> events.stream().filter(event -> !record(event)).forEach(unlinked::add));
        }
      } catch (RuntimeException e) {
        log.warn("서울 SES 피드백 저장 실패 유형={}", e.getClass().getSimpleName());
        continue;
      }
      if (unlinked.stream().anyMatch(event -> event.outcome().refuses())) {
        log.warn("보낸 메일을 찾지 못한 수신 거부를 지우지 않고 다시 받습니다.");
        continue;
      }
      try {
        sqs.deleteMessage(
            request -> request.queueUrl(queue).receiptHandle(message.receiptHandle()));
      } catch (RuntimeException e) {
        log.warn("서울 SES 피드백 처리 완료 응답 실패 유형={}", e.getClass().getSimpleName());
      }
    }
  }

  private boolean record(Feedback event) {
    boolean linked =
        event.applicationId() == null
            && store.record(event.id(), event.messageId(), event.recipient(), event.outcome());
    if (event.id() == null) {
      linked |=
          applicationStore.record(
              event.applicationId(), event.messageId(), event.recipient(), event.outcome().name());
    }
    return linked;
  }

  private void purge() {
    store.purge(clock.instant());
  }

  @PreDestroy
  void close() {
    executor.destroy();
    sqs.close();
  }

  static List<Feedback> parse(ObjectMapper mapper, String expectedTopic, String body) {
    JsonNode envelope = readObject(mapper, body, FeedbackJsonFailure.INVALID_SNS_ENVELOPE_JSON);
    if (!"Notification".equals(envelope.path("Type").asText())
        || !expectedTopic.equals(envelope.path("TopicArn").asText())
        || !envelope.path("Message").isTextual()) {
      throw new IllegalArgumentException("SES 피드백 알림 형식 오류");
    }
    JsonNode event =
        readObject(
            mapper,
            envelope.path("Message").asText(),
            FeedbackJsonFailure.INVALID_SES_MESSAGE_JSON);
    String type = event.path("eventType").asText(event.path("notificationType").asText(""));
    if (type.isBlank()) {
      throw new IllegalArgumentException("SES 피드백 이벤트 유형이 없습니다.");
    }
    Outcome outcome =
        switch (type) {
          case "Delivery" -> Outcome.DELIVERED;
          case "Complaint" -> Outcome.COMPLAINT;
          case "Bounce" ->
              switch (event.path("bounce").path("bounceType").asText()) {
                case "Permanent" -> Outcome.PERMANENT_BOUNCE;
                case "Transient", "Undetermined" -> Outcome.TEMPORARY_BOUNCE;
                default -> throw new IllegalArgumentException("SES 반송 유형 형식 오류");
              };
          default -> null;
        };
    if (outcome == null) {
      return List.of();
    }
    JsonNode mail = event.path("mail");
    String messageId = mail.path("messageId").asText("");
    JsonNode tags = mail.path("tags");
    UUID id = feedbackId(tags.path(FEEDBACK_TAG));
    UUID applicationId = feedbackId(tags.path(APPLICATION_TAG));
    if (id != null && applicationId != null) {
      throw new IllegalArgumentException("SES 피드백 연결 유형이 둘 이상입니다.");
    }
    if (messageId.isBlank() || messageId.length() > 255) {
      throw new IllegalArgumentException("SES 피드백 메시지 식별값 형식 오류");
    }
    JsonNode recipients =
        switch (type) {
          case "Delivery" -> event.path("delivery").path("recipients");
          case "Complaint" -> event.path("complaint").path("complainedRecipients");
          default -> event.path("bounce").path("bouncedRecipients");
        };
    if (!recipients.isArray() || recipients.isEmpty()) {
      throw new IllegalArgumentException("SES 피드백 수신자 목록 형식 오류");
    }
    List<Feedback> feedback = new ArrayList<>();
    for (JsonNode recipient : recipients) {
      JsonNode address = type.equals("Delivery") ? recipient : recipient.path("emailAddress");
      String email = address.asText("");
      if (!address.isTextual()
          || email.isBlank()
          || email.length() > 254
          || email.chars().anyMatch(Character::isISOControl)) {
        throw new IllegalArgumentException("SES 피드백 수신자 형식 오류");
      }
      feedback.add(new Feedback(id, applicationId, messageId, email, outcome));
    }
    return List.copyOf(feedback);
  }

  private static JsonNode readObject(
      ObjectMapper mapper, String content, FeedbackJsonFailure failure) {
    JsonNode parsed;
    try {
      parsed =
          mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(content);
    } catch (JacksonException e) {
      throw new InvalidFeedbackJson(failure);
    }
    if (parsed == null || !parsed.isObject()) {
      throw new InvalidFeedbackJson(failure);
    }
    return parsed;
  }

  private enum FeedbackJsonFailure {
    INVALID_SNS_ENVELOPE_JSON,
    INVALID_SES_MESSAGE_JSON
  }

  private static final class InvalidFeedbackJson extends IllegalArgumentException {
    private final FeedbackJsonFailure failure;

    private InvalidFeedbackJson(FeedbackJsonFailure failure) {
      super(failure.name());
      this.failure = failure;
    }
  }

  private static UUID feedbackId(JsonNode tag) {
    if (tag.isMissingNode()) {
      return null;
    }
    if (!tag.isArray() || tag.size() != 1) {
      throw new IllegalArgumentException("SES 피드백 태그 형식 오류");
    }
    return UUID.fromString(tag.path(0).asText(""));
  }

  record Feedback(
      UUID id, UUID applicationId, String messageId, String recipient, Outcome outcome) {}
}
