package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.GuestEmailFeedbackStore.Outcome;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class GuestEmailFeedbackStoreIntegrationTest extends VisitIntegrationTestBase {
  private static final String ADDRESS = "feedback@example.invalid";
  @Autowired private GuestEmailFeedbackStore store;
  @Autowired private PlatformTransactionManager transactions;

  @DynamicPropertySource
  static void enableTracking(DynamicPropertyRegistry registry) {
    registry.add("sairo.delivery.mail.feedback.enabled", () -> true);
  }

  @Test
  void queueFeedbackUsesLocalTimeoutsAndRollsBackTheWholeMessage() throws Exception {
    Subject subject = subject();
    UUID send =
        store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
    store.completeSafely(send, "queue-timeout-test", Outcome.ACCEPTED);

    assertThatThrownBy(
            () ->
                store.recordFromQueue(
                    () -> {
                      assertThat(jdbcTemplate.queryForObject("SHOW lock_timeout", String.class))
                          .isEqualTo("2500ms");
                      assertThat(
                              jdbcTemplate.queryForObject("SHOW statement_timeout", String.class))
                          .isEqualTo("5s");
                      store.record(send, "queue-timeout-test", ADDRESS, Outcome.PERMANENT_BOUNCE);
                      jdbcTemplate.execute("SET LOCAL statement_timeout = '1ms'");
                      jdbcTemplate.execute("SELECT pg_sleep(0.1)");
                    }))
        .isInstanceOf(DataAccessException.class);
    assertThat(
            jdbcTemplate.queryForObject("SELECT COUNT(*) FROM guest_email_suppression", Long.class))
        .isZero();

    store.recordFromQueue(
        () -> store.record(send, "queue-timeout-test", ADDRESS, Outcome.PERMANENT_BOUNCE));
    assertThat(
            jdbcTemplate.queryForObject("SELECT COUNT(*) FROM guest_email_suppression", Long.class))
        .isEqualTo(1);
  }

  @Test
  void onlyTheAssociatedOfficeAndAddressAreSuppressed() throws Exception {
    Subject first = subject();
    Subject second = subject();
    UUID firstSend =
        store.reserve(first.office(), first.customer(), first.link(), ADDRESS).orElseThrow();

    assertThatThrownBy(
            () -> store.reserve(first.office(), first.customer(), second.link(), ADDRESS))
        .isInstanceOf(BusinessException.class);
    store.completeSafely(firstSend, "message-first", Outcome.ACCEPTED);
    store.record(null, "message-first", "unrelated@example.invalid", Outcome.PERMANENT_BOUNCE);
    store.record(firstSend, "message-first", ADDRESS, Outcome.TEMPORARY_BOUNCE);
    store.record(firstSend, "message-first", ADDRESS, Outcome.DELIVERED);
    assertThat(
            jdbcTemplate.queryForObject("SELECT COUNT(*) FROM guest_email_suppression", Long.class))
        .isZero();

    store.record(null, "message-first", ADDRESS, Outcome.PERMANENT_BOUNCE);
    store.record(firstSend, "message-first", ADDRESS, Outcome.COMPLAINT);
    store.record(firstSend, "message-first", ADDRESS, Outcome.DELIVERED);
    assertThat(
            jdbcTemplate.queryForObject("SELECT cause FROM guest_email_suppression", Integer.class))
        .isEqualTo(7);
    assertThatThrownBy(() -> store.reserve(first.office(), first.customer(), first.link(), ADDRESS))
        .isInstanceOf(BusinessException.class);
    UUID secondSend =
        store.reserve(second.office(), second.customer(), second.link(), ADDRESS).orElseThrow();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT recipient_hash FROM guest_email_delivery_feedback", String.class))
        .doesNotHaveDuplicates()
        .doesNotContain(ADDRESS)
        .hasSize(2);

    store.purge(Instant.now().plus(91, ChronoUnit.DAYS));
    assertThat(
            jdbcTemplate.queryForList("SELECT id FROM guest_email_delivery_feedback", UUID.class))
        .doesNotContain(firstSend, secondSend);
    assertThat(
            jdbcTemplate.queryForObject("SELECT COUNT(*) FROM guest_email_suppression", Long.class))
        .isEqualTo(1);
  }

  @Test
  void 고객을_보관했다가_복원해도_차단한_주소로_다시_보내지_않고_사무소가_종료되면_차단_기록을_지운다() throws Exception {
    Subject subject = subject();
    UUID send =
        store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
    store.completeSafely(send, "archived-complaint", Outcome.ACCEPTED);
    store.record(send, "archived-complaint", ADDRESS, Outcome.COMPLAINT);

    mockMvc
        .perform(deleteAs("/api/customers/" + subject.customer(), subject.cookie()))
        .andExpect(status().isNoContent());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT deleted_at IS NOT NULL FROM customer WHERE id = ?",
                Boolean.class,
                subject.customer()))
        .isTrue();
    store.purge(Instant.now());
    assertThat(suppressions(subject)).isEqualTo(1);

    mockMvc
        .perform(
            jsonPostAs("/api/customers/" + subject.customer() + "/restore", "{}", subject.cookie()))
        .andExpect(status().isOk());
    assertThatThrownBy(
            () -> store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS))
        .isInstanceOf(BusinessException.class);

    jdbcTemplate.update("UPDATE office SET closed_at = now() WHERE id = ?", subject.office());
    store.purge(Instant.now());
    assertThat(suppressions(subject)).isZero();
  }

  @Test
  void 고객을_보관한_뒤_도착한_수신_거부도_남아_복원한_뒤_다시_보내지_않는다() throws Exception {
    Subject subject = subject();
    UUID send =
        store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
    store.completeSafely(send, "late-complaint", Outcome.ACCEPTED);
    mockMvc
        .perform(deleteAs("/api/customers/" + subject.customer(), subject.cookie()))
        .andExpect(status().isNoContent());
    store.purge(Instant.now());

    store.record(null, "late-complaint", ADDRESS, Outcome.COMPLAINT);

    assertThat(suppressions(subject)).isEqualTo(1);
    mockMvc
        .perform(
            jsonPostAs("/api/customers/" + subject.customer() + "/restore", "{}", subject.cookie()))
        .andExpect(status().isOk());
    assertThatThrownBy(
            () -> store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS))
        .isInstanceOf(BusinessException.class);
    jdbcTemplate.update(
        "DELETE FROM guest_email_suppression WHERE customer_id = ?", subject.customer());
    assertThat(store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS))
        .isPresent();
  }

  @Test
  void 보관한_고객의_발송_기록도_구십_일이_지나면_지우고_종료된_사무소의_결과는_남기지_않는다() throws Exception {
    Subject subject = subject();
    UUID send =
        store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
    store.completeSafely(send, "expired-feedback", Outcome.ACCEPTED);
    mockMvc
        .perform(deleteAs("/api/customers/" + subject.customer(), subject.cookie()))
        .andExpect(status().isNoContent());
    store.purge(Instant.now().plus(89, ChronoUnit.DAYS));
    assertThat(sends(send)).isEqualTo(1);

    jdbcTemplate.update("UPDATE office SET closed_at = now() WHERE id = ?", subject.office());
    store.record(send, "expired-feedback", ADDRESS, Outcome.COMPLAINT);
    assertThat(suppressions(subject)).isZero();
    jdbcTemplate.update("UPDATE office SET closed_at = NULL WHERE id = ?", subject.office());

    store.purge(Instant.now().plus(91, ChronoUnit.DAYS));
    assertThat(sends(send)).isZero();
  }

  private Long sends(UUID id) {
    return jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM guest_email_delivery_feedback WHERE id = ?", Long.class, id);
  }

  private Long suppressions(Subject subject) {
    return jdbcTemplate.queryForObject(
        "SELECT COUNT(*) FROM guest_email_suppression WHERE office_id = ? AND customer_id = ?",
        Long.class,
        subject.office(),
        subject.customer());
  }

  private Subject subject() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long customer = createCustomer(cookie, "고객 인입 검증", null, owner.membership().getId());
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", ADDRESS, customer);
    var start = today().plusDays(10);
    long coordination =
        createCoordination(cookie, customer, null, start, start.plusDays(3), newProperty(cookie))
            .get("coordinationId")
            .longValue();
    issueToken(cookie, coordination);
    long link =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_customer_link WHERE coordination_id = ?",
            Long.class,
            coordination);
    return new Subject(owner.office().getId(), customer, link, cookie);
  }

  @Test
  void unconfirmedDeliverySurvivesCallerRollbackAndBlocksAnImmediateReservation() throws Exception {
    var subject = subject();
    UUID id =
        store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              store.completeSafely(id, null, Outcome.UNKNOWN);
              status.setRollbackOnly();
            });
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT outcome FROM guest_email_delivery_feedback WHERE id = ?",
                Integer.class,
                id))
        .isEqualTo(2);
    assertThatThrownBy(
            () -> store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS))
        .isInstanceOf(BusinessException.class);

    store.record(id, "isolated-feedback", ADDRESS, Outcome.DELIVERED);
    assertThat(store.reserve(subject.office(), subject.customer(), subject.link(), ADDRESS))
        .isPresent();
  }

  private record Subject(long office, long customer, long link, Cookie cookie) {}
}
