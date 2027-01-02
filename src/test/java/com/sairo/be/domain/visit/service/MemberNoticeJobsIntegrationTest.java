package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.sairo.be.domain.home.repository.NotificationAccessRepository;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository;
import com.sairo.be.domain.home.repository.PushDeliveryRepository;
import com.sairo.be.domain.home.repository.PushPreferenceRepository;
import com.sairo.be.domain.home.service.PushAudience;
import com.sairo.be.domain.home.service.PushDeliveryJob;
import com.sairo.be.domain.home.service.PushDeliveryService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.MemberNoticeJob;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.fcm.FcmPushSender;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.MemberNoticeWorker;
import com.sairo.be.global.support.NotificationFeed;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoleDataSource;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.TestData;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.core.convert.ConversionService;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
class MemberNoticeJobsIntegrationTest extends VisitOutcomeTestBase {

  private static final List<String> SENT = new CopyOnWriteArrayList<>();
  private static final HttpServer PROVIDER = provider();
  private static String account;

  @Autowired private List<MemberNoticeJob> jobs;
  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private Clock clock;
  @Autowired private TextCipher cipher;
  @Autowired private NotificationPublisher publisher;
  @Autowired private PushDeliveryRepository deliveries;
  @Autowired private PushPreferenceRepository preferences;
  @Autowired private NotificationAccessRepository access;
  @Autowired private NotificationDeliveryRepository emails;
  @Autowired private NotificationFeed feed;

  @Value("${sairo.batch.enabled}")
  private boolean batchEnabled;

  private static HttpServer provider() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/",
          exchange -> {
            String request =
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean token = exchange.getRequestURI().getPath().equals("/token");
            if (!token) {
              SENT.add(request);
            }
            byte[] answer =
                (token
                        ? "{\"access_token\":\"synthetic\",\"expires_in\":3599}"
                        : "{\"name\":\"m\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
          });
      server.start();
      return server;
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String base() {
    return "http://127.0.0.1:" + PROVIDER.getAddress().getPort();
  }

  @DynamicPropertySource
  static void memberServer(DynamicPropertyRegistry registry) throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    String key =
        "-----BEGIN "
            + "PRIVATE KEY-----\n"
            + Base64.getEncoder()
                .encodeToString(generator.generateKeyPair().getPrivate().getEncoded())
            + "\n-----END "
            + "PRIVATE KEY-----\n";
    account =
        Base64.getEncoder()
            .encodeToString(
                JsonMapper.builder()
                    .build()
                    .writeValueAsBytes(
                        Map.of("client_email", "push@example.test", "private_key", key)));
    String base = base();
    registry.add("sairo.batch.enabled", () -> "false");
    registry.add("sairo.push.enabled", () -> "true");
    registry.add("sairo.push.audience", () -> "ALL");
    registry.add("sairo.push.fcm.project-id", () -> "sairo-push-test");
    registry.add("sairo.push.fcm.service-account", () -> account);
    registry.add("sairo.push.fcm.base-url", () -> base);
    registry.add("sairo.push.fcm.token-url", () -> base + "/token");
    registry.add("sairo.notification.visit-events.enabled", () -> "true");
    registry.add("sairo.notification.import-result.enabled", () -> "true");
  }

  @AfterAll
  static void stopProvider() {
    PROVIDER.stop(0);
  }

  private long notices(String type) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM notification WHERE notification_type = ?", Long.class, type);
  }

  private void device(TestData.Staff staff, String address) {
    jdbcTemplate.update(
        "INSERT INTO mobile_device (user_id, platform, token_hash, token_cipher,"
            + " app_build, token_kind, session_hash) VALUES (?, 'ANDROID', ?, ?, 1,"
            + " 'FID', ?)",
        staff.user().getId(),
        HmacSupport.sha256Hex(address),
        cipher.encrypt(address),
        HmacSupport.sha256Hex("session-" + address));
  }

  private void assigned(TestData.Staff staff) {
    publisher.publish(
        new Notice(
            staff.office().getId(),
            staff.user().getId(),
            "ASSIGNEE_CHANGED",
            "합성 알림",
            "NONE",
            null));
  }

  private ApplicationContextRunner configuredServer(String officeIds) {
    Map<String, Object> environment =
        Map.of(
            "SAIRO_DB_RUNTIME_MODE", "MEMBER",
            "SAIRO_BATCH_ENABLED", "false",
            "SAIRO_PUSH_ENABLED", "true",
            "SAIRO_PUSH_AUDIENCE", "LISTED",
            "SAIRO_PUSH_OFFICE_IDS", officeIds,
            "SAIRO_PUSH_FCM_PROJECT_ID", "sairo-push-test",
            "SAIRO_PUSH_FCM_SERVICE_ACCOUNT", account,
            "SAIRO_PUSH_FCM_BASE_URL", base(),
            "SAIRO_PUSH_FCM_TOKEN_URL", base() + "/token");
    return new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(new SystemEnvironmentPropertySource("server", environment)))
        .withBean("conversionService", ConversionService.class, ApplicationConversionService::new)
        .withBean(Clock.class, () -> clock)
        .withBean(JdbcTemplate.class, () -> jdbcTemplate)
        .withBean(PushDeliveryRepository.class, () -> deliveries)
        .withBean(PushPreferenceRepository.class, () -> preferences)
        .withBean(NotificationAccessRepository.class, () -> access)
        .withBean(NotificationDeliveryRepository.class, () -> emails)
        .withBean(NotificationFeed.class, () -> feed)
        .withBean(TextCipher.class, () -> cipher)
        .withUserConfiguration(
            PushAudience.class,
            FcmPushSender.class,
            PushDeliveryService.class,
            PushDeliveryJob.class,
            MemberNoticeWorker.class);
  }

  @Test
  void 운영에서_켤_환경_값으로_적은_사무소의_알림만_끝까지_나간다() throws Exception {
    SENT.clear();
    TestData.Staff first = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff second = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff outside = newStaff(OfficeMembershipRole.OWNER);
    device(first, "listed-first");
    device(second, "listed-second");
    device(outside, "not-listed");
    DeployedRoles roles = new DeployedRoles(postgres);
    roles.apply();
    try {
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.MEMBER,
          () ->
              configuredServer(first.office().getId() + "," + second.office().getId())
                  .run(
                      context -> {
                        assertThat(context).hasNotFailed();
                        MemberNoticeWorker worker = context.getBean(MemberNoticeWorker.class);
                        worker.start();
                        assertThat(worker.running()).containsExactly("push");
                        await()
                            .atMost(Duration.ofSeconds(60))
                            .until(
                                () ->
                                    jdbcTemplate.queryForObject(
                                            "SELECT count(*) FROM notification_feed_state",
                                            Long.class)
                                        == 1);
                        for (TestData.Staff staff : List.of(first, second, outside)) {
                          assigned(staff);
                        }
                        await()
                            .atMost(Duration.ofSeconds(60))
                            .untilAsserted(() -> assertThat(SENT).hasSize(2));
                        worker.destroy();
                      }));
    } finally {
      roles.remove();
    }
    assertThat(SENT)
        .allSatisfy(body -> assertThat(body).contains("업무 안내", "notificationId"))
        .anySatisfy(body -> assertThat(body).contains("listed-first"))
        .anySatisfy(body -> assertThat(body).contains("listed-second"));
    assertThat(jdbcTemplate.queryForList("SELECT status FROM push_delivery", String.class))
        .containsExactly("ACCEPTED", "ACCEPTED");
  }

  @Test
  void 주기_작업이_꺼진_회원_서버에서_회원_역할로_세_작업이_실제로_돈다() throws Exception {
    SENT.clear();
    assertThat(batchEnabled).isFalse();
    jdbcTemplate.update(
        "INSERT INTO notification_feed_state (name, active_since, last_run_at) SELECT"
            + " name, now() - interval '1 minute', now() FROM unnest(ARRAY['PUSH:ALL',"
            + " 'VISIT', 'IMPORT']) AS name");
    RequestFixture f = requestFixture();
    TestData.Staff agent = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    secondRequest(f, cookieOf(agent), "11:00", "11:30", 10, 16);
    long office = f.owner().office().getId();
    long member = f.owner().membership().getId();
    jdbcTemplate.update(
        "INSERT INTO import_session (office_id, created_by_membership_id, run_mode,"
            + " run_membership_id, run_requested_at, run_batch_ids, run_generation,"
            + " created_at, updated_at) VALUES (?, ?, 'EXECUTE', ?, now(), '{}', 1, now(),"
            + " now())",
        office,
        member,
        member);
    device(f.owner(), "member-notice-device");
    DeployedRoles roles = new DeployedRoles(postgres);
    roles.apply();
    MemberNoticeWorker worker =
        new MemberNoticeWorker("MEMBER", batchEnabled, jobs, clock, jdbcTemplate);
    try {
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.MEMBER,
          () -> {
            worker.start();
            assertThat(worker.running())
                .containsExactlyInAnyOrder("push", "visit-events", "import-result");
            await()
                .atMost(Duration.ofSeconds(90))
                .untilAsserted(
                    () -> {
                      assertThat(notices("VISIT_SCHEDULED")).isEqualTo(1);
                      assertThat(notices("EXPORT_SCHEDULE")).isEqualTo(1);
                      assertThat(SENT).hasSize(2);
                    });
            worker.destroy();
          });
      assertThat(SENT).allSatisfy(body -> assertThat(body).contains("\"fid\"", "notificationId"));
      assertThat(
              jdbcTemplate.queryForList(
                  "SELECT name FROM shedlock WHERE name LIKE 'member-notice-%'", String.class))
          .contains(
              "member-notice-push", "member-notice-visit-events", "member-notice-import-result");
    } finally {
      worker.destroy();
      roles.remove();
    }
  }
}
