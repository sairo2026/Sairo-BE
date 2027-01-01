package com.sairo.be.domain.visit.service;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.GuestEmailFeedbackStore.Outcome;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.delivery.mail.feedback.enabled=true",
      "sairo.privacy.guest-consent.enabled=true",
      "sairo.privacy.guest-consent.customer-email-gate=true",
      "sairo.privacy.guest-consent.subject-hmac-secret=guest-consent-test-subject-secret-0123456789",
      "sairo.privacy.subprocessing-consent.enabled=true"
    })
class GuestEmailSendOrderIntegrationTest extends VisitIntegrationTestBase {

  private static final String ADDRESS = "send-order@example.invalid";
  private static final String OTHER_ADDRESS = "send-order-other@example.invalid";
  private static final String PURPOSE = "CUSTOMER_EMAIL_VERIFICATION";
  private static final Pattern CODE = Pattern.compile("인증번호 ([0-9]{6})");
  private static final long HOLD = 7_340_021L;

  @MockitoSpyBean private GuestEmailFeedbackStore store;
  @MockitoSpyBean private StubMailSender stubMail;

  private final ExecutorService pool = Executors.newFixedThreadPool(2);

  private record Subject(TestData.Staff staff, Cookie cookie, long customer, String token) {}

  @BeforeEach
  void publishSubprocessorDocuments() {
    long operatorId =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES ('send-order-op', '운영자', 'ACTIVE', true, 'x')"
                + " RETURNING id",
            Long.class);
    for (String docType : List.of("PROCESSING_OUTSOURCING", "SUBPROCESSORS")) {
      jdbcTemplate.update(
          "INSERT INTO policy_document (doc_type, version, status, body, change_summary,"
              + " requires_consent, effective_at, published_at, created_by_operator_id,"
              + " reviewed_by_operator_id, published_by_operator_id) VALUES (?, '2.0',"
              + " 'PUBLISHED', ?, '요약', true, now() - interval '2 hours', now(), ?, ?, ?)",
          docType,
          docType + " 2.0 본문",
          operatorId,
          operatorId,
          operatorId);
    }
  }

  @AfterEach
  void stopThreads() {
    pool.shutdownNow();
  }

  private Subject subject(TestData.Staff staff, String address) throws Exception {
    Cookie cookie = cookieOf(staff);
    long customer = createCustomer(cookie, "발송 순서 고객", null, staff.membership().getId());
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", address, customer);
    var start = today().plusDays(10);
    long coordination =
        createCoordination(cookie, customer, null, start, start.plusDays(3), newProperty(cookie))
            .get("coordinationId")
            .longValue();
    Subject subject = new Subject(staff, cookie, customer, issueToken(cookie, coordination));
    mockMvc
        .perform(
            jsonPostAs(
                link(subject) + "/consents",
                "{\"noticeVersion\":\""
                    + NOTICE_VERSION
                    + "\",\"copyVersion\":\""
                    + GuestConsentCopy.EMAIL_VERSION
                    + "\",\"purposeCodes\":[\""
                    + PURPOSE
                    + "\"]}",
                null))
        .andExpect(status().isOk());
    return subject;
  }

  private static String link(Subject subject) {
    return "/api/public/customer-visit-links/" + subject.token();
  }

  private int request(Subject subject) throws Exception {
    return mockMvc
        .perform(jsonPostAs(link(subject) + "/portal/otp", "{}", null))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private int withdraw(Subject subject) throws Exception {
    return mockMvc
        .perform(
            jsonPostAs(
                link(subject) + "/consents/withdrawals",
                "{\"purposeCodes\":[\"" + PURPOSE + "\"]}",
                null))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private int verify(Subject subject, String code) throws Exception {
    return mockMvc
        .perform(jsonPostAs(link(subject) + "/portal/verify", "{\"code\":\"" + code + "\"}", null))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private String codeSentTo(String address) {
    String body =
        stubMail.sent().stream()
            .filter(message -> address.equals(message.to()))
            .map(MailMessage::body)
            .reduce((first, second) -> second)
            .orElseThrow();
    Matcher matcher = CODE.matcher(body);
    assertThat(matcher.find()).isTrue();
    return matcher.group(1);
  }

  private void awaitAdvisoryWaiterOr(Future<?> finished) throws Exception {
    Instant limit = Instant.now().plus(Duration.ofSeconds(20));
    while (!finished.isDone()
        && jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted",
                Long.class)
            == 0) {
      assertThat(Instant.now()).isBefore(limit);
      Thread.sleep(20);
    }
  }

  private <T> Future<T> recorded(List<String> order, String name, Callable<T> call) {
    return pool.submit(
        () -> {
          T result = call.call();
          order.add(name);
          return result;
        });
  }

  private void recordSends(List<String> order) {
    doAnswer(
            invocation -> {
              order.add("발송");
              return invocation.callRealMethod();
            })
        .when(stubMail)
        .send(any());
  }

  @Test
  void 마지막_확인_중에_철회하면_발송이_끝난_뒤에_철회되고_번호도_지워진다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    var order = new CopyOnWriteArrayList<String>();
    var withdrawal = new AtomicReference<Future<Integer>>();
    recordSends(order);
    doAnswer(
            invocation -> {
              withdrawal.set(recorded(order, "철회", () -> withdraw(subject)));
              awaitAdvisoryWaiterOr(withdrawal.get());
              return invocation.callRealMethod();
            })
        .when(store)
        .requireNotRefused(any(), any());

    assertThat(request(subject)).isEqualTo(200);

    assertThat(withdrawal.get().get(20, TimeUnit.SECONDS)).isEqualTo(200);
    assertThat(order).containsExactly("발송", "철회");
    assertThat(verify(subject, codeSentTo(ADDRESS))).isEqualTo(422);
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
    assertError(
        mockMvc.perform(jsonPostAs(link(subject) + "/portal/otp", "{}", null)),
        ErrorCode.GUEST_CONSENT_REQUIRED);
    assertThat(order).containsExactly("발송", "철회");
  }

  private Object timed(
      List<String> marks, String name, org.mockito.invocation.InvocationOnMock call)
      throws Throwable {
    long started = System.nanoTime();
    try {
      return call.callRealMethod();
    } finally {
      long ended = System.nanoTime();
      marks.add(name + "@" + started + "@" + ended);
    }
  }

  private void measure(Subject subject, int people) throws Exception {
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
    jdbcTemplate.update("DELETE FROM guest_email_delivery_feedback");
    var marks = new CopyOnWriteArrayList<String>();
    doAnswer(call -> timed(marks, "group", call)).when(store).audience(any(), any(), any());
    doAnswer(call -> timed(marks, "reserve", call)).when(store).reserve(any(), any());
    doAnswer(call -> timed(marks, "recheck", call)).when(store).requireNotRefused(any(), any());
    doAnswer(call -> timed(marks, "send", call)).when(stubMail).send(any());
    assertThat(request(subject)).isEqualTo(200);
    long finished = System.nanoTime();
    long lockedFrom = 0;
    var line = new StringBuilder();
    for (String mark : marks) {
      String[] parts = mark.split("@");
      long from = Long.parseLong(parts[1]);
      long to = Long.parseLong(parts[2]);
      if ("group".equals(parts[0])) {
        lockedFrom = to;
      }
      line.append(' ').append(parts[0]).append('=').append((to - from) / 1000).append("us");
    }
    System.out.println(
        "MEASURE people=" + people + line + " heldAtMost=" + (finished - lockedFrom) / 1000 + "us");
  }

  @Test
  void 큰_병합_그룹에서_잠금을_잡는_시간을_잰다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    long office = subject.staff().office().getId();
    long member = subject.staff().membership().getId();
    int people = 1;
    for (int target : new int[] {1, 10, 1000, 22000}) {
      jdbcTemplate.update(
          "WITH added AS (INSERT INTO customer (office_id, name, managing_membership_id,"
              + " data_source, data_purpose, retention_until) SELECT ?, '합친 고객', ?, 'test',"
              + " 'test', current_date + 30 FROM generate_series(1, ?) RETURNING id) INSERT INTO"
              + " customer_merge_log (primary_customer_id, merged_customer_id,"
              + " executed_by_membership_id) SELECT ?, id, ? FROM added",
          office,
          member,
          target - people,
          subject.customer(),
          member);
      people = target;
      jdbcTemplate.execute("ANALYZE customer");
      jdbcTemplate.execute("ANALYZE customer_merge_log");
      for (int round = 0; round < 6; round++) {
        measure(subject, people);
      }
    }
    jdbcTemplate.update(
        "WITH added AS (INSERT INTO customer (office_id, name, managing_membership_id, data_source,"
            + " data_purpose, retention_until) SELECT ?, '다른 고객', ?, 'test', 'test', current_date"
            + " + 30 FROM generate_series(1, 40000) RETURNING id), pairs AS (SELECT id, row_number()"
            + " OVER (ORDER BY id) AS n FROM added) INSERT INTO customer_merge_log"
            + " (primary_customer_id, merged_customer_id, executed_by_membership_id) SELECT a.id,"
            + " b.id, ? FROM pairs a JOIN pairs b ON b.n = a.n + 1 WHERE a.n % 2 = 1",
        office, member, member);
    jdbcTemplate.execute("ANALYZE customer");
    jdbcTemplate.execute("ANALYZE customer_merge_log");
    Subject single = subject(subject.staff(), OTHER_ADDRESS);
    System.out.println("MEASURE mixed");
    for (int round = 0; round < 6; round++) {
      measure(subject, people);
    }
    for (int round = 0; round < 6; round++) {
      measure(single, 1);
    }
  }

  @Test
  void 철회가_먼저_끝나면_기다리던_요청은_보내지_않는다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    var order = new CopyOnWriteArrayList<String>();
    recordSends(order);
    doAnswer(
            invocation -> {
              Object audience = invocation.callRealMethod();
              assertThat(recorded(order, "철회", () -> withdraw(subject)).get(20, TimeUnit.SECONDS))
                  .isEqualTo(200);
              return audience;
            })
        .when(store)
        .audience(any(), any(), any());

    assertThat(request(subject)).isEqualTo(403);

    assertThat(order).containsExactly("철회");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM guest_email_delivery_feedback", Long.class))
        .isZero();
  }

  @Test
  void 앞_요청이_실패해도_뒤이어_발급한_번호는_지워지지_않는다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    var order = new CopyOnWriteArrayList<String>();
    var first = new AtomicBoolean(true);
    var second = new AtomicReference<Future<Integer>>();
    doAnswer(
            invocation -> {
              if (!first.getAndSet(false)) {
                return invocation.callRealMethod();
              }
              pool.submit(
                      () -> {
                        jdbcTemplate.update("DELETE FROM rate_limit_counter");
                        jdbcTemplate.update(
                            "UPDATE customer SET email = ? WHERE id = ?",
                            OTHER_ADDRESS,
                            subject.customer());
                      })
                  .get(20, TimeUnit.SECONDS);
              second.set(recorded(order, "두 번째", () -> request(subject)));
              awaitAdvisoryWaiterOr(second.get());
              order.add("첫 번째 실패");
              throw new MailDeliveryException(true, true, "TEST_REJECTED");
            })
        .when(stubMail)
        .send(any());

    assertThat(request(subject)).isGreaterThanOrEqualTo(400);

    assertThat(second.get().get(20, TimeUnit.SECONDS)).isEqualTo(200);
    assertThat(order).containsExactly("첫 번째 실패", "두 번째");
    assertThat(stubMail.sent()).noneMatch(message -> ADDRESS.equals(message.to()));
    assertThat(verify(subject, codeSentTo(OTHER_ADDRESS))).isEqualTo(200);
  }

  @Test
  void 예약_판정이_끝난_뒤_거부한_고객이_합쳐지면_보내기_직전에_막는다() throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(staff, ADDRESS);
    Subject refused = subject(staff, OTHER_ADDRESS);
    assertThat(request(refused)).isEqualTo(200);
    var send =
        jdbcTemplate.queryForObject(
            "SELECT id FROM guest_email_delivery_feedback WHERE customer_id = ?",
            UUID.class,
            refused.customer());
    store.record(send, "send-order", OTHER_ADDRESS, Outcome.COMPLAINT);
    jdbcTemplate.execute(
        "CREATE FUNCTION hold_reservation() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
            + " PERFORM pg_advisory_xact_lock("
            + HOLD
            + "); RETURN NEW; END $$");
    jdbcTemplate.execute(
        "CREATE TRIGGER hold_reservation BEFORE INSERT ON guest_email_delivery_feedback FOR EACH"
            + " ROW EXECUTE FUNCTION hold_reservation()");
    try (Connection holder = jdbcTemplate.getDataSource().getConnection();
        var statement = holder.createStatement()) {
      statement.execute("SELECT pg_advisory_lock(" + HOLD + ")");
      try {
        Future<Integer> request = pool.submit(() -> request(kept));
        awaitAdvisoryWaiterOr(request);
        assertThat(request.isDone()).isFalse();
        mergeRow(kept.customer(), refused.customer(), staff.membership().getId());
        statement.execute("SELECT pg_advisory_unlock(" + HOLD + ")");
        assertThat(request.get(20, TimeUnit.SECONDS)).isEqualTo(403);
      } finally {
        statement.execute("SELECT pg_advisory_unlock_all()");
      }
    } finally {
      jdbcTemplate.execute("DROP TRIGGER hold_reservation ON guest_email_delivery_feedback");
      jdbcTemplate.execute("DROP FUNCTION hold_reservation()");
    }

    assertThat(stubMail.sent()).noneMatch(message -> ADDRESS.equals(message.to()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT outcome FROM guest_email_delivery_feedback WHERE customer_id = ?",
                Integer.class,
                kept.customer()))
        .isEqualTo(1);
  }
}
