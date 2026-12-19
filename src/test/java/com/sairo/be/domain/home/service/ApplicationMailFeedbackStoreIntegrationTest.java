package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class ApplicationMailFeedbackStoreIntegrationTest extends VisitIntegrationTestBase {
  private static final String RECIPIENT = "app-feedback@example.invalid";

  @Autowired private ApplicationMailFeedbackStore store;

  @Test
  void correlatesUnknownProviderResponseAndRejectsAnUnrelatedRecipientOrMessage() {
    UUID id = store.reserve(RECIPIENT, "AUTH_SIGNUP", null);
    store.complete(id, null, false, true);
    assertThat(outcome(id)).isEqualTo(1);

    store.record(id, "ses-test-id", "unrelated@example.invalid", "COMPLAINT");
    assertThat(outcome(id)).isEqualTo(1);

    store.record(id, "ses-test-id", "APP-FEEDBACK@example.invalid", "DELIVERED");
    store.complete(id, "ses-test-id", true, false);
    assertThat(outcome(id)).isEqualTo(4);
    store.record(id, "unrelated-provider-id", RECIPIENT, "COMPLAINT");
    assertThat(outcome(id)).isEqualTo(4);

    store.record(null, "ses-test-id", RECIPIENT, "PERMANENT_BOUNCE");
    store.record(id, "ses-test-id", RECIPIENT, "DELIVERED");
    assertThat(outcome(id)).isEqualTo(6);
    assertThatThrownBy(() -> store.reserve(RECIPIENT, "AUTH_PASSWORD_RESET", null))
        .isInstanceOfSatisfying(
            MailDeliveryException.class,
            ex -> {
              assertThat(ex.isPermanent()).isTrue();
              assertThat(ex.requestNotSent()).isTrue();
            });
    UUID recent = store.reserve("unrelated@example.invalid", "AUTH_SIGNUP", null);
    jdbcTemplate.update(
        "UPDATE application_mail_feedback SET created_at = now() - interval '91 days' WHERE id = ?",
        id);
    jdbcTemplate.update(
        "UPDATE application_mail_suppression SET expires_at = now() - interval '1 day'");
    assertThat(store.purgeExpiredBatch()).isFalse();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM application_mail_feedback WHERE id = ?", Integer.class, id))
        .isZero();
    assertThat(outcome(recent)).isZero();
    assertThat(store.reserve(RECIPIENT, "AUTH_PASSWORD_RESET", null)).isNotNull();
  }

  private int outcome(UUID id) {
    return jdbcTemplate.queryForObject(
        "SELECT outcome FROM application_mail_feedback WHERE id = ?", Integer.class, id);
  }
}
