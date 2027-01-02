package com.sairo.be.domain.visit.service;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.service.GuestEmailSendLock;
import com.sairo.be.domain.legal.service.OfficeSubprocessingGate;
import com.sairo.be.domain.legal.service.SubprocessingConsentCopy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.GuestEmailFeedbackStore.Outcome;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.delivery.mail.feedback.enabled=true",
      "sairo.privacy.guest-consent.enabled=true",
      "sairo.privacy.guest-consent.customer-email-gate=true",
      "sairo.privacy.guest-consent.subject-hmac-secret=guest-consent-test-subject-secret-0123456789",
      "sairo.privacy.subprocessing-consent.enabled=true",
      "sairo.privacy.subprocessing-consent.customer-email-gate=true"
    })
class GuestEmailSendOrderIntegrationTest extends VisitIntegrationTestBase {

  private static final String ADDRESS = "send-order@example.invalid";
  private static final String OTHER_ADDRESS = "send-order-other@example.invalid";
  private static final String PURPOSE = "CUSTOMER_EMAIL_VERIFICATION";
  private static final Pattern CODE = Pattern.compile("인증번호 ([0-9]{6})");
  private static final String OFFICE_CONSENT = "/api/offices/current/subprocessing-consent";

  private enum Refusal {
    고객_철회(
        "SELECT max(recorded_at) FROM guest_privacy_consent_event WHERE event_type = 'WITHDRAWAL'"),
    사무소_철회(
        "SELECT max(recorded_at) FROM office_subprocessing_consent_event"
            + " WHERE event_type = 'WITHDRAWAL'"),
    신고("SELECT max(recorded_at) FROM guest_email_suppression"),
    신고한_고객_병합("SELECT max(executed_at) FROM customer_merge_log");

    private final String savedAt;

    Refusal(String savedAt) {
      this.savedAt = savedAt;
    }
  }

  private enum Reissue {
    없음,
    같은_번호,
    옛_서버
  }

  private enum Busy {
    사무소_동의,
    발송,
    고객_동의
  }

  @MockitoSpyBean private GuestEmailFeedbackStore store;
  @MockitoSpyBean private StubMailSender stubMail;
  @MockitoSpyBean private OfficeSubprocessingGate officeGate;
  @MockitoSpyBean private GuestConsentLedger ledger;
  @MockitoSpyBean private StringRedisTemplate redis;
  @Autowired private GuestEmailSendLock sendLock;
  @Autowired private AdvisoryLock advisoryLock;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private DataSource dataSource;

  private final ExecutorService pool = Executors.newCachedThreadPool();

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
    mockMvc
        .perform(
            jsonPostAs(
                OFFICE_CONSENT,
                "{\"noticeVersion\":\"2.0\",\"providerListVersion\":\"2.0\",\"copyVersion\":\""
                    + SubprocessingConsentCopy.VERSION
                    + "\",\"purposeCodes\":[\"SERVICE_INFRA\",\""
                    + PURPOSE
                    + "\"]}",
                cookie))
        .andExpect(status().isOk());
    long customer = createCustomer(cookie, "발송 순서 고객", null, staff.membership().getId());
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", address, customer);
    var start = today().plusDays(10);
    long coordination =
        createCoordination(cookie, customer, null, start, start.plusDays(3), newProperty(cookie))
            .get("coordinationId")
            .longValue();
    Subject subject = new Subject(staff, cookie, customer, issueToken(cookie, coordination));
    consent(subject);
    return subject;
  }

  private void consent(Subject subject) throws Exception {
    mockMvc.perform(consentRequest(subject)).andExpect(status().isOk());
  }

  private MockHttpServletRequestBuilder consentRequest(Subject subject) {
    return jsonPostAs(
        link(subject) + "/consents",
        "{\"noticeVersion\":\""
            + NOTICE_VERSION
            + "\",\"copyVersion\":\""
            + GuestConsentCopy.EMAIL_VERSION
            + "\",\"purposeCodes\":[\""
            + PURPOSE
            + "\"]}",
        null);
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

  private UUID sentMail(Subject subject) throws Exception {
    assertThat(request(subject)).isEqualTo(200);
    return jdbcTemplate.queryForObject(
        "SELECT id FROM guest_email_delivery_feedback WHERE customer_id = ?",
        UUID.class,
        subject.customer());
  }

  private int merge(Subject kept, Subject merged) throws Exception {
    return mockMvc
        .perform(
            jsonPostAs(
                    "/api/customers/merge",
                    "{\"primaryCustomerId\":"
                        + kept.customer()
                        + ",\"mergedCustomerId\":"
                        + merged.customer()
                        + ",\"conflictResolutionNote\":\"같은 사람 중복 등록\","
                        + "\"mergedCustomerVersion\":"
                        + customerVersion(merged.customer())
                        + "}",
                    kept.cookie())
                .header("If-Match", String.valueOf(customerVersion(kept.customer()))))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private Callable<Integer> refusal(Refusal kind, Subject kept, Subject other) throws Exception {
    return switch (kind) {
      case 고객_철회 -> () -> withdraw(kept);
      case 사무소_철회 ->
          () ->
              mockMvc
                  .perform(
                      jsonPostAs(
                          OFFICE_CONSENT + "/withdrawals",
                          "{\"purposeCodes\":[\"" + PURPOSE + "\"]}",
                          kept.cookie()))
                  .andReturn()
                  .getResponse()
                  .getStatus();
      case 신고 -> {
        UUID earlier = sentMail(other);
        assertThat(merge(kept, other)).isEqualTo(200);
        yield () -> {
          store.record(earlier, "send-order", OTHER_ADDRESS, Outcome.COMPLAINT);
          return 200;
        };
      }
      case 신고한_고객_병합 -> {
        store.record(sentMail(other), "send-order", OTHER_ADDRESS, Outcome.COMPLAINT);
        yield () -> merge(kept, other);
      }
    };
  }

  private List<Timestamp> startedAt(Subject subject) {
    return jdbcTemplate.queryForList(
        "SELECT created_at FROM guest_email_delivery_feedback WHERE customer_id = ?"
            + " ORDER BY created_at",
        Timestamp.class,
        subject.customer());
  }

  private long mailsTo(String address) {
    return stubMail.sent().stream().filter(message -> address.equals(message.to())).count();
  }

  private void assertNothingStartsNow(Subject subject, int started) throws Exception {
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
    jdbcTemplate.update("UPDATE guest_email_delivery_feedback SET outcome = 5");
    long sent = mailsTo(ADDRESS);
    assertThat(request(subject)).isEqualTo(403);
    assertThat(startedAt(subject)).hasSize(started);
    assertThat(mailsTo(ADDRESS)).isEqualTo(sent);
  }

  @ParameterizedTest
  @EnumSource(Refusal.class)
  void 전송을_시작하는_중에_온_거부는_시작_기록보다_늦게_저장되고_그_뒤로는_시작하지_않는다(Refusal kind) throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(staff, ADDRESS);
    Callable<Integer> refuse = refusal(kind, kept, subject(staff, OTHER_ADDRESS));
    var refused = new AtomicReference<Future<Integer>>();
    doAnswer(
            invocation -> {
              Object started = invocation.callRealMethod();
              refused.set(pool.submit(refuse));
              awaitAdvisoryWaiterOr(refused.get());
              assertThat(refused.get().isDone()).isFalse();
              return started;
            })
        .when(AopTestUtils.<GuestEmailFeedbackStore>getUltimateTargetObject(store))
        .startSending(any(), eq(kept.customer()), any(), any(), any());

    assertThat(request(kept)).isEqualTo(200);

    assertThat(refused.get().get(20, TimeUnit.SECONDS)).isEqualTo(200);
    Timestamp saved = jdbcTemplate.queryForObject(kind.savedAt, Timestamp.class);
    assertThat(startedAt(kept)).singleElement().matches(started -> !started.after(saved));
    assertThat(mailsTo(ADDRESS)).isEqualTo(1);
    reset(store);
    assertNothingStartsNow(kept, 1);
  }

  @ParameterizedTest
  @EnumSource(Refusal.class)
  void 거부가_먼저_저장되면_기다리던_요청은_전송을_시작하지_않는다(Refusal kind) throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(staff, ADDRESS);
    Callable<Integer> refuse = refusal(kind, kept, subject(staff, OTHER_ADDRESS));
    doAnswer(
            invocation -> {
              assertThat(pool.submit(refuse).get(20, TimeUnit.SECONDS)).isEqualTo(200);
              return invocation.callRealMethod();
            })
        .when(officeGate)
        .tryHoldConsent(any());

    assertThat(request(kept)).isEqualTo(403);

    assertThat(startedAt(kept)).isEmpty();
    assertThat(mailsTo(ADDRESS)).isZero();
  }

  @ParameterizedTest
  @EnumSource(Refusal.class)
  void 메일_서버를_기다리는_동안에는_연결과_잠금을_쥐지_않아_거부가_바로_저장된다(Refusal kind) throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(staff, ADDRESS);
    Callable<Integer> refuse = refusal(kind, kept, subject(staff, OTHER_ADDRESS));
    var connections = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
    var observed = new AtomicReference<String>();
    doAnswer(
            invocation -> {
              int busy = connections.getActiveConnections();
              long locks =
                  jdbcTemplate.queryForObject(
                      "SELECT COUNT(*) FROM pg_locks WHERE locktype = 'advisory'", Long.class);
              int started = startedAt(kept).size();
              int saved = pool.submit(refuse).get(20, TimeUnit.SECONDS);
              observed.set(
                  TransactionSynchronizationManager.isActualTransactionActive()
                      + " "
                      + busy
                      + " "
                      + locks
                      + " "
                      + started
                      + " "
                      + saved);
              return invocation.callRealMethod();
            })
        .when(stubMail)
        .send(argThat(message -> message != null && ADDRESS.equals(message.to())));

    assertThat(request(kept)).isEqualTo(200);

    assertThat(observed).hasValue("false 0 0 1 200");
    assertNothingStartsNow(kept, 1);
  }

  @Test
  void 전송을_시작하는_중에_철회하면_보낸_번호도_쓸_수_없다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    var withdrawal = new AtomicReference<Future<Integer>>();
    doAnswer(
            invocation -> {
              Object started = invocation.callRealMethod();
              withdrawal.set(pool.submit(() -> withdraw(subject)));
              awaitAdvisoryWaiterOr(withdrawal.get());
              return started;
            })
        .when(AopTestUtils.<GuestEmailFeedbackStore>getUltimateTargetObject(store))
        .startSending(any(), any(), any(), any(), any());

    assertThat(request(subject)).isEqualTo(200);

    assertThat(withdrawal.get().get(20, TimeUnit.SECONDS)).isEqualTo(200);
    assertThat(verify(subject, codeSentTo(ADDRESS))).isEqualTo(422);
    jdbcTemplate.update("DELETE FROM rate_limit_counter");
    assertError(
        mockMvc.perform(jsonPostAs(link(subject) + "/portal/otp", "{}", null)),
        ErrorCode.GUEST_CONSENT_REQUIRED);
  }

  @Test
  void 합쳐진_고객이_직접_철회했으면_남은_고객에게도_보내지_않고_다시_동의해야_보낸다() throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(staff, ADDRESS);
    Subject merged = subject(staff, OTHER_ADDRESS);
    assertThat(withdraw(merged)).isEqualTo(200);
    assertThat(merge(kept, merged)).isEqualTo(200);

    assertError(
        mockMvc.perform(jsonPostAs(link(kept) + "/portal/otp", "{}", null)),
        ErrorCode.GUEST_CONSENT_REQUIRED);
    mockMvc
        .perform(authedGet(link(kept) + "/consents", null))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.purposes[?(@.purposeCode == '" + PURPOSE + "')].state").value("WITHDRAWN"));
    assertThat(startedAt(kept)).isEmpty();

    consent(kept);

    assertThat(request(kept)).isEqualTo(200);
    assertThat(mailsTo(ADDRESS)).isEqualTo(1);
  }

  @Test
  void 합치기_전에_철회한_뒤_남은_고객이_새로_동의했으면_보낸다() throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Subject merged = subject(staff, OTHER_ADDRESS);
    assertThat(withdraw(merged)).isEqualTo(200);
    Subject kept = subject(staff, ADDRESS);
    assertThat(merge(kept, merged)).isEqualTo(200);

    assertThat(request(kept)).isEqualTo(200);
  }

  @Test
  void 동의를_저장하는_중에_다른_고객이_철회하면_나중에_합쳐도_철회가_이긴다() throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(staff, ADDRESS);
    Subject merged = subject(staff, OTHER_ADDRESS);
    assertThat(withdraw(kept)).isEqualTo(200);
    var withdrawal = new AtomicReference<Future<Integer>>();
    doAnswer(
            invocation -> {
              withdrawal.set(pool.submit(() -> withdraw(merged)));
              awaitAdvisoryWaiterOr(withdrawal.get());
              return invocation.callRealMethod();
            })
        .when(ledger)
        .appendConsent(any(), any(), any(), any(), any(), any());

    consent(kept);

    assertThat(withdrawal.get().get(20, TimeUnit.SECONDS)).isEqualTo(200);
    assertThat(merge(kept, merged)).isEqualTo(200);
    assertError(
        mockMvc.perform(jsonPostAs(link(kept) + "/portal/otp", "{}", null)),
        ErrorCode.GUEST_CONSENT_REQUIRED);
    assertThat(mailsTo(ADDRESS)).isZero();
  }

  private Future<?> hold(CountDownLatch release, Runnable lock) throws Exception {
    var held = new CountDownLatch(1);
    Future<?> holder =
        pool.submit(
            () ->
                new TransactionTemplate(transactions)
                    .executeWithoutResult(
                        status -> {
                          lock.run();
                          held.countDown();
                          try {
                            release.await(60, TimeUnit.SECONDS);
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                        }));
    assertThat(held.await(20, TimeUnit.SECONDS)).isTrue();
    return holder;
  }

  private Runnable lockOf(Busy busy, Subject subject) {
    Long office = subject.staff().office().getId();
    return switch (busy) {
      case 사무소_동의 ->
          () ->
              advisoryLock.lockForTransaction(
                  "privacy:subprocessing-consent:" + office + ":SERVICE_INFRA");
      case 발송 -> () -> sendLock.holdToChangeRefusal(office);
      case 고객_동의 ->
          () ->
              ledger.lock(
                  office,
                  ledger.subject(office, subject.customer()),
                  List.of(GuestConsentPurpose.CUSTOMER_EMAIL_VERIFICATION));
    };
  }

  private MockHttpServletResponse requestWithin(Subject subject, int seconds) throws Exception {
    return pool.submit(
            () ->
                mockMvc
                    .perform(jsonPostAs(link(subject) + "/portal/otp", "{}", null))
                    .andReturn()
                    .getResponse())
        .get(seconds, TimeUnit.SECONDS);
  }

  private static void assertBusy(MockHttpServletResponse response) throws Exception {
    assertThat(response.getStatus()).isEqualTo(429);
    assertThat(response.getHeader("Retry-After")).isEqualTo("3");
    assertThat(response.getContentAsString()).contains("RATE_LIMITED");
  }

  @ParameterizedTest
  @EnumSource(Busy.class)
  void 잠금을_얻지_못한_발송은_기다리지_않고_물러나며_횟수도_쓰지_않아_곧바로_다시_보낼_수_있다(Busy busy) throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    var connections = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
    var release = new CountDownLatch(1);
    Future<?> holder = hold(release, lockOf(busy, subject));
    try {
      for (int attempt = 0; attempt < 5; attempt++) {
        assertBusy(requestWithin(subject, 5));
      }
      assertThat(connections.getActiveConnections()).isEqualTo(1);
      assertThat(startedAt(subject)).isEmpty();
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);

    assertThat(request(subject)).isEqualTo(200);
    assertThat(mailsTo(ADDRESS)).isEqualTo(1);
  }

  @Test
  void 고객_행이_잠겨_있으면_발송은_횟수를_쓰지_않고_물러나_풀리면_곧바로_보낼_수_있다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    var release = new CountDownLatch(1);
    Future<?> holder = hold(release, () -> lockRow(subject));
    try {
      for (int attempt = 0; attempt < 5; attempt++) {
        assertBusy(requestWithin(subject, 10));
      }
      assertThat(startedAt(subject)).isEmpty();
      assertThat(mailsTo(ADDRESS)).isZero();
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);

    assertThat(request(subject)).isEqualTo(200);
    assertThat(mailsTo(ADDRESS)).isEqualTo(1);
  }

  private MockHttpServletResponse withdrawal(Subject subject) throws Exception {
    return mockMvc
        .perform(
            jsonPostAs(
                link(subject) + "/consents/withdrawals",
                "{\"purposeCodes\":[\"" + PURPOSE + "\"]}",
                null))
        .andReturn()
        .getResponse();
  }

  private long consentEvents(String type) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM guest_privacy_consent_event WHERE event_type = ?", Long.class, type);
  }

  private static void assertNotSaved(MockHttpServletResponse response) throws Exception {
    assertBusy(response);
    assertThat(response.getContentAsString()).contains("CONSENT_NOT_SAVED");
  }

  @Test
  void 병합이_오래_걸려도_동의와_철회는_연결을_붙잡지_않고_저장하지_못했다고_답하며_다시_하면_저장된다() throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(staff, ADDRESS);
    Subject other = subject(staff, OTHER_ADDRESS);
    Subject third = subject(staff, "send-order-third@example.invalid");
    assertThat(withdraw(third)).isEqualTo(200);
    var connections = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
    var release = new CountDownLatch(1);
    Future<?> holder = hold(release, () -> lockRow(kept));
    Future<Integer> merged = pool.submit(() -> merge(kept, other));
    try {
      awaitRowWaiter();
      List<Future<MockHttpServletResponse>> waiting = new ArrayList<>();
      for (int i = 0; i < 9; i++) {
        waiting.add(pool.submit(() -> withdrawal(kept)));
      }
      for (Future<MockHttpServletResponse> response : waiting) {
        assertNotSaved(response.get(20, TimeUnit.SECONDS));
      }
      assertNotSaved(
          pool.submit(() -> mockMvc.perform(consentRequest(third)).andReturn().getResponse())
              .get(10, TimeUnit.SECONDS));
      assertThat(merged.isDone()).isFalse();
      assertThat(connections.getActiveConnections()).isEqualTo(2);
      assertThat(consentEvents("WITHDRAWAL")).isEqualTo(1);
      assertThat(consentEvents("CONSENT")).isEqualTo(3);
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);
    assertThat(merged.get(20, TimeUnit.SECONDS)).isEqualTo(200);

    assertThat(withdrawal(kept).getStatus()).isEqualTo(200);
    consent(third);
    assertThat(consentEvents("WITHDRAWAL")).isEqualTo(2);
    assertThat(consentEvents("CONSENT")).isEqualTo(4);
  }

  private Set<String> codeKeys() {
    return redisTemplate.keys("sairo:customer-portal-otp:*").stream()
        .filter(key -> redisTemplate.type(key) == DataType.HASH)
        .collect(Collectors.toSet());
  }

  @ParameterizedTest
  @EnumSource(Reissue.class)
  void 시작_기록이_저장되지_않으면_그_발급의_번호만_지운다(Reissue reissue) throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    Set<String> before = codeKeys();
    var stored = new AtomicReference<Set<String>>();
    doAnswer(
            invocation -> {
              Object started = invocation.callRealMethod();
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                      Set<String> added = codeKeys();
                      added.removeAll(before);
                      stored.set(added);
                      for (String key : added) {
                        switch (reissue) {
                          case 없음 -> {}
                          case 같은_번호 -> redisTemplate.opsForHash().put(key, "issue", "other");
                          case 옛_서버 -> redisTemplate.opsForHash().delete(key, "issue");
                        }
                      }
                      throw new DataAccessResourceFailureException("저장 실패");
                    }
                  });
              return started;
            })
        .when(AopTestUtils.<GuestEmailFeedbackStore>getUltimateTargetObject(store))
        .startSending(any(), any(), any(), any(), any());

    assertThat(request(subject)).isGreaterThanOrEqualTo(500);

    assertThat(stored.get()).hasSize(1);
    assertThat(codeKeys().containsAll(stored.get())).isEqualTo(reissue != Reissue.없음);
    assertThat(startedAt(subject)).isEmpty();
    assertThat(mailsTo(ADDRESS)).isZero();
  }

  @Test
  void 번호를_저장한_뒤_저장소_연결이_끊겨_지우지_못해도_번호에는_만료가_걸려_있다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    Set<String> before = codeKeys();
    var lost = new AtomicBoolean();
    doAnswer(
            invocation -> {
              lost.set(true);
              throw new RedisConnectionFailureException("연결 끊김");
            })
        .when(redis)
        .expire(any(), any(Duration.class));
    doAnswer(
            invocation -> {
              if (lost.get()) {
                throw new RedisConnectionFailureException("연결 끊김");
              }
              Object result = invocation.callRealMethod();
              lost.set(!before.containsAll(codeKeys()));
              return result;
            })
        .when(redis)
        .execute(ArgumentMatchers.<RedisScript<Object>>any(), anyList(), any(Object[].class));
    doAnswer(
            invocation -> {
              Object started = invocation.callRealMethod();
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                      throw new DataAccessResourceFailureException("저장 실패");
                    }
                  });
              return started;
            })
        .when(AopTestUtils.<GuestEmailFeedbackStore>getUltimateTargetObject(store))
        .startSending(any(), any(), any(), any(), any());

    assertThat(request(subject)).isGreaterThanOrEqualTo(500);

    assertThat(lost).isTrue();
    Set<String> left = codeKeys();
    left.removeAll(before);
    assertThat(left).hasSize(1).allMatch(key -> redis.getExpire(key) > 0);
    assertThat(startedAt(subject)).isEmpty();
    assertThat(mailsTo(ADDRESS)).isZero();
  }

  private void lockCounter(String rule) {
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT bucket_key FROM rate_limit_counter WHERE bucket_key LIKE ? FOR UPDATE",
                rule + ":%"))
        .isNotEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"visit-public-link-ip", "visit-public-link-token"})
  void 횟수_기록이_막혀도_철회는_짧게만_기다리고_풀리면_저장된다(String rule) throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    var release = new CountDownLatch(1);
    Future<?> holder = hold(release, () -> lockCounter(rule));
    try {
      assertNotSaved(pool.submit(() -> withdrawal(subject)).get(4, TimeUnit.SECONDS));
      assertThat(consentEvents("WITHDRAWAL")).isZero();
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);

    assertThat(withdrawal(subject).getStatus()).isEqualTo(200);
    assertThat(consentEvents("WITHDRAWAL")).isEqualTo(1);
  }

  @Test
  void 동의_횟수_기록이_막혀도_동의는_짧게만_기다리고_풀리면_저장된다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    assertThat(withdraw(subject)).isEqualTo(200);
    var release = new CountDownLatch(1);
    Future<?> holder = hold(release, () -> lockCounter("visit-guest-consent-write-subject"));
    try {
      assertNotSaved(
          pool.submit(() -> mockMvc.perform(consentRequest(subject)).andReturn().getResponse())
              .get(4, TimeUnit.SECONDS));
      assertThat(consentEvents("CONSENT")).isEqualTo(1);
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);

    consent(subject);
    assertThat(consentEvents("CONSENT")).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "visit-public-link-token",
        "customer-portal-send-ip",
        "customer-portal-send-interval",
        "customer-portal-send-link"
      })
  void 발송_횟수_기록이_막히면_짧게만_기다리고_물러난다(String rule) throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    assertThat(request(subject)).isEqualTo(200);
    jdbcTemplate.update(
        "UPDATE rate_limit_counter SET window_started_at = window_started_at - interval '2 hours'");
    var release = new CountDownLatch(1);
    Future<?> holder = hold(release, () -> lockCounter(rule));
    try {
      assertBusy(requestWithin(subject, 4));
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);

    assertThat(startedAt(subject)).hasSize(1);
    assertThat(mailsTo(ADDRESS)).isEqualTo(1);
  }

  @Test
  void 시작_기록_표가_막히면_서버_오류가_아니라_잠시_뒤_다시_보내라고_답한다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    Set<String> before = codeKeys();
    var release = new CountDownLatch(1);
    Future<?> holder =
        hold(
            release,
            () -> jdbcTemplate.execute("LOCK TABLE guest_email_delivery_feedback IN SHARE MODE"));
    try {
      assertBusy(requestWithin(subject, 10));
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);

    assertThat(startedAt(subject)).isEmpty();
    assertThat(codeKeys()).isEqualTo(before);
    assertThat(mailsTo(ADDRESS)).isZero();
  }

  private MockHttpServletResponse officeChange(String path, String body, Subject subject)
      throws Exception {
    return pool.submit(
            () ->
                mockMvc
                    .perform(jsonPostAs(OFFICE_CONSENT + path, body, subject.cookie()))
                    .andReturn()
                    .getResponse())
        .get(4, TimeUnit.SECONDS);
  }

  private long officeEvents() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM office_subprocessing_consent_event", Long.class);
  }

  @Test
  void 발송이_동의_잠금을_쥔_동안_대표의_동의와_철회는_짧게만_기다리고_풀리면_저장된다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    String withdrawal = "{\"purposeCodes\":[\"" + PURPOSE + "\"]}";
    String consent =
        "{\"noticeVersion\":\"2.0\",\"providerListVersion\":\"2.0\",\"copyVersion\":\""
            + SubprocessingConsentCopy.VERSION
            + "\",\"purposeCodes\":[\"SERVICE_INFRA\",\""
            + PURPOSE
            + "\"]}";
    var release = new CountDownLatch(1);
    Future<?> holder =
        hold(
            release,
            () -> assertThat(officeGate.tryHoldConsent(subject.staff().office().getId())).isTrue());
    try {
      assertNotSaved(officeChange("/withdrawals", withdrawal, subject));
      assertNotSaved(officeChange("", consent, subject));
      assertThat(officeEvents()).isEqualTo(2);
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);

    assertThat(officeChange("/withdrawals", withdrawal, subject).getStatus()).isEqualTo(200);
    assertThat(officeEvents()).isEqualTo(3);
    assertThat(officeChange("", consent, subject).getStatus()).isEqualTo(200);
    assertThat(officeEvents()).isEqualTo(4);
  }

  @Test
  void 함께_철회하다_선호를_저장하지_못하면_보낸_번호도_그대로_쓸_수_있다() throws Exception {
    Subject subject = subject(newStaff(OfficeMembershipRole.OWNER), ADDRESS);
    jdbcTemplate.update(
        "INSERT INTO customer_visit_preference (office_id, customer_id, preferred_weekdays,"
            + " preferred_start_time, preferred_end_time, active, retention_until, confirmed_at,"
            + " updated_at, version) VALUES (?, ?, 'MONDAY', '10:00', '18:00', true,"
            + " CURRENT_DATE + 30, now(), now(), 1)",
        subject.staff().office().getId(),
        subject.customer());
    assertThat(request(subject)).isEqualTo(200);
    var release = new CountDownLatch(1);
    Future<?> holder =
        hold(
            release,
            () ->
                jdbcTemplate.queryForList(
                    "SELECT customer_id FROM customer_visit_preference WHERE customer_id = ?"
                        + " FOR UPDATE",
                    subject.customer()));
    try {
      assertNotSaved(
          mockMvc
              .perform(
                  jsonPostAs(
                      link(subject) + "/consents/withdrawals",
                      "{\"purposeCodes\":[\""
                          + PURPOSE
                          + "\",\"CUSTOMER_DEFAULT_VISIT_PREFERENCE\"]}",
                      null))
              .andReturn()
              .getResponse());
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);

    assertThat(consentEvents("WITHDRAWAL")).isZero();
    assertThat(verify(subject, codeSentTo(ADDRESS))).isEqualTo(200);
  }

  private void lockRow(Subject subject) {
    jdbcTemplate.queryForList(
        "SELECT id FROM customer WHERE id = ? FOR UPDATE", subject.customer());
  }

  @Test
  void 병합이_고객_행을_기다리는_동안_온_발송은_물러나_사무소_철회를_막지_않는다() throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Subject kept = subject(staff, ADDRESS);
    Subject other = subject(staff, OTHER_ADDRESS);
    Callable<Integer> officeWithdrawal = refusal(Refusal.사무소_철회, kept, other);
    var release = new CountDownLatch(1);
    Future<?> holder = hold(release, () -> lockRow(kept));
    Future<Integer> merged = pool.submit(() -> merge(kept, other));
    try {
      awaitRowWaiter();
      assertBusy(requestWithin(kept, 5));
      assertThat(pool.submit(officeWithdrawal).get(5, TimeUnit.SECONDS)).isEqualTo(200);
      assertThat(merged.isDone()).isFalse();
    } finally {
      release.countDown();
    }
    holder.get(20, TimeUnit.SECONDS);
    assertThat(merged.get(20, TimeUnit.SECONDS)).isEqualTo(200);
    assertThat(startedAt(kept)).isEmpty();
  }

  private void awaitRowWaiter() throws Exception {
    Instant limit = Instant.now().plus(Duration.ofSeconds(20));
    while (jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM pg_locks WHERE locktype IN ('transactionid', 'tuple')"
                + " AND NOT granted",
            Long.class)
        == 0) {
      assertThat(Instant.now()).isBefore(limit);
      Thread.sleep(20);
    }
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
    assertThat(order).containsExactly("두 번째", "첫 번째 실패");
    assertThat(stubMail.sent()).noneMatch(message -> ADDRESS.equals(message.to()));
    assertThat(verify(subject, codeSentTo(OTHER_ADDRESS))).isEqualTo(200);
  }
}
