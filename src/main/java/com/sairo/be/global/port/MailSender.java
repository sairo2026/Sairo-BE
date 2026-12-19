package com.sairo.be.global.port;

import java.util.UUID;

public interface MailSender {

  void send(MailMessage message);

  default String sendTracked(MailMessage message) {
    send(message);
    return null;
  }

  default boolean supportsIdempotency() {
    return false;
  }

  record MailMessage(
      String to,
      String subject,
      String body,
      String idempotencyKey,
      UUID feedbackId,
      String eventCode,
      Long notificationDeliveryId) {
    public MailMessage withEventCode(String code) {
      return new MailMessage(
          to, subject, body, idempotencyKey, feedbackId, code, notificationDeliveryId);
    }

    public MailMessage(String to, String subject, String body) {
      this(to, subject, body, null);
    }

    public MailMessage(String to, String subject, String body, String idempotencyKey) {
      this(to, subject, body, idempotencyKey, null);
    }

    public MailMessage(
        String to, String subject, String body, String idempotencyKey, UUID feedbackId) {
      this(to, subject, body, idempotencyKey, feedbackId, null, null);
    }
  }
}
