package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.GuestEmailFeedbackStore.Outcome;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.security.SecurityProperties;
import com.sairo.be.global.support.TokenGenerator;
import com.sairo.be.support.ErrorResponseAssertions;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class GuestEmailFeedbackStoreIntegrationTest extends VisitIntegrationTestBase {
  private static final String ADDRESS = "feedback@example.invalid";
  private static final String OTHER_ADDRESS = "second@example.invalid";
  @Autowired private GuestEmailFeedbackStore store;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private SecurityProperties security;
  @Autowired private Clock clock;
  @MockitoSpyBean private TokenGenerator tokenGenerator;
  @MockitoSpyBean private StubMailSender stubMail;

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

  private boolean reserveWhileChanging(Subject subject, Callable<?> change) throws Exception {
    var audience = store.audience(subject.office(), subject.customer(), ADDRESS).orElseThrow();
    change.call();
    try {
      return store.reserve(audience, subject.link()) != null;
    } catch (BusinessException e) {
      return false;
    }
  }

  private void anotherMerged(TestData.Staff owner, Subject kept) throws Exception {
    long customer =
        jdbcTemplate.queryForObject(
            "INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
                + " data_purpose, retention_until) VALUES (?, '더 합친 고객', ?, 'test', 'test',"
                + " current_date + 30) RETURNING id",
            Long.class,
            kept.office(),
            owner.membership().getId());
    merge(kept, new Subject(kept.office(), customer, 0, null, null));
  }

  private Callable<?> merging(TestData.Staff owner, Subject kept) {
    return () -> {
      anotherMerged(owner, kept);
      return null;
    };
  }

  private GuestEmailFeedbackStore storeChangingBeforeEachJudgement(
      int changes, Callable<?> change, AtomicInteger judged) {
    JdbcClient watched =
        (JdbcClient)
            Proxy.newProxyInstance(
                JdbcClient.class.getClassLoader(),
                new Class<?>[] {JdbcClient.class},
                (proxy, method, arguments) -> {
                  if (method.getName().equals("sql")
                      && ((String) arguments[0]).contains("judgement AS")
                      && judged.incrementAndGet() <= changes) {
                    change.call();
                  }
                  return method.invoke(jdbcClient, arguments);
                });
    return new GuestEmailFeedbackStore(watched, security, clock, transactions, false, true);
  }

  @Test
  void 판정할_때마다_병합이_바뀌면_네_번_만에_그만두고_보내지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(owner, ADDRESS);
    var judged = new AtomicInteger();
    var changing = storeChangingBeforeEachJudgement(4, merging(owner, kept), judged);
    var audience = changing.audience(kept.office(), kept.customer(), ADDRESS).orElseThrow();

    assertThatThrownBy(() -> changing.reserve(audience, kept.link()))
        .isInstanceOf(BusinessException.class);

    assertThat(judged).hasValue(4);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM guest_email_delivery_feedback", Long.class))
        .isZero();
  }

  @Test
  void 세_번_바뀐_뒤_병합이_멈추면_마지막_구성원으로_판정한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(owner, ADDRESS);
    Subject refused = subject(owner, ADDRESS);
    feedback(refused, ADDRESS, Outcome.PERMANENT_BOUNCE);
    var judged = new AtomicInteger();
    var changing = storeChangingBeforeEachJudgement(3, merging(owner, kept), judged);

    var first = changing.audience(kept.office(), kept.customer(), ADDRESS).orElseThrow();
    UUID send = changing.reserve(first, kept.link());
    assertThat(judged).hasValue(4);
    assertThat(sends(send)).isEqualTo(1);
    store.completeSafely(send, "settled", Outcome.ACCEPTED);

    judged.set(0);
    var step = new AtomicInteger();
    var joining =
        storeChangingBeforeEachJudgement(
            3,
            () -> {
              if (step.incrementAndGet() == 3) {
                merge(kept, refused);
              } else {
                anotherMerged(owner, kept);
              }
              return null;
            },
            judged);
    var second = joining.audience(kept.office(), kept.customer(), ADDRESS).orElseThrow();
    assertThatThrownBy(() -> joining.reserve(second, kept.link()))
        .isInstanceOf(BusinessException.class);
    assertThat(judged).hasValue(4);
  }

  @Test
  void 예약을_확인하는_사이에_거부한_고객이_합쳐지면_보내지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(owner, ADDRESS);
    Subject merged = subject(owner, OTHER_ADDRESS);
    feedback(merged, OTHER_ADDRESS, Outcome.COMPLAINT);

    boolean reserved =
        reserveWhileChanging(
            kept,
            () -> {
              merge(kept, merged);
              return null;
            });

    assertThat(reserved).isFalse();
  }

  @Test
  void 예약을_확인하는_사이에_병합이_취소되면_남의_거부로_막지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(owner, ADDRESS);
    Subject merged = subject(owner, OTHER_ADDRESS);
    feedback(merged, OTHER_ADDRESS, Outcome.COMPLAINT);
    merge(kept, merged);
    assertRefused(kept, ADDRESS);

    boolean reserved =
        reserveWhileChanging(
            kept,
            () ->
                jdbcTemplate.update(
                    "DELETE FROM customer_merge_log WHERE merged_customer_id = ?",
                    merged.customer()));

    assertThat(reserved).isTrue();
    assertRefused(merged, OTHER_ADDRESS);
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
      feedback(subject, OTHER_ADDRESS, Outcome.COMPLAINT);
      jdbcTemplate.update(
          "UPDATE customer SET email = ? WHERE id = ?", ADDRESS, subject.customer());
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

  private void whileSending(Callable<?> change) {
    doAnswer(
            invocation -> {
              Object code = invocation.callRealMethod();
              try (var pool = Executors.newSingleThreadExecutor()) {
                pool.submit(change).get(20, TimeUnit.SECONDS);
              }
              return code;
            })
        .when(tokenGenerator)
        .numericCode(anyInt());
  }

  private void assertNotSent(Subject subject) throws Exception {
    ErrorResponseAssertions.assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + subject.token() + "/portal/otp", "{}", null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(stubMail.sent()).noneMatch(message -> ADDRESS.equals(message.to()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT outcome FROM guest_email_delivery_feedback WHERE customer_id = ?"
                    + " ORDER BY created_at DESC LIMIT 1",
                Integer.class,
                subject.customer()))
        .isEqualTo(1);
    assertThat(redisTemplate.keys("sairo:customer-portal-otp:*"))
        .allMatch(key -> key.contains(":customer:"));
  }

  @Test
  void 예약한_뒤_수신_거부가_도착하면_보내지_않고_실패로_남긴다() throws Exception {
    Subject subject = subject();
    UUID earlier =
        reserve(subject.office(), subject.customer(), subject.link(), ADDRESS).orElseThrow();
    store.completeSafely(earlier, "earlier-send", Outcome.ACCEPTED);
    whileSending(
        () -> {
          store.record(null, "earlier-send", ADDRESS, Outcome.COMPLAINT);
          return null;
        });

    assertNotSent(subject);
  }

  @Test
  void 예약한_뒤_거부한_고객이_합쳐지면_보내지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(owner, ADDRESS);
    Subject merged = subject(owner, OTHER_ADDRESS);
    feedback(merged, OTHER_ADDRESS, Outcome.COMPLAINT);
    whileSending(
        () -> {
          merge(kept, merged);
          return null;
        });

    assertNotSent(kept);
  }

  @Test
  void 메일을_보내는_동안에는_동의_잠금이_풀리지_않게_트랜잭션을_유지한다() throws Exception {
    Subject subject = subject();
    var held = new CopyOnWriteArrayList<Boolean>();
    doAnswer(
            invocation -> {
              held.add(TransactionSynchronizationManager.isActualTransactionActive());
              return invocation.callRealMethod();
            })
        .when(stubMail)
        .send(any());

    mockMvc
        .perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + subject.token() + "/portal/otp", "{}", null))
        .andExpect(status().isOk());

    assertThat(held).containsExactly(true);
    assertThat(stubMail.sent()).anyMatch(message -> ADDRESS.equals(message.to()));
  }

  private Optional<UUID> reserve(long office, long customer, long link, String address) {
    return store.audience(office, customer, address).map(people -> store.reserve(people, link));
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
