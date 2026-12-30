package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockWaits;
import com.sairo.be.support.LockWaits.Lock;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.ReauthenticationCheck;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntUnaryOperator;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class OpsStepUpRequiredIntegrationTest extends OpsConsoleTestBase {

  @Autowired private TransactionTemplate transaction;
  @Autowired private DataSource dataSource;
  @MockitoSpyBean private OperatorStepUpState stepUpState;

  private BillingFixtures fixtures;
  private TestData.Staff owner;
  private Instant now;

  @BeforeEach
  void setUp() {
    fixtures = new BillingFixtures(jdbcTemplate);
    owner = staff(OfficeMembershipRole.OWNER);
    now = Instant.now();
  }

  private record Target(
      String url, String body, String ifMatch, String table, long id, Lock lastLock) {}

  private ReauthenticationCheck check() {
    return new ReauthenticationCheck(jdbcTemplate, transaction, stepUpState);
  }

  private ReauthenticationCheck.Call call(
      Operator operator,
      Cookie cookie,
      Target target,
      String auditAction,
      ResultMatcher success,
      ErrorCode replay) {
    return new ReauthenticationCheck.Call(
        operator.id(),
        () -> {
          var request = jsonPost(target.url(), target.body(), cookie);
          return mockMvc.perform(
              target.ifMatch() == null ? request : request.header("If-Match", target.ifMatch()));
        },
        target.table(),
        target.id(),
        target.lastLock(),
        auditAction,
        success,
        replay);
  }

  private void verify(Operator operator, Target target, String auditAction, ErrorCode replay)
      throws Throwable {
    verify(operator, target, auditAction, status().isOk(), replay);
  }

  private void verify(
      Operator operator, Target target, String auditAction, ResultMatcher success, ErrorCode replay)
      throws Throwable {
    Cookie cookie = sessionOf(operator);
    check()
        .acceptsTheSameRequestOnceAfterReauthentication(
            call(operator, cookie, target, auditAction, success, replay),
            () -> expireStepUp(cookie),
            () ->
                post("/api/ops/auth/step-up", "{\"otpCode\":\"" + otp(operator) + "\"}", cookie)
                    .andExpect(status().isOk()));
  }

  private void verifyLostAuthority(Operator operator, Target target) throws Exception {
    Cookie cookie = sessionOf(operator);
    stepUp(cookie);
    check()
        .rejectsWhenAuthorityIsLostWhileWaiting(
            call(operator, cookie, target, null, status().isOk(), null));
  }

  private long created(String url, String body, OperatorRole creator, String idField)
      throws Exception {
    return json(post(url, body, sessionOf(operator("작성담당", creator)))
            .andExpect(status().isCreated())
            .andReturn())
        .get(idField)
        .asLong();
  }

  private Target rawAccess() throws Exception {
    long id =
        created(
            "/api/ops/raw-access-requests",
            "{\"requestType\":\"RAW_VIEW\",\"targetType\":\"OFFICE\",\"targetId\":"
                + owner.office().getId()
                + ",\"purpose\":\"고객 문의 대응\",\"scope\":\"READ_ONLY\",\"requestedExpiresMinutes\":30,"
                + "\"basisType\":\"LEGAL_BASIS\",\"basisNote\":\"법적 근거 확인\"}",
            OperatorRole.SUPPORT,
            "requestId");
    return new Target(
        "/api/ops/raw-access-requests/" + id + "/approve",
        "",
        null,
        "ops_approval_request",
        id,
        Lock.row("ops_approval_request", id));
  }

  @Test
  void 원문_접근_승인은_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("승인담당", OperatorRole.PRIVACY),
        rawAccess(),
        "RAW_ACCESS_APPROVED",
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 원문_접근_승인은_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("승인담당", OperatorRole.PRIVACY), rawAccess());
  }

  private Target deletion(String action, String body) {
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        owner.user().getId());
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO deletion_queue (target_type, target_id, reason, scheduled_at) VALUES"
                + " ('MEMBER', ?, '회원 탈퇴', now() - interval '1 minute') RETURNING id",
            Long.class,
            owner.user().getId());
    return new Target(
        "/api/ops/deletion-queue/" + id + "/" + action,
        body,
        null,
        "deletion_queue",
        id,
        Lock.row("deletion_queue", id));
  }

  private Target cancellation() {
    return deletion("cancel", "{\"reason\":\"분쟁 접수\"}");
  }

  private Target exclusion() {
    return exclusion(operator("보류승인", OperatorRole.PRIVACY));
  }

  private Target exclusion(Operator approver) {
    OffsetDateTime hold = OffsetDateTime.now().plusMonths(3);
    return deletion(
        "exclude",
        "{\"exclusionReason\":\"분쟁 진행 중\",\"holdExpiresAt\":\""
            + hold
            + "\",\"exclusionReviewedAt\":\""
            + hold.minusMonths(1)
            + "\",\"approvedByOperatorId\":"
            + approver.id()
            + "}");
  }

  private Target holdApproval(Operator approver) throws Exception {
    Target request = exclusion(approver);
    Cookie requester = sessionOf(operator("보류요청", OperatorRole.PRIVACY));
    stepUp(requester);
    post(request.url(), request.body(), requester).andExpect(status().isOk());
    long version =
        jdbcTemplate.queryForObject(
            "SELECT hold_request_version FROM deletion_queue WHERE id = ?",
            Long.class,
            request.id());
    return new Target(
        request.url() + "/approve",
        "{\"requestVersion\":" + version + "}",
        null,
        request.table(),
        request.id(),
        request.lastLock());
  }

  private Target execution() {
    return deletion("execute", "");
  }

  @Test
  void 파기_취소는_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("파기담당", OperatorRole.PRIVACY),
        cancellation(),
        "DELETION_QUEUE_CANCELLED",
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 파기_취소는_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("파기담당", OperatorRole.PRIVACY), cancellation());
  }

  @Test
  void 보존_예외는_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("파기담당", OperatorRole.PRIVACY),
        exclusion(),
        "DELETION_QUEUE_HOLD_REQUESTED",
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 보존_예외는_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("파기담당", OperatorRole.PRIVACY), exclusion());
  }

  @Test
  void 보존_예외_승인은_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    Operator approver = operator("승인담당", OperatorRole.PRIVACY);

    verify(
        approver, holdApproval(approver), "DELETION_QUEUE_EXCLUDED", ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 보존_예외_승인은_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    Operator approver = operator("승인담당", OperatorRole.PRIVACY);

    verifyLostAuthority(approver, holdApproval(approver));
  }

  @Test
  void 파기_실행은_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("파기담당", OperatorRole.PRIVACY),
        execution(),
        "DELETION_QUEUE_EXECUTED",
        status().isAccepted(),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 파기_실행은_잠금을_기다리는_사이_자격을_잃으면_아무것도_지우지_않는다() throws Throwable {
    String before = member();

    verifyLostAuthority(operator("파기담당", OperatorRole.PRIVACY), execution());

    assertThat(member()).isEqualTo(before);
  }

  @Test
  void 파기를_시작한_뒤에_자격을_잃어도_지운_사실은_실행_기록으로_남는다() throws Exception {
    Operator operator = operator("파기담당", OperatorRole.PRIVACY);
    Cookie cookie = sessionOf(operator);
    stepUp(cookie);
    Target target = execution();
    String before = member();
    Lock memberRow = Lock.row("app_user", owner.user().getId());

    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<ResultActions> response =
          transaction.execute(
              status -> {
                memberRow.hold(jdbcTemplate);
                var running = pool.submit(() -> post(target.url(), target.body(), cookie));
                LockWaits.awaitWaiter(jdbcTemplate, running, memberRow);
                jdbcTemplate.update(
                    "DELETE FROM operator_role_assignment WHERE operator_account_id = ?",
                    operator.id());
                return running;
              });
      response.get(60, TimeUnit.SECONDS).andExpect(status().isAccepted());
    }

    assertThat(member()).isNotEqualTo(before);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT executed_by_operator_id FROM deletion_queue WHERE id = ? AND executed_at"
                    + " IS NOT NULL",
                Long.class,
                target.id()))
        .isEqualTo(operator.id());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = 'DELETION_QUEUE_EXECUTED'"
                    + " AND target_id = ?",
                Long.class,
                target.id()))
        .isEqualTo(1);
  }

  private void disconnect(int backend) {
    assertThat(
            jdbcTemplate.queryForObject("SELECT pg_terminate_backend(?)", Boolean.class, backend))
        .isTrue();
  }

  private ResultActions disconnectedWhileWaiting(
      Target target, Cookie cookie, Lock lock, IntUnaryOperator victim) throws Exception {
    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<ResultActions> response =
          transaction.execute(
              status -> {
                lock.hold(jdbcTemplate);
                var running = pool.submit(() -> post(target.url(), target.body(), cookie));
                int waiter = LockWaits.awaitWaiter(jdbcTemplate, running, lock);
                disconnect(victim.applyAsInt(waiter));
                return running;
              });
      return response.get(60, TimeUnit.SECONDS);
    }
  }

  private String queueAndMember(Target target) {
    return jdbcTemplate.queryForObject(
            "SELECT to_jsonb(q)::text || ' audits=' || (SELECT count(*) FROM ops_audit_log) FROM"
                + " deletion_queue q WHERE q.id = ?",
            String.class,
            target.id())
        + member();
  }

  private void unavailableUntilReconnected(Operator operator, Target target, ResultMatcher success)
      throws Exception {
    Cookie cookie = sessionOf(operator);
    stepUp(cookie);
    String before = queueAndMember(target);
    for (Lock lock :
        List.of(
            Lock.row("operator_account", operator.id()),
            Lock.advisory("deletion-hold-scope"),
            target.lastLock())) {
      assertError(
          disconnectedWhileWaiting(target, cookie, lock, waiter -> waiter),
          ErrorCode.SERVICE_UNAVAILABLE);
      assertThat(queueAndMember(target)).as(lock.argument()).isEqualTo(before);
    }
    post(target.url(), target.body(), cookie).andExpect(success);
    assertThat(queueAndMember(target)).isNotEqualTo(before);
  }

  @Test
  void 보존_예외_승인은_잠금을_얻다가_DB_연결이_끊기면_503이고_그대로_다시_할_수_있다() throws Exception {
    Operator approver = operator("승인담당", OperatorRole.PRIVACY);

    unavailableUntilReconnected(approver, holdApproval(approver), status().isOk());
  }

  @Test
  void 파기_실행은_잠금을_얻다가_DB_연결이_끊기면_503이고_그대로_다시_할_수_있다() throws Exception {
    unavailableUntilReconnected(
        operator("파기담당", OperatorRole.PRIVACY), execution(), status().isAccepted());
  }

  @Test
  void 보존_예외_승인을_쓴_뒤에_DB_연결이_끊기면_503으로_단정하지_않는다() throws Exception {
    Operator approver = operator("승인담당", OperatorRole.PRIVACY);
    Target target = holdApproval(approver);
    Cookie cookie = sessionOf(approver);
    stepUp(cookie);
    String before = queueAndMember(target);

    assertError(
        disconnectedWhileWaiting(target, cookie, Lock.inserts("ops_audit_log"), waiter -> waiter),
        ErrorCode.INTERNAL_ERROR);

    assertThat(queueAndMember(target)).isEqualTo(before);
  }

  @Test
  void 파기가_끝나기_전에_기록할_DB_연결이_끊기면_지우지_않고_503으로_단정하지도_않는다() throws Exception {
    Cookie cookie = sessionOf(operator("파기담당", OperatorRole.PRIVACY));
    stepUp(cookie);
    Target target = execution();
    String before = member();

    assertError(
        disconnectedWhileWaiting(
            target,
            cookie,
            Lock.row("app_user", owner.user().getId()),
            waiter ->
                jdbcTemplate.queryForObject(
                    "SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND granted AND "
                        + LockWaits.ADVISORY_KEY,
                    Integer.class,
                    "deletion-hold-scope")),
        ErrorCode.INTERNAL_ERROR);

    assertThat(member()).isEqualTo(before);
  }

  @Test
  void 파기를_시작한_뒤에_지우던_DB_연결이_끊기면_파기_실패로_기록한다() throws Exception {
    Cookie cookie = sessionOf(operator("파기담당", OperatorRole.PRIVACY));
    stepUp(cookie);
    Target target = execution();
    String before = member();

    disconnectedWhileWaiting(
            target, cookie, Lock.row("app_user", owner.user().getId()), waiter -> waiter)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.storageResult").value("FAILED"));

    assertThat(member()).isEqualTo(before);
  }

  @Test
  void 파기용_DB_연결을_얻지_못하면_실패로_기록하지_않고_그대로_다시_할_수_있다() throws Exception {
    Cookie cookie = sessionOf(operator("파기담당", OperatorRole.PRIVACY));
    stepUp(cookie);
    Target target = execution();
    String before = queueAndMember(target);
    var settings = dataSource.unwrap(HikariDataSource.class).getHikariConfigMXBean();
    long timeout = settings.getConnectionTimeout();
    List<Connection> occupied = new ArrayList<>();
    try {
      for (int i = 1; i < settings.getMaximumPoolSize(); i++) {
        occupied.add(dataSource.getConnection());
      }
      settings.setConnectionTimeout(1_000);
      assertError(post(target.url(), target.body(), cookie), ErrorCode.SERVICE_UNAVAILABLE);
    } finally {
      settings.setConnectionTimeout(timeout);
      for (Connection connection : occupied) {
        connection.close();
      }
    }

    assertThat(queueAndMember(target)).isEqualTo(before);
    post(target.url(), target.body(), cookie)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.storageResult").value("SUCCESS"))
        .andExpect(jsonPath("$.retryCount").value(0));
  }

  private String member() {
    return jdbcTemplate.queryForObject(
        "SELECT concat_ws('|', kakao_provider_key, email, phone, name) FROM app_user WHERE id = ?",
        String.class,
        owner.user().getId());
  }

  private Target intake() {
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO legal_guest_privacy_intake (office_id, link_kind, link_id, request_type,"
                + " requester_role, contact_channel, contact_encrypted, request_note, received_at,"
                + " internal_due_at) VALUES (?, 'APPROVER_PROPERTY', 1, 'ACCESS', 'SELF', 'EMAIL',"
                + " ?, '조건 열람 요청', now() - interval '1 day', now() + interval '2 days')"
                + " RETURNING id",
            Long.class,
            owner.office().getId(),
            textCipher.encrypt("requester@example.com"));
    return new Target(
        "/api/ops/guest-privacy-intakes/" + id + "/resolve",
        "{\"verificationResult\":\"VERIFIED\",\"action\":\"CONVERT\",\"legalBasis\":\"검토 완료\","
            + "\"requestScope\":\"조건\"}",
        null,
        "legal_guest_privacy_intake",
        id,
        Lock.row("legal_guest_privacy_intake", id));
  }

  @Test
  void 비회원_권리_요청_처리는_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("개인정보담당", OperatorRole.PRIVACY),
        intake(),
        "GUEST_PRIVACY_INTAKE_CONVERTED",
        ErrorCode.GUEST_INTAKE_ALREADY_CONVERTED);
  }

  @Test
  void 비회원_권리_요청_처리는_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("개인정보담당", OperatorRole.PRIVACY), intake());
  }

  private Target authorityRequest() throws Exception {
    long id =
        created(
            "/api/ops/authority-requests",
            "{\"receivedAt\":\"2026-11-01T09:00:00+09:00\",\"agencyType\":\"INVESTIGATION\","
                + "\"agencyName\":\"기관 예시\",\"documentReference\":\"문서-1\","
                + "\"legalBasisNote\":\"검토 대상 법령\",\"targetOfficeId\":"
                + owner.office().getId()
                + ",\"requestedItems\":\"가입 정보\"}",
            OperatorRole.PRIVACY,
            "requestId");
    return new Target(
        "/api/ops/authority-requests/" + id + "/close",
        "{\"decision\":\"PROVIDED\",\"providedItems\":\"가입 정보\",\"providedAt\":"
            + "\"2026-11-02T10:00:00+09:00\",\"officeNoticeStatus\":\"DEFERRED\"}",
        null,
        "legal_authority_request",
        id,
        Lock.row("legal_authority_request", id));
  }

  @Test
  void 자료_요청_종결은_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("보안담당", OperatorRole.SECURITY_ADMIN),
        authorityRequest(),
        "AUTHORITY_REQUEST_CLOSED",
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 자료_요청_종결은_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("보안담당", OperatorRole.SECURITY_ADMIN), authorityRequest());
  }

  private Instant days(long value) {
    return now.plus(Duration.ofDays(value));
  }

  private Target agreement(String action, String body) throws Exception {
    long event =
        fixtures.trialEvent("START_CUSTOMER", "FIXED_END", days(-1), days(30), days(60), "ACTIVE");
    long price = fixtures.price("2027-07-START", "START_CUSTOMER", days(60), "SCHEDULED", 29_900);
    long subscription =
        fixtures
            .subscription(owner.office().getId())
            .status("TRIAL")
            .trial(
                fixtures.trialEvent("GENERAL", "DURATION", days(-20), days(-10), null, "ENDED"),
                days(-10),
                days(10))
            .insert();
    long id =
        created(
            "/api/ops/start-customer-agreements",
            "{\"officeId\":"
                + owner.office().getId()
                + ",\"trialEventId\":"
                + event
                + ",\"priceScheduleId\":"
                + price
                + ",\"contractedOn\":\""
                + TimeRules.displayDate(now)
                + "\",\"contractReference\":\"SC-1\",\"weeklyUseConfirmed\":true,"
                + "\"monthlyInterviewConfirmed\":true,\"agreementTextVersion\":\"SC-2026-11\"}",
            OperatorRole.OPS,
            "agreementId");
    return new Target(
        "/api/ops/start-customer-agreements/" + id + "/" + action,
        body,
        "1",
        "billing_start_customer_agreement",
        id,
        action.equals("approve")
            ? Lock.advisory("billing:subscription:" + subscription)
            : Lock.row("billing_start_customer_agreement", id));
  }

  @Test
  void 시작_고객_합의_승인은_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("결제담당", OperatorRole.BILLING),
        agreement("approve", ""),
        "START_CUSTOMER_AGREEMENT_APPROVED",
        ErrorCode.VERSION_CONFLICT);
  }

  @Test
  void 시작_고객_합의_승인은_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("결제담당", OperatorRole.BILLING), agreement("approve", ""));
  }

  @Test
  void 시작_고객_합의_취소는_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("결제담당", OperatorRole.BILLING),
        agreement("revoke", "{\"reason\":\"합의 철회\"}"),
        "START_CUSTOMER_AGREEMENT_REVOKED",
        ErrorCode.VERSION_CONFLICT);
  }

  @Test
  void 시작_고객_합의_취소는_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(
        operator("결제담당", OperatorRole.BILLING), agreement("revoke", "{\"reason\":\"합의 철회\"}"));
  }

  private Target refundReview() {
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    long office = owner.office().getId();
    long subscription =
        fixtures.subscription(office).status("ACTIVE").period(days(-10), days(20)).insert();
    long consent =
        fixtures.consent(subscription, owner.user().getId(), office, 33_000, 3_000, 33_000);
    long invoice =
        fixtures
            .invoice(office, subscription, consent)
            .amount(30_000)
            .status("PAID")
            .period(days(-10), days(20))
            .insert();
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
                + " reason_event_id, status) VALUES (?, ?, 'DUPLICATE_CHARGE', 'INVOICE', ?,"
                + " 'RECEIVED') RETURNING id",
            Long.class,
            office,
            invoice,
            invoice);
    return new Target(
        "/api/ops/refund-requests/" + id + "/review",
        "{\"decision\":\"APPROVE\"}",
        null,
        "refund_request",
        id,
        Lock.advisory("billing:invoice:" + invoice));
  }

  @Test
  void 환불_심사는_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("결제담당", OperatorRole.BILLING),
        refundReview(),
        "REFUND_APPROVED",
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 환불_심사는_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("결제담당", OperatorRole.BILLING), refundReview());
  }

  private Target trialApproval() throws Exception {
    long id =
        created(
            "/api/ops/trial-events",
            "{\"name\":\"가을 체험\",\"startsAt\":\""
                + OffsetDateTime.ofInstant(days(-1), ZoneOffset.ofHours(9))
                + "\",\"endsAt\":\""
                + OffsetDateTime.ofInstant(days(30), ZoneOffset.ofHours(9))
                + "\"}",
            OperatorRole.OPS,
            "eventId");
    return new Target(
        "/api/ops/trial-events/" + id + "/approve",
        "",
        null,
        "trial_event",
        id,
        Lock.advisory("billing:trial-event-general-window"));
  }

  private Target trialStop() {
    long id = fixtures.trialEvent("GENERAL", "DURATION", days(-1), days(30), null, "ACTIVE");
    return new Target(
        "/api/ops/trial-events/" + id + "/stop",
        "",
        null,
        "trial_event",
        id,
        Lock.row("trial_event", id));
  }

  @Test
  void 체험_이벤트_승인은_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("운영담당", OperatorRole.OPS),
        trialApproval(),
        "TRIAL_EVENT_APPROVED",
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 체험_이벤트_승인은_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("운영담당", OperatorRole.OPS), trialApproval());
  }

  @Test
  void 체험_이벤트_중단은_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("운영담당", OperatorRole.OPS),
        trialStop(),
        "TRIAL_EVENT_STOPPED",
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 체험_이벤트_중단은_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("운영담당", OperatorRole.OPS), trialStop());
  }

  private Target officeChange() {
    long id =
        jdbcTemplate.queryForObject(
            "INSERT INTO office_change_request (office_id, requested_by_membership_id, change_type,"
                + " requested_values, status) VALUES (?, ?, 'ADDRESS', '{\"address\":\"새 주소\"}',"
                + " 'PENDING_REVIEW') RETURNING id",
            Long.class,
            owner.office().getId(),
            owner.membership().getId());
    return new Target(
        "/api/ops/office-change-requests/" + id + "/approve",
        "",
        null,
        "office_change_request",
        id,
        Lock.row("office", owner.office().getId()));
  }

  @Test
  void 사무소_정보_변경_승인은_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    verify(
        operator("심사담당", OperatorRole.REVIEW),
        officeChange(),
        "OFFICE_CHANGE_APPROVED",
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 사무소_정보_변경_승인은_잠금을_기다리는_사이_자격을_잃으면_처리하지_않는다() throws Throwable {
    verifyLostAuthority(operator("심사담당", OperatorRole.REVIEW), officeChange());
  }
}
