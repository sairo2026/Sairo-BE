package com.sairo.be.global.port;

import java.time.Duration;
import java.time.Instant;

public interface PushSender {

  enum Outcome {
    ACCEPTED,
    UNREGISTERED,
    REJECTED,
    RETRY,
    THROTTLED,
    UNAUTHORIZED
  }

  record PushMessage(
      boolean installationId,
      String address,
      long notificationId,
      String title,
      String body,
      boolean required,
      Instant expiresAt) {

    @Override
    public String toString() {
      return "PushMessage[notificationId=" + notificationId + "]";
    }
  }

  record Result(Outcome outcome, String code, Duration retryAfter) {

    public static Result of(Outcome outcome, String code) {
      return new Result(outcome, code, null);
    }
  }

  boolean ready();

  Result send(PushMessage message);
}
