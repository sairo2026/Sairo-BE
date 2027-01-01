package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.home.service.ApplicationMailFeedbackStore;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.repository.GuestRecipientGroupRepository;
import com.sairo.be.domain.visit.service.GuestEmailFeedbackStore.Outcome;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesResponse;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
class GuestEmailFeedbackStoreIntegrationTest extends VisitIntegrationTestBase {
  private static final String ADDRESS = "feedback@example.invalid";
  private static final String OTHER_ADDRESS = "second@example.invalid";
  private static final String TOPIC = "arn:aws:sns:ap-northeast-2:111111111111:ses-feedback";

  @Autowired private GuestEmailFeedbackStore store;
  @Autowired private ApplicationMailFeedbackStore applicationStore;
  @Autowired private ObjectMapper mapper;
  @MockitoSpyBean private JdbcClient jdbc;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private GuestRecipientGroupRepository recipientGroup;

  @DynamicPropertySource
  static void enableTracking(DynamicPropertyRegistry registry) {
    registry.add("sairo.delivery.mail.feedback.enabled", () -> true);
  }

  @Test
  void queueFeedbackUsesLocalTimeoutsAndRollsBackTheWholeMessage() throws Exception {
    Subject subject = subject();
    UUID send =
        reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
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
    UUID firstSend = reserve(first.office(), first.customer(), first.link(), ADDRESS).orElseThrow();

    assertThatThrownBy(() -> reserve(first.office(), first.customer(), second.link(), ADDRESS))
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
    assertThatThrownBy(() -> reserve(first.office(), first.customer(), first.link(), ADDRESS))
        .isInstanceOf(BusinessException.class);
    UUID secondSend =
        reserve(second.office(), second.customer(), second.link(), ADDRESS).orElseThrow();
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
        reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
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
    assertThatThrownBy(() -> reserve(subject.office(), subject.customer(), subject.link(), ADDRESS))
        .isInstanceOf(BusinessException.class);

    jdbcTemplate.update("UPDATE office SET closed_at = now() WHERE id = ?", subject.office());
    store.purge(Instant.now());
    assertThat(suppressions(subject)).isZero();
  }

  @Test
  void 고객을_보관한_뒤_도착한_수신_거부도_남아_복원한_뒤_다시_보내지_않는다() throws Exception {
    Subject subject = subject();
    UUID send =
        reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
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
    assertThatThrownBy(() -> reserve(subject.office(), subject.customer(), subject.link(), ADDRESS))
        .isInstanceOf(BusinessException.class);
    jdbcTemplate.update(
        "DELETE FROM guest_email_suppression WHERE customer_id = ?", subject.customer());
    assertThat(reserve(subject.office(), subject.customer(), subject.link(), ADDRESS)).isPresent();
  }

  @Test
  void 보관한_고객의_발송_기록도_구십_일이_지나면_지우고_종료된_사무소의_결과는_남기지_않는다() throws Exception {
    Subject subject = subject();
    UUID send =
        reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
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

  private void feedback(Subject subject, String address, Outcome outcome) {
    UUID send =
        reserve(subject.office(), subject.customer(), subject.link(), address).orElseThrow();
    String message = "merge-" + send;
    store.completeSafely(send, message, Outcome.ACCEPTED);
    store.record(send, message, address, outcome);
  }

  private void merge(Subject primary, Subject merged) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                    "/api/customers/merge",
                    "{\"primaryCustomerId\":"
                        + primary.customer()
                        + ",\"mergedCustomerId\":"
                        + merged.customer()
                        + ",\"conflictResolutionNote\":\"같은 사람 중복 등록\","
                        + "\"mergedCustomerVersion\":"
                        + customerVersion(merged.customer())
                        + "}",
                    primary.cookie())
                .header("If-Match", String.valueOf(customerVersion(primary.customer()))))
        .andExpect(status().isOk());
  }

  private void assertRefused(Subject subject, String address) {
    assertThatThrownBy(() -> reserve(subject.office(), subject.customer(), subject.link(), address))
        .isInstanceOf(BusinessException.class);
  }

  @Test
  void 합쳐진_고객이_수신을_거부했으면_남은_고객에게도_어느_주소로도_보내지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(owner, ADDRESS);
    Subject merged = subject(owner, OTHER_ADDRESS);
    feedback(merged, OTHER_ADDRESS, Outcome.COMPLAINT);
    UUID before = reserve(kept.office(), kept.customer(), kept.link(), ADDRESS).orElseThrow();
    store.completeSafely(before, "before-merge", Outcome.ACCEPTED);

    merge(kept, merged);

    assertRefused(kept, ADDRESS);
    assertRefused(merged, OTHER_ADDRESS);
  }

  @Test
  void 남은_고객이_수신을_거부했으면_합쳐진_고객의_방문_링크로도_보내지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(owner, ADDRESS);
    Subject merged = subject(owner, ADDRESS);
    feedback(kept, ADDRESS, Outcome.COMPLAINT);

    merge(kept, merged);

    assertRefused(kept, ADDRESS);
    assertRefused(merged, ADDRESS);
  }

  @Test
  void 합치기_전에_보낸_메일의_수신_거부가_합친_뒤에_도착해도_여러_번_합친_고객까지_막는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject first = subject(owner, ADDRESS);
    Subject second = subject(owner, ADDRESS);
    Subject last = subject(owner, OTHER_ADDRESS);
    Subject unrelated = subject(owner, ADDRESS);
    UUID send = reserve(first.office(), first.customer(), first.link(), ADDRESS).orElseThrow();
    store.completeSafely(send, "late-after-merge", Outcome.ACCEPTED);
    merge(second, first);
    merge(last, second);

    store.record(null, "late-after-merge", ADDRESS, Outcome.COMPLAINT);

    assertRefused(first, ADDRESS);
    assertRefused(second, ADDRESS);
    assertRefused(last, OTHER_ADDRESS);
    assertThat(reserve(unrelated.office(), unrelated.customer(), unrelated.link(), ADDRESS))
        .isPresent();
  }

  @Test
  void 합쳐진_고객의_반송은_같은_주소만_막고_다른_주소는_막지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject same = subject(owner, ADDRESS);
    Subject sameMerged = subject(owner, ADDRESS);
    feedback(sameMerged, ADDRESS, Outcome.PERMANENT_BOUNCE);
    merge(same, sameMerged);
    assertRefused(same, ADDRESS);

    Subject changed = subject(owner, ADDRESS);
    Subject changedMerged = subject(owner, OTHER_ADDRESS);
    feedback(changedMerged, OTHER_ADDRESS, Outcome.PERMANENT_BOUNCE);
    merge(changed, changedMerged);
    assertRefused(changedMerged, OTHER_ADDRESS);
    assertThat(reserve(changed.office(), changed.customer(), changed.link(), ADDRESS)).isPresent();
  }

  @Test
  void 병합_기록이_사라지면_남의_거부로_막지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(owner, ADDRESS);
    Subject merged = subject(owner, OTHER_ADDRESS);
    feedback(merged, OTHER_ADDRESS, Outcome.COMPLAINT);
    merge(kept, merged);
    assertRefused(kept, ADDRESS);

    jdbcTemplate.update(
        "DELETE FROM customer_merge_log WHERE merged_customer_id = ?", merged.customer());

    assertThat(reserve(kept.office(), kept.customer(), kept.link(), ADDRESS)).isPresent();
    assertRefused(merged, OTHER_ADDRESS);
  }

  private void changeEmail(Subject subject, String address) {
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", address, subject.customer());
  }

  @Test
  void 신고한_고객은_주소를_바꿔도_보내지_않고_반송된_고객은_새_주소로_보낸다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject complained = subject(owner, ADDRESS);
    Subject bounced = subject(owner, ADDRESS);
    feedback(complained, ADDRESS, Outcome.COMPLAINT);
    feedback(bounced, ADDRESS, Outcome.PERMANENT_BOUNCE);
    changeEmail(complained, OTHER_ADDRESS);
    changeEmail(bounced, OTHER_ADDRESS);

    assertRefused(complained, OTHER_ADDRESS);
    assertThat(reserve(bounced.office(), bounced.customer(), bounced.link(), OTHER_ADDRESS))
        .isPresent();
  }

  private void mergeAcrossOffices(Subject primary, Subject merged, TestData.Staff staff) {
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id) VALUES (?, ?, ?)",
        primary.customer(),
        merged.customer(),
        staff.membership().getId());
  }

  @Test
  void 다른_사무소와_이어진_병합_이력은_수신_거부_판정에_쓰지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    Subject primary = subject(owner, OTHER_ADDRESS);
    Subject merged = subject(owner, OTHER_ADDRESS);
    Subject foreignMerged = subject(stranger, ADDRESS);
    Subject foreignPrimary = subject(stranger, ADDRESS);
    for (Subject subject : List.of(primary, merged)) {
      feedback(subject, OTHER_ADDRESS, Outcome.PERMANENT_BOUNCE);
      changeEmail(subject, ADDRESS);
    }
    feedback(foreignMerged, ADDRESS, Outcome.COMPLAINT);
    feedback(foreignPrimary, ADDRESS, Outcome.COMPLAINT);
    mergeAcrossOffices(primary, foreignMerged, owner);
    mergeAcrossOffices(foreignPrimary, merged, stranger);

    for (Subject subject : List.of(primary, merged)) {
      assertThat(reserve(subject.office(), subject.customer(), subject.link(), ADDRESS))
          .isPresent();
    }
    assertRefused(foreignMerged, ADDRESS);
    assertRefused(foreignPrimary, ADDRESS);
  }

  @Test
  void 많은_고객이_합쳐져_있어도_매개변수_한도에_걸리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(owner, ADDRESS);
    jdbcTemplate.update(
        """
        INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,
                              retention_until)
        SELECT ?, '합친 고객', ?, 'test', 'test', current_date + 30
        FROM generate_series(1, 22000)
        """,
        kept.office(),
        owner.membership().getId());
    jdbcTemplate.update(
        """
        INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,
                                        executed_by_membership_id)
        SELECT ?, id, ? FROM customer WHERE office_id = ? AND name = '합친 고객'
        """,
        kept.customer(),
        owner.membership().getId(),
        kept.office());

    UUID send = reserve(kept.office(), kept.customer(), kept.link(), ADDRESS).orElseThrow();
    store.completeSafely(send, "large-group", Outcome.ACCEPTED);
    store.record(send, "large-group", ADDRESS, Outcome.COMPLAINT);

    assertRefused(kept, ADDRESS);
  }

  private Optional<UUID> reserve(long office, long customer, long link, String address) {
    return new TransactionTemplate(transactions)
        .execute(
            status ->
                store.startSending(
                    office, customer, link, address, recipientGroup.people(office, customer)));
  }

  private List<Integer> exclusiveLocksWhenSuppressing() {
    List<Integer> held = new ArrayList<>();
    doAnswer(
            invocation -> {
              held.add(
                  jdbcTemplate.queryForObject(
                      "SELECT COUNT(*) FROM pg_locks WHERE locktype = 'advisory'"
                          + " AND mode = 'ExclusiveLock' AND pid = pg_backend_pid()",
                      Integer.class));
              return invocation.callRealMethod();
            })
        .when(jdbc)
        .sql(argThat(sql -> sql != null && sql.contains("INSERT INTO guest_email_suppression")));
    return held;
  }

  @Test
  void 처음에_찾지_못한_신고는_그사이_발송_결과가_저장돼도_사무소_잠금_없이_저장하지_않는다() throws Exception {
    Subject subject = subject();
    UUID send =
        reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
    List<Integer> locks = exclusiveLocksWhenSuppressing();
    doAnswer(
            invocation -> {
              store.completeSafely(send, "racing-complaint", Outcome.ACCEPTED);
              return invocation.callRealMethod();
            })
        .when(jdbc)
        .sql(argThat(sql -> sql != null && sql.endsWith("FOR UPDATE OF c")));

    store.record(null, "racing-complaint", ADDRESS, Outcome.COMPLAINT);
    store.completeSafely(send, "racing-complaint", Outcome.ACCEPTED);
    store.record(null, "racing-complaint", ADDRESS, Outcome.COMPLAINT);

    assertThat(suppressions(subject)).isEqualTo(1);
    assertThat(locks).isNotEmpty().allMatch(held -> held == 1);
  }

  private record Queue(SesGuestFeedbackConsumer consumer, SqsClient sqs) {
    private void assertDeleted(int times) {
      verify(sqs, times(times))
          .deleteMessage(
              org.mockito.ArgumentMatchers.<Consumer<DeleteMessageRequest.Builder>>any());
    }
  }

  private Queue queue(String type, String messageId, String... recipients) {
    var addresses = Stream.of(recipients).map(address -> Map.of("emailAddress", address)).toList();
    Map<String, Object> event =
        switch (type) {
          case "Complaint" ->
              Map.of(
                  "notificationType", type,
                  "mail", Map.of("messageId", messageId),
                  "complaint", Map.of("complainedRecipients", addresses));
          case "Bounce" ->
              Map.of(
                  "notificationType",
                  type,
                  "mail",
                  Map.of("messageId", messageId),
                  "bounce",
                  Map.of("bounceType", "Permanent", "bouncedRecipients", addresses));
          default ->
              Map.of(
                  "notificationType", type,
                  "mail", Map.of("messageId", messageId),
                  "delivery", Map.of("recipients", List.of(recipients)));
        };
    String body =
        mapper.writeValueAsString(
            Map.of(
                "Type",
                "Notification",
                "TopicArn",
                TOPIC,
                "Message",
                mapper.writeValueAsString(event)));
    var sqs = mock(SqsClient.class);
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
    when(sqs.receiveMessage(
            org.mockito.ArgumentMatchers.<Consumer<ReceiveMessageRequest.Builder>>any()))
        .thenReturn(
            ReceiveMessageResponse.builder()
                .messages(Message.builder().body(body).build())
                .build());
    return new Queue(
        new SesGuestFeedbackConsumer(
            mapper,
            store,
            applicationStore,
            Clock.systemUTC(),
            "https://sqs.ap-northeast-2.amazonaws.com/111111111111/feedback",
            TOPIC,
            sqs),
        sqs);
  }

  @ParameterizedTest
  @ValueSource(strings = {"Complaint", "Bounce"})
  void 발송_결과보다_먼저_온_거부는_지우지_않고_다시_받아_저장한_뒤에_지운다(String type) throws Exception {
    Subject subject = subject();
    UUID send =
        reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
    Queue queue = queue(type, "early-refusal", ADDRESS);

    queue.consumer().poll();
    queue.assertDeleted(0);
    assertThat(suppressions(subject)).isZero();

    store.completeSafely(send, "early-refusal", Outcome.ACCEPTED);
    queue.consumer().poll();
    queue.assertDeleted(1);
    assertThat(suppressions(subject)).isEqualTo(1);
  }

  @Test
  void 회원_메일도_발송_결과보다_먼저_온_신고를_지우지_않고_다시_받아_저장한다() {
    UUID send = applicationStore.reserve("member@example.invalid", "AUTH_SIGNUP", null);
    Queue queue = queue("Complaint", "early-member-complaint", "member@example.invalid");

    queue.consumer().poll();
    queue.assertDeleted(0);

    applicationStore.complete(send, "early-member-complaint", true, false);
    queue.consumer().poll();
    queue.assertDeleted(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM application_mail_suppression", Long.class))
        .isEqualTo(1);
  }

  @Test
  void 받는_사람_가운데_일부만_찾으면_찾은_거부는_저장하고_메시지는_남긴다() throws Exception {
    Subject subject = subject();
    UUID send =
        reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
    store.completeSafely(send, "partly-linked", Outcome.ACCEPTED);
    Queue queue = queue("Complaint", "partly-linked", ADDRESS, "unknown@example.invalid");

    queue.consumer().poll();

    assertThat(suppressions(subject)).isEqualTo(1);
    queue.assertDeleted(0);
  }

  @Test
  void 거부가_아닌_결과는_보낸_메일을_찾지_못해도_지운다() {
    Queue queue = queue("Delivery", "unknown-delivery", ADDRESS);

    queue.consumer().poll();

    queue.assertDeleted(1);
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
    return subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
  }

  private Subject subject(TestData.Staff owner, String address) throws Exception {
    var cookie = cookieOf(owner);
    long customer = createCustomer(cookie, "고객 인입 검증", null, owner.membership().getId());
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", address, customer);
    var start = today().plusDays(10);
    long coordination =
        createCoordination(cookie, customer, null, start, start.plusDays(3), newProperty(cookie))
            .get("coordinationId")
            .longValue();
    String token = issueToken(cookie, coordination);
    long link =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_customer_link WHERE coordination_id = ?",
            Long.class,
            coordination);
    return new Subject(owner.office().getId(), customer, link, token, cookie);
  }

  @Test
  void unconfirmedDeliverySurvivesCallerRollbackAndBlocksAnImmediateReservation() throws Exception {
    var subject = subject();
    UUID id = reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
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
    assertThatThrownBy(() -> reserve(subject.office(), subject.customer(), subject.link(), ADDRESS))
        .isInstanceOf(BusinessException.class);

    store.record(id, "isolated-feedback", ADDRESS, Outcome.DELIVERED);
    assertThat(reserve(subject.office(), subject.customer(), subject.link(), ADDRESS)).isPresent();
  }

  private record Subject(long office, long customer, long link, String token, Cookie cookie) {}
}
