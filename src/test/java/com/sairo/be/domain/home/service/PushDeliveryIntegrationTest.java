package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.home.repository.NotificationAccessRepository;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository;
import com.sairo.be.domain.home.repository.PushDeliveryRepository;
import com.sairo.be.domain.home.repository.PushPreferenceRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MemberDevicePurge;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.PushSender;
import com.sairo.be.global.security.PrincipalSessions;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.NotificationFeed;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.RuntimeRoleDataSource;
import com.sairo.be.support.fixture.TestData;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
class PushDeliveryIntegrationTest extends PropertyIntegrationTestBase {

  private static final int MIGRATION = 170;
  private static final Instant START = Instant.parse("2027-01-04T03:00:00Z");

  private static final class Time extends Clock {

    private volatile Instant now = START;

    void pass(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  private static final class Provider implements PushSender {

    private final List<PushMessage> messages =
        java.util.Collections.synchronizedList(new ArrayList<>());
    private volatile Result result = Result.of(Outcome.ACCEPTED, null);
    private volatile boolean ready = true;

    @Override
    public boolean ready() {
      return ready;
    }

    @Override
    public Result send(PushMessage message) {
      messages.add(message);
      return result;
    }
  }

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private PushDeliveryRepository repository;
  @Autowired private PushPreferenceRepository preferences;
  @Autowired private NotificationAccessRepository access;
  @Autowired private NotificationDeliveryRepository emails;
  @Autowired private NotificationDeliveryService emailService;
  @Autowired private NotificationPublisher publisher;
  @Autowired private NotificationFeed feed;
  @Autowired private TextCipher cipher;
  @Autowired private MemberDevicePurge devicePurge;

  private final Time time = new Time();
  private final Provider provider = new Provider();
  private PushDeliveryService service;
  private TestData.Staff owner;
  private long device;

  @BeforeEach
  void start() {
    jdbcTemplate.update("DELETE FROM notification_feed_state");
    service = service();
    owner = newStaff(OfficeMembershipRole.OWNER);
    device = device(owner.user().getId(), "owner-phone", START.minusSeconds(60));
    assertThat(service.run()).isZero();
    time.pass(Duration.ofSeconds(15));
  }

  private static PushAudience listed(Long... offices) {
    return new PushAudience(
        "LISTED",
        java.util.Arrays.stream(offices)
            .map(String::valueOf)
            .collect(java.util.stream.Collectors.joining(",")));
  }

  private PushDeliveryService service() {
    return service(new PushAudience("ALL", ""));
  }

  private PushDeliveryService service(PushAudience audience) {
    return new PushDeliveryService(
        repository, preferences, access, emails, feed, provider, audience, cipher, time);
  }

  private long device(long userId, String address, Instant registeredAt) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO mobile_device (user_id, platform, token_hash, token_cipher, app_build,"
            + " token_kind, session_hash, created_at, last_registered_at)"
            + " VALUES (?, 'ANDROID', ?, ?, 1, 'FID', ?, ?, ?) RETURNING id",
        Long.class,
        userId,
        HmacSupport.sha256Hex(address),
        cipher.encrypt(address),
        HmacSupport.sha256Hex("session-" + address),
        Timestamp.from(registeredAt),
        Timestamp.from(registeredAt));
  }

  private long notice(long userId, Long officeId, String type, String target, Long targetId) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO notification (office_id, recipient_user_id, notification_type, message,"
            + " target_type, target_id, created_at, updated_at)"
            + " VALUES (?, ?, ?, '합성 고객 01012345678', ?, ?, ?, ?) RETURNING id",
        Long.class,
        officeId,
        userId,
        type,
        target,
        targetId,
        Timestamp.from(time.instant()),
        Timestamp.from(time.instant()));
  }

  private long security() {
    return notice(owner.user().getId(), owner.office().getId(), "SECURITY_ALERT", "NONE", null);
  }

  private Map<String, Object> record(long notificationId) {
    return jdbcTemplate.queryForMap(
        "SELECT status, attempt_count, last_error_code FROM push_delivery WHERE notification_id = ?",
        notificationId);
  }

  private String state(long notificationId) {
    Map<String, Object> row = record(notificationId);
    return row.get("status") + " " + row.get("last_error_code");
  }

  private long devices() {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM mobile_device", Long.class);
  }

  @Test
  void 켠_뒤의_알림만_기기마다_한_번_고정_문구로_보낸다() {
    jdbcTemplate.update(
        "UPDATE notification_feed_state SET active_since = ?", Timestamp.from(time.instant()));
    time.pass(Duration.ofSeconds(-5));
    long before = security();
    time.pass(Duration.ofSeconds(5));
    device(owner.user().getId(), "owner-tablet", START);
    long id = security();

    assertThat(service.run()).isEqualTo(2);
    assertThat(service.run()).isZero();
    service().run();

    assertThat(provider.messages)
        .extracting(PushSender.PushMessage::address)
        .containsExactlyInAnyOrder("owner-phone", "owner-tablet");
    assertThat(provider.messages)
        .allSatisfy(
            message -> {
              assertThat(message.notificationId()).isEqualTo(id);
              assertThat(message.installationId()).isTrue();
              assertThat(message.title() + message.body()).isEqualTo("보안 안내계정과 관련해 확인할 내용이 있습니다.");
            });
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM push_delivery WHERE notification_id = ?", Long.class, before))
        .isZero();
  }

  @Test
  void 오래_멈췄다가_켜지면_쌓인_대기와_멈춘_동안의_알림을_보내지_않는다() {
    provider.result = PushSender.Result.of(PushSender.Outcome.RETRY, "UNAVAILABLE");
    long waiting = security();
    service.run();
    provider.result = PushSender.Result.of(PushSender.Outcome.ACCEPTED, null);
    provider.messages.clear();

    time.pass(Duration.ofMinutes(3));
    security();
    time.pass(Duration.ofMinutes(4));
    assertThat(service.run()).isZero();

    assertThat(provider.messages).isEmpty();
    assertThat(state(waiting)).isEqualTo("EXPIRED PUSH_WAS_OFF");
    time.pass(Duration.ofSeconds(15));
    long fresh = security();
    assertThat(service.run()).isEqualTo(1);
    assertThat(state(fresh)).isEqualTo("ACCEPTED null");
  }

  @Test
  void 자격이_없으면_켜진_시각도_남기지_않고_아무것도_하지_않는다() {
    jdbcTemplate.update("DELETE FROM notification_feed_state");
    provider.ready = false;
    security();

    assertThat(service.run()).isZero();

    assertThat(jdbcTemplate.queryForList("SELECT * FROM notification_feed_state")).isEmpty();
    assertThat(jdbcTemplate.queryForList("SELECT * FROM push_delivery")).isEmpty();
  }

  @Test
  void 읽었거나_거둬들였거나_수신을_껐으면_보내지_않는다() {
    provider.result = PushSender.Result.of(PushSender.Outcome.RETRY, "UNAVAILABLE");
    long read = security();
    long retracted = security();
    long optional =
        notice(owner.user().getId(), owner.office().getId(), "EXPORT_SCHEDULE", "NONE", null);
    service.run();
    provider.messages.clear();
    provider.result = PushSender.Result.of(PushSender.Outcome.ACCEPTED, null);

    jdbcTemplate.update("UPDATE notification SET read_at = now() WHERE id = ?", read);
    jdbcTemplate.update("DELETE FROM notification WHERE id = ?", retracted);
    preferences.save(
        owner.user().getId(),
        com.sairo.be.domain.home.entity.PushCategory.DATA,
        false,
        time.instant());
    time.pass(Duration.ofMinutes(2));
    service.run();

    assertThat(provider.messages).isEmpty();
    assertThat(state(read)).isEqualTo("SKIPPED ALREADY_READ");
    assertThat(state(optional)).isEqualTo("SKIPPED OPTED_OUT");
    assertThat(jdbcTemplate.queryForList("SELECT * FROM push_delivery")).hasSize(2);
  }

  @Test
  void 탈퇴했거나_소속이_멈췄거나_대표가_아니면_보내지_않는다() {
    TestData.Staff suspended = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff left = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    device(suspended.user().getId(), "suspended", START);
    device(left.user().getId(), "left", START);
    long blocked = notice(suspended.user().getId(), null, "SECURITY_ALERT", "NONE", null);
    long gone = notice(left.user().getId(), owner.office().getId(), "SECURITY_ALERT", "NONE", null);
    long ownerOnly =
        notice(left.user().getId(), owner.office().getId(), "PAYMENT", "SUBSCRIPTION", null);
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        suspended.user().getId());
    assertThat(service.run()).isEqualTo(1);
    assertThat(state(blocked)).isEqualTo("SKIPPED NOT_AUTHORIZED");
    assertThat(state(gone)).isEqualTo("ACCEPTED null");
    assertThat(state(ownerOnly)).isEqualTo("SKIPPED NOT_AUTHORIZED");

    time.pass(Duration.ofSeconds(15));
    long after =
        notice(left.user().getId(), owner.office().getId(), "SECURITY_ALERT", "NONE", null);
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED', suspended_at = now() WHERE id = ?",
        left.membership().getId());
    assertThat(service.run()).isZero();
    assertThat(state(after)).isEqualTo("SKIPPED NOT_AUTHORIZED");
  }

  @Test
  void 같은_대상의_새_알림이_있으면_앞의_것은_보내지_않는다() {
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "합성고객");
    long first =
        notice(
            owner.user().getId(), owner.office().getId(), "ASSIGNEE_CHANGED", "CUSTOMER", customer);
    long second =
        notice(
            owner.user().getId(), owner.office().getId(), "ASSIGNEE_CHANGED", "CUSTOMER", customer);

    assertThat(service.run()).isEqualTo(1);
    assertThat(state(first)).isEqualTo("SKIPPED SUPERSEDED");
    assertThat(state(second)).isEqualTo("ACCEPTED null");
  }

  @Test
  void 일시_실패는_간격을_늘려_다섯_번_더_보내고_하루가_지나면_끝낸다() {
    provider.result = PushSender.Result.of(PushSender.Outcome.RETRY, "TIMEOUT");
    long id = security();
    service.run();
    service.run();
    assertThat(provider.messages).hasSize(1);

    for (Duration delay : PushDeliveryService.RETRY_DELAYS) {
      long parts = delay.toMinutes() / 4 + 1;
      for (long i = 0; i < parts; i++) {
        time.pass(Duration.ofMinutes(4));
        service.run();
      }
    }
    assertThat(provider.messages).hasSize(6);
    assertThat(record(id))
        .containsEntry("status", "FAILED")
        .containsEntry("attempt_count", 6)
        .containsEntry("last_error_code", "TIMEOUT");

    provider.result =
        new PushSender.Result(PushSender.Outcome.RETRY, "UNAVAILABLE", Duration.ofDays(2));
    long late = security();
    service.run();
    assertThat(state(late)).isEqualTo("EXPIRED UNAVAILABLE");
  }

  @Test
  void 등록이_사라진_기기만_지우고_다시_등록한_기기는_남긴다() {
    provider.result = PushSender.Result.of(PushSender.Outcome.UNREGISTERED, "UNREGISTERED");
    long id = security();
    service.run();

    assertThat(devices()).isZero();
    assertThat(state(id)).isEqualTo("FAILED UNREGISTERED");

    provider.result = PushSender.Result.of(PushSender.Outcome.REJECTED, "INVALID_ARGUMENT");
    device(owner.user().getId(), "owner-phone", time.instant());
    long rejected = security();
    service.run();
    assertThat(devices()).isEqualTo(1);
    assertThat(state(rejected)).isEqualTo("FAILED INVALID_ARGUMENT");
  }

  @Test
  void 자격이_거절되면_모두_멈추고_기기를_지우지_않으며_풀리면_이어서_보낸다() {
    provider.result = PushSender.Result.of(PushSender.Outcome.UNAUTHORIZED, "TOKEN_REJECTED");
    long first = security();
    long second = security();
    service.run();
    service.run();
    assertThat(provider.messages).hasSize(1);
    assertThat(devices()).isEqualTo(1);

    provider.result = PushSender.Result.of(PushSender.Outcome.ACCEPTED, null);
    time.pass(Duration.ofMinutes(3));
    service.run();
    assertThat(provider.messages).hasSize(1);
    time.pass(Duration.ofMinutes(3));
    assertThat(service.run()).isEqualTo(2);
    assertThat(record(first)).containsEntry("attempt_count", 1);
    assertThat(record(second)).containsEntry("attempt_count", 1);
  }

  @Test
  void 계약_알림은_오전_아홉_시부터_보낸다() {
    time.now = Instant.parse("2027-01-04T15:00:10Z");
    service.run();
    time.pass(Duration.ofSeconds(15));
    notice(owner.user().getId(), owner.office().getId(), "CONTRACT_EXPIRY", "NONE", null);
    service.run();
    assertThat(provider.messages).isEmpty();
    while (time.instant().isBefore(Instant.parse("2027-01-04T23:56:00Z"))) {
      time.pass(Duration.ofMinutes(4));
      service.run();
    }
    assertThat(provider.messages).isEmpty();
    time.pass(Duration.ofMinutes(4));
    assertThat(service.run()).isEqualTo(1);
  }

  @Test
  void 세션_표시가_없거나_삼십_일이_지난_기기에는_보내지_않고_오래된_기기를_지운다() {
    jdbcTemplate.update("UPDATE mobile_device SET session_hash = NULL WHERE id = ?", device);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    device(agent.user().getId(), "stale", START.minus(31, ChronoUnit.DAYS));
    security();
    notice(agent.user().getId(), owner.office().getId(), "SECURITY_ALERT", "NONE", null);

    service().run();

    assertThat(provider.messages).isEmpty();
    assertThat(jdbcTemplate.queryForList("SELECT id FROM mobile_device", Long.class))
        .containsExactly(device);
  }

  @Test
  void 두_서버가_함께_돌아도_한_번만_보낸다() throws Exception {
    for (int i = 0; i < 30; i++) {
      security();
    }
    PushDeliveryService other = service();
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      List<Callable<Integer>> runs = List.of(service::run, other::run);
      for (var run : executor.invokeAll(runs)) {
        run.get();
      }
    }
    service.run();

    assertThat(provider.messages)
        .extracting(PushSender.PushMessage::notificationId)
        .doesNotHaveDuplicates()
        .hasSize(30);
  }

  @Test
  void 목록에_든_사무소에만_행을_만들고_목록이_비었으면_아무것도_하지_않는다() {
    jdbcTemplate.update("DELETE FROM notification_feed_state");
    TestData.Staff outside = newStaff(OfficeMembershipRole.OWNER);
    device(outside.user().getId(), "outside", START);
    PushDeliveryService nobody = service(listed());
    PushDeliveryService only = service(listed(owner.office().getId()));
    assertThat(nobody.run()).isZero();
    assertThat(jdbcTemplate.queryForList("SELECT * FROM notification_feed_state")).isEmpty();
    only.run();
    time.pass(Duration.ofSeconds(15));
    long mine = security();
    long withoutOffice = notice(owner.user().getId(), null, "TERMS_CHANGED", "NONE", null);
    notice(outside.user().getId(), outside.office().getId(), "SECURITY_ALERT", "NONE", null);
    notice(outside.user().getId(), null, "TERMS_CHANGED", "NONE", null);
    notice(outside.user().getId(), owner.office().getId(), "SECURITY_ALERT", "NONE", null);

    assertThat(nobody.run()).isZero();
    assertThat(only.run()).isEqualTo(2);

    assertThat(
            jdbcTemplate.queryForList(
                "SELECT notification_id FROM push_delivery ORDER BY notification_id", Long.class))
        .containsExactly(mine, withoutOffice);
    assertThat(provider.messages)
        .extracting(PushSender.PushMessage::address)
        .containsOnly("owner-phone");
  }

  @Test
  void 모두로_넓혀도_지난_알림은_나가지_않고_좁히면_대기분도_보내지_않는다() {
    jdbcTemplate.update("DELETE FROM notification_feed_state");
    TestData.Staff outside = newStaff(OfficeMembershipRole.OWNER);
    device(outside.user().getId(), "outside", START);
    PushDeliveryService only = service(listed(owner.office().getId()));
    PushDeliveryService everyone = service();
    only.run();
    time.pass(Duration.ofSeconds(15));
    long old =
        notice(outside.user().getId(), outside.office().getId(), "SECURITY_ALERT", "NONE", null);
    only.run();
    time.pass(Duration.ofSeconds(15));

    assertThat(everyone.run()).isZero();
    time.pass(Duration.ofSeconds(15));
    provider.result = PushSender.Result.of(PushSender.Outcome.RETRY, "TIMEOUT");
    long fresh =
        notice(outside.user().getId(), outside.office().getId(), "SECURITY_ALERT", "NONE", null);
    everyone.run();
    assertThat(provider.messages).hasSize(1);
    assertThat(jdbcTemplate.queryForList("SELECT notification_id FROM push_delivery", Long.class))
        .containsExactly(fresh)
        .doesNotContain(old);

    provider.result = PushSender.Result.of(PushSender.Outcome.ACCEPTED, null);
    time.pass(Duration.ofMinutes(2));
    assertThat(only.run()).isZero();
    assertThat(provider.messages).hasSize(1);
    assertThat(state(fresh)).isEqualTo("SKIPPED NOT_IN_AUDIENCE");
  }

  @Test
  void 수신_설정은_목록에_든_사무소에만_열린다() {
    long user = owner.user().getId();
    long office = owner.office().getId();
    PushPreferenceService open = new PushPreferenceService(preferences, time, listed(office), true);
    assertThat(open.get(user, office).categories()).hasSize(5);
    for (PushPreferenceService closed :
        List.of(
            new PushPreferenceService(preferences, time, listed(office + 1), true),
            new PushPreferenceService(preferences, time, listed(), true),
            new PushPreferenceService(preferences, time, new PushAudience("ALL", ""), false))) {
      assertNotFound(() -> closed.get(user, office));
      assertNotFound(() -> closed.update(user, office, Map.of("VISIT", false)));
    }
    assertNotFound(() -> open.get(user, null));
  }

  private static void assertNotFound(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    org.assertj.core.api.Assertions.assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            BusinessException.class,
            error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
  }

  @Test
  void 보내던_서버가_사라지면_다른_서버가_십_분_뒤에_한_번만_보낸다() {
    provider.result = PushSender.Result.of(PushSender.Outcome.UNAUTHORIZED, "TOKEN_REJECTED");
    long id = security();
    service.run();
    provider.messages.clear();
    provider.result = PushSender.Result.of(PushSender.Outcome.ACCEPTED, null);
    time.pass(Duration.ofMinutes(4));
    PushDeliveryService other = service();
    other.run();
    time.pass(Duration.ofMinutes(2));
    assertThat(repository.claimDue(time.instant(), UUID.randomUUID(), 20)).hasSize(1);

    for (int i = 0; i < 3; i++) {
      assertThat(other.run()).isZero();
      time.pass(Duration.ofMinutes(4));
    }
    assertThat(provider.messages).isEmpty();
    assertThat(other.run()).isEqualTo(1);
    assertThat(other.run()).isZero();
    assertThat(state(id)).isEqualTo("ACCEPTED null");
  }

  @Test
  void 한_번에_백_건까지만_보내고_나머지는_다음에_보낸다() {
    for (int i = 0; i < 105; i++) {
      security();
    }
    assertThat(service.run()).isEqualTo(100);
    assertThat(service.run()).isEqualTo(5);
  }

  @Test
  void 서버를_내리면_새로_보내지_않고_집은_행을_돌려놓는다() {
    security();
    service.stop();
    assertThat(service.run()).isZero();
    assertThat(service().run()).isEqualTo(1);
  }

  @Test
  void 운영_서버가_만든_알림을_회원_서버가_보내고_운영_서버가_거둘_수_있다() throws Exception {
    DeployedRoles roles = new DeployedRoles(postgres);
    roles.apply();
    long office = owner.office().getId();
    long user = owner.user().getId();
    long registration =
        jdbcTemplate.queryForObject(
            "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
                + " registration_authority, real_estate_license_number,"
                + " business_registration_number, requested_office_name,"
                + " requested_representative_name, requested_representative_phone,"
                + " requested_address, applicant_registration_relation, rejection_reason,"
                + " reviewed_at) VALUES (?, 'REJECTED', 'INDIVIDUAL', '서울', 'LIC-PUSH',"
                + " '1234567890', '사무소', '홍대표', '010-0000-0000', '서울', '대표', '반려 사유',"
                + " now()) RETURNING id",
            Long.class,
            user);
    long inquiry =
        jdbcTemplate.queryForObject(
            "INSERT INTO support_inquiry (office_id, requester_user_id, category, status, content,"
                + " response_due_at) VALUES (?, ?, 'BUG', 'OPEN', '문의 본문', now()) RETURNING id",
            Long.class,
            office,
            user);
    try {
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.OPERATOR,
          () -> {
            publisher.publish(
                new Notice(
                    null, user, "OFFICE_REVIEW", "심사 결과", "OFFICE_REGISTRATION", registration));
            publisher.publish(
                new Notice(office, user, "SUPPORT_REPLY", "문의 답변", "SUPPORT_TICKET", inquiry));
            publisher.publishToOwners(
                office,
                new Notice(
                    office,
                    null,
                    "PAYMENT",
                    "결제 안내",
                    "SUBSCRIPTION",
                    null,
                    "PAYMENT_SUCCEEDED_RENEWAL",
                    "제목",
                    "본문"));
            publisher.publish(
                new Notice(
                    office, user, "INVITATION", "초대", "MEMBERSHIP", owner.membership().getId()));
          });
      jdbcTemplate.update("UPDATE notification SET created_at = ?", Timestamp.from(time.instant()));
      RuntimeRoleDataSource.as(
          dataSource, DeployedRoles.MEMBER, () -> assertThat(service.run()).isEqualTo(4));
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.OPERATOR,
          () -> {
            assertThat(publisher.retract("INVITATION", "MEMBERSHIP", owner.membership().getId()))
                .isEqualTo(1);
            assertThat(devicePurge.purgeAll(user)).isEqualTo(1);
          });
      assertThat(
              jdbcTemplate.queryForList(
                  "SELECT status || (device_id IS NULL) FROM push_delivery", String.class))
          .containsExactly("ACCEPTEDtrue", "ACCEPTEDtrue", "ACCEPTEDtrue");
    } finally {
      roles.remove();
    }
  }

  @Test
  void 푸시와_이메일은_서로_보내지_않고_기록도_섞지_않는다() {
    long office = owner.office().getId();
    publisher.publishToOwners(
        office,
        new Notice(
            office,
            null,
            "PAYMENT",
            "결제 안내",
            "SUBSCRIPTION",
            null,
            "PAYMENT_SUCCEEDED_RENEWAL",
            "제목",
            "본문"));
    long id =
        jdbcTemplate.queryForObject(
            "SELECT id FROM notification WHERE notification_type = 'PAYMENT'", Long.class);
    jdbcTemplate.update(
        "UPDATE notification SET created_at = ? WHERE id = ?", Timestamp.from(time.instant()), id);
    String email =
        "SELECT status || attempt_count FROM notification_delivery WHERE notification_id = ?";
    provider.result = PushSender.Result.of(PushSender.Outcome.RETRY, "TIMEOUT");

    service.run();
    assertThat(state(id)).isEqualTo("PENDING TIMEOUT");
    assertThat(jdbcTemplate.queryForList(email, String.class, id)).containsExactly("PENDING0");

    emailService.deliverDue();
    assertThat(jdbcTemplate.queryForList(email, String.class, id))
        .singleElement()
        .isNotEqualTo("PENDING0");
    assertThat(state(id)).isEqualTo("PENDING TIMEOUT");
    assertThat(provider.messages).hasSize(1);
  }

  @Test
  void 회원_서버_권한으로_발송하고_정리하며_운영_서버는_기록을_읽지_못한다() throws Exception {
    DeployedRoles roles = new DeployedRoles(postgres);
    roles.apply();
    try {
      assertThat(roles.verified(MIGRATION)).isTrue();
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> roles.rehearseRollback(MIGRATION))
          .hasMessageContaining("preserve the schema");
      jdbcTemplate.update("DELETE FROM mobile_device WHERE id = ?", device);
      roles.rehearseRollback(MIGRATION);
      device(owner.user().getId(), "owner-phone", START);
      long id = security();
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.MEMBER,
          () -> {
            assertThat(service().run()).isEqualTo(1);
            preferences.save(
                owner.user().getId(),
                com.sairo.be.domain.home.entity.PushCategory.VISIT,
                false,
                time.instant());
            assertThat(feed.once("role-check", time.instant())).isTrue();
            assertThat(feed.forgetBefore(time.instant().plusSeconds(1))).isPositive();
            jdbcTemplate.update("DELETE FROM notification WHERE id = ?", id);
          });
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.OPERATOR,
          () -> {
            assertThat(
                    devicePurge.purgeForOpaqueSession(
                        owner.user().getId(), PrincipalSessions.opaqueId("session-owner-phone")))
                .isEqualTo(1);
            jdbcTemplate.update(
                "DELETE FROM app_user_push_preference WHERE user_id = ?", owner.user().getId());
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> jdbcTemplate.queryForList("SELECT * FROM push_delivery"))
                .hasMessageContaining("push_delivery");
          });
      List<String> drift = new ArrayList<>();
      drift.addAll(
          DeployedRoles.privilegeDrift(
              "public.push_delivery", List.of("SELECT", "INSERT", "UPDATE", "DELETE"), List.of()));
      drift.remove("GRANT UPDATE (id) ON public.push_delivery TO " + DeployedRoles.MEMBER);
      drift.addAll(
          List.of(
              "ALTER TABLE public.push_delivery DROP CONSTRAINT uq_push_delivery_notification_device",
              "ALTER TABLE public.push_delivery DROP CONSTRAINT push_delivery_status_check",
              "ALTER TABLE public.push_delivery DROP CONSTRAINT push_delivery_device_id_fkey",
              "ALTER TABLE public.mobile_device DROP CONSTRAINT mobile_device_token_kind_check",
              "ALTER TABLE public.mobile_device ALTER token_kind DROP DEFAULT",
              "DROP INDEX public.ix_mobile_device_session",
              "DROP INDEX public.ix_push_delivery_due",
              "ALTER TABLE public.notification_event ADD COLUMN extra text",
              "GRANT SELECT ON public.app_user_push_preference TO " + DeployedRoles.OPERATOR,
              "REVOKE SELECT (session_hash) ON public.mobile_device FROM " + DeployedRoles.OPERATOR,
              "GRANT DELETE ON public.notification_feed_state TO " + DeployedRoles.MEMBER));
      roles.assertVerifyRejects(MIGRATION, drift);
      roles.assertVerifyRejects(
          128,
          List.of(
              "GRANT SELECT (token_cipher) ON public.mobile_device TO " + DeployedRoles.OPERATOR,
              "GRANT SELECT (token_hash) ON public.mobile_device TO " + DeployedRoles.OPERATOR,
              "GRANT SELECT ON public.mobile_device TO " + DeployedRoles.OPERATOR));
      for (String column : List.of("token_cipher", "token_hash")) {
        RuntimeRoleDataSource.as(
            dataSource,
            DeployedRoles.OPERATOR,
            () ->
                org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> jdbcTemplate.queryForList("SELECT " + column + " FROM mobile_device"))
                    .hasStackTraceContaining("permission denied"));
      }
    } finally {
      roles.remove();
    }
  }
}
