package com.sairo.be.global.port;

public interface MailSender {

  void send(MailMessage message);

  default boolean supportsIdempotency() {
    return false;
  }

  record MailMessage(String to, String subject, String body, String idempotencyKey) {
    public MailMessage(String to, String subject, String body) {
      this(to, subject, body, null);
    }
  }
}
