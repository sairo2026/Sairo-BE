package com.sairo.be.global.port;

import java.util.UUID;

public interface ApplicationMailFeedbackJournal {

  UUID reserve(String recipient, String eventCode, Long notificationDeliveryId);

  void complete(UUID id, String providerMessageId, boolean submitted, boolean uncertain);
}
