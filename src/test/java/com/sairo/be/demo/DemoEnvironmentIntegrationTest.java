package com.sairo.be.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.demo.service.DemoLoginService;
import com.sairo.be.demo.service.DemoSeedService;
import com.sairo.be.demo.storage.DemoObjectStorage;
import com.sairo.be.demo.support.DemoTestTokens;
import com.sairo.be.global.port.KakaoOAuthPort;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.NotificationChannelSender;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.SmsSender;
import com.sairo.be.global.port.stub.StubKakaoOAuth;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.global.port.stub.StubNotificationChannelSender;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.port.stub.StubSmsSender;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@IntegrationTest
@ActiveProfiles("demo")
class DemoEnvironmentIntegrationTest {

  private static final String MEMBER_COOKIE = "__Host-sairo_session";
  private static final String OPERATOR_COOKIE = "__Host-sairo_ops_session";
  private static final String GAON_LICENSE = "DEMO-GAON-0001";
  private static final String NARAE_LICENSE = "DEMO-NARAE-0001";

  private static final String OWNER_TOKEN = DemoTestTokens.random();
  private static final String ASSISTANT_TOKEN = DemoTestTokens.random();
  private static final String PAID_OWNER_TOKEN = DemoTestTokens.random();
  private static final String OPS_TOKEN = DemoTestTokens.random();
  private static final String BILLING_TOKEN = DemoTestTokens.random();

  @DynamicPropertySource
  static void demoProperties(DynamicPropertyRegistry registry) {
    registry.add("sairo.demo.database-marker", () -> "");
    registry.add("sairo.demo.seed-enabled", () -> "true");
    registry.add("sairo.demo.reset", () -> "false");
    registry.add(
        "sairo.demo.login-tokens",
        () ->
            String.join(
                ",",
                "owner=" + OWNER_TOKEN,
                "assistant=" + ASSISTANT_TOKEN,
                "paid-owner=" + PAID_OWNER_TOKEN,
                "ops=" + OPS_TOKEN,
                "billing=" + BILLING_TOKEN));
    for (String key :
        List.of(
            "sairo.billing.key-encryption-secret",
            "sairo.public-link.hmac-secret",
            "sairo.security.ticket-secret",
            "sairo.security.rate-limit-hmac-secret",
            "sairo.security.kakao-key-hmac-secret",
            "sairo.security.unsubscribe-secret",
            "sairo.security.kakao-key-encryption-secret")) {
      String value = DemoTestTokens.random();
      registry.add(key, () -> value);
    }
  }

  @Autowired private MockMvc mockMvc;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private DemoSeedService seedService;
  @Autowired private MailSender mailSender;
  @Autowired private SmsSender smsSender;
  @Autowired private NotificationChannelSender channelSender;
  @Autowired private PaymentGateway paymentGateway;
  @Autowired private KakaoOAuthPort kakaoOAuth;
  @Autowired private ObjectStorage objectStorage;

  private long officeId(String license) {
    return jdbcTemplate.queryForObject(
        "SELECT id FROM office WHERE real_estate_license_number = ?", Long.class, license);
  }

  private long count(String table, long officeId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE office_id = ?", Long.class, officeId);
  }

  private Map<String, Long> snapshot() {
    Map<String, Long> counts = new LinkedHashMap<>();
    for (String license : List.of(GAON_LICENSE, NARAE_LICENSE)) {
      long office = officeId(license);
      for (String table :
          List.of(
              "customer",
              "property",
              "contract",
              "visit_coordination",
              "task",
              "notification",
              "office_membership")) {
        counts.put(license + ":" + table, count(table, office));
      }
    }
    counts.put(
        "photos",
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM property_photo ph JOIN property p ON p.id = ph.property_id",
            Long.class));
    counts.put(
        "users",
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM app_user WHERE kakao_provider_key LIKE 'demo:%'", Long.class));
    counts.put(
        "operators",
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM operator_account WHERE kakao_provider_key LIKE 'demo:%'",
            Long.class));
    return counts;
  }

  private MvcResult login(String path, String persona, String token) throws Exception {
    return mockMvc
        .perform(get(path).param("persona", persona).param("token", token))
        .andExpect(status().isFound())
        .andReturn();
  }

  private Cookie memberLogin(String persona, String token) throws Exception {
    MvcResult result = login(DemoLoginService.MEMBER_LOGIN_PATH, persona, token);
    assertThat(result.getResponse().getRedirectedUrl()).endsWith("/");
    Cookie cookie = result.getResponse().getCookie(MEMBER_COOKIE);
    assertThat(cookie).isNotNull();
    return cookie;
  }

  private Cookie operatorLogin(String persona, String token) throws Exception {
    MvcResult result = login(DemoLoginService.OPERATOR_LOGIN_PATH, persona, token);
    assertThat(result.getResponse().getRedirectedUrl()).endsWith("/ops");
    Cookie cookie = result.getResponse().getCookie(OPERATOR_COOKIE);
    assertThat(cookie).isNotNull();
    return cookie;
  }

  @Test
  void 기동_시_시드한_사무소의_규모와_상태가_시연에_맞다() {
    long gaon = officeId(GAON_LICENSE);
    long narae = officeId(NARAE_LICENSE);

    assertThat(count("customer", gaon)).isBetween(20L, 40L);
    assertThat(count("property", gaon)).isBetween(15L, 30L);
    assertThat(count("contract", gaon)).isBetween(10L, 20L);
    assertThat(count("customer", narae)).isPositive();
    assertThat(count("property", narae)).isPositive();
    assertThat(count("contract", narae)).isPositive();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT DISTINCT status FROM visit_coordination WHERE office_id = ?",
                String.class,
                gaon))
        .containsExactlyInAnyOrder(
            "TIME_COLLECTING",
            "COORDINATABLE",
            "FINAL_CONFIRMATION_REQUIRED",
            "APPLYING",
            "CONFIRMED",
            "RESCHEDULE_REQUIRED",
            "VISIT_COMPLETED",
            "VISIT_INCOMPLETE",
            "CANCELLED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property_photo ph JOIN property p ON p.id = ph.property_id"
                    + " WHERE p.office_id = ?",
                Long.class,
                gaon))
        .isPositive();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id = ? AND created_at < now() - interval"
                    + " '7 days'",
                Long.class,
                gaon))
        .isPositive();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT status FROM subscription WHERE office_id IN (?, ?) ORDER BY office_id",
                String.class,
                gaon,
                narae))
        .containsExactly("TRIAL", "ACTIVE");
  }

  @Test
  void 시연_데이터에는_실제처럼_보이는_연락처나_주소가_없다() {
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer c JOIN office o ON o.id = c.office_id"
                    + " WHERE o.real_estate_license_number LIKE 'DEMO-%'"
                    + " AND (c.phone IS NOT NULL AND c.phone NOT LIKE '010-0000-%')",
                Long.class))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM app_user WHERE kakao_provider_key LIKE 'demo:%'"
                    + " AND (phone NOT LIKE '010-0000-%' OR kakao_reference_email NOT LIKE"
                    + " '%@demo.sairo.invalid')",
                Long.class))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property p JOIN office o ON o.id = p.office_id"
                    + " WHERE o.real_estate_license_number LIKE 'DEMO-%'"
                    + " AND p.address NOT LIKE '가상시 시연구 %'",
                Long.class))
        .isZero();
  }

  @Test
  void 대표로_로그인하면_홈과_주요_목록이_채워져_있다() throws Exception {
    Cookie owner = memberLogin("owner", OWNER_TOKEN);

    mockMvc
        .perform(get("/api/home").cookie(owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisits").isNotEmpty())
        .andExpect(jsonPath("$.openTasks").isNotEmpty())
        .andExpect(jsonPath("$.openFollowupTasks").isNotEmpty())
        .andExpect(jsonPath("$.coordinationStatusCounts").isNotEmpty())
        .andExpect(jsonPath("$.calendarDays").isNotEmpty())
        .andExpect(
            jsonPath("$.activeCoordinationCount").value(org.hamcrest.Matchers.greaterThan(0)))
        .andExpect(
            jsonPath("$.unreadNotificationCount").value(org.hamcrest.Matchers.greaterThan(0)))
        .andExpect(
            jsonPath("$.leaseExpiringWithin90DaysCount")
                .value(org.hamcrest.Matchers.greaterThan(0)));
    for (String path :
        List.of(
            "/api/customers",
            "/api/properties",
            "/api/contracts",
            "/api/tasks",
            "/api/notifications",
            "/api/visit-coordinations",
            "/api/settlements")) {
      mockMvc
          .perform(get(path).cookie(owner))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items").isNotEmpty());
    }
    mockMvc
        .perform(
            get("/api/home/calendar")
                .param("date", LocalDate.now(ZoneId.of("Asia/Seoul")).toString())
                .cookie(owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$").isNotEmpty());
    mockMvc
        .perform(get("/api/subscriptions/current").cookie(owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("TRIAL"));

    String lastMonth = YearMonth.now(ZoneId.of("Asia/Seoul")).minusMonths(1).toString();
    mockMvc
        .perform(get("/api/settlements/" + lastMonth).cookie(owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractSignedCount").value(org.hamcrest.Matchers.greaterThan(0)))
        .andExpect(jsonPath("$.agreedFeeTotal").value(org.hamcrest.Matchers.not(0)));
  }

  @Test
  void 시연_직원과_유료_사무소_대표도_자기_범위의_데이터를_본다() throws Exception {
    Cookie assistant = memberLogin("assistant", ASSISTANT_TOKEN);
    mockMvc
        .perform(get("/api/visit-coordinations").cookie(assistant))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isNotEmpty());
    mockMvc.perform(get("/api/home").cookie(assistant)).andExpect(status().isOk());

    Cookie paidOwner = memberLogin("paid-owner", PAID_OWNER_TOKEN);
    mockMvc
        .perform(get("/api/subscriptions/current").cookie(paidOwner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACTIVE"));
    mockMvc
        .perform(get("/api/customers").cookie(paidOwner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isNotEmpty());
  }

  @Test
  void 운영자로_로그인하면_MFA를_마친_운영_콘솔_세션을_받는다() throws Exception {
    Cookie ops = operatorLogin("ops", OPS_TOKEN);
    mockMvc
        .perform(get("/api/ops/offices").cookie(ops))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isNotEmpty());
    mockMvc
        .perform(get("/api/ops/launch-promotion-policies").cookie(ops))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.revisions.length()").value(org.hamcrest.Matchers.greaterThan(1)));

    Cookie billing = operatorLogin("billing", BILLING_TOKEN);
    mockMvc.perform(get("/api/ops/home").cookie(billing)).andExpect(status().isOk());
  }

  @Test
  void 운영자_persona로_구성원_경로를_부르면_운영자_로그인으로_보낸다() throws Exception {
    MvcResult result = login(DemoLoginService.MEMBER_LOGIN_PATH, "ops", OPS_TOKEN);
    assertThat(result.getResponse().getRedirectedUrl())
        .startsWith(DemoLoginService.OPERATOR_LOGIN_PATH);
    assertThat(result.getResponse().getCookie(MEMBER_COOKIE)).isNull();
  }

  @Test
  void 틀리거나_없는_토큰과_설정되지_않은_persona는_거부하고_세션을_주지_않는다() throws Exception {
    for (String token : new String[] {DemoTestTokens.random(), "", PAID_OWNER_TOKEN}) {
      MvcResult result =
          mockMvc
              .perform(
                  get(DemoLoginService.MEMBER_LOGIN_PATH)
                      .param("persona", "owner")
                      .param("token", token))
              .andExpect(status().isForbidden())
              .andReturn();
      assertThat(result.getResponse().getCookie(MEMBER_COOKIE)).isNull();
    }
    mockMvc
        .perform(get(DemoLoginService.MEMBER_LOGIN_PATH).param("persona", "owner"))
        .andExpect(status().isForbidden());
    mockMvc.perform(get(DemoLoginService.MEMBER_LOGIN_PATH)).andExpect(status().isForbidden());
    mockMvc
        .perform(
            get(DemoLoginService.MEMBER_LOGIN_PATH)
                .param("persona", "agent")
                .param("token", OWNER_TOKEN))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(
            get(DemoLoginService.OPERATOR_LOGIN_PATH)
                .param("persona", "ops")
                .param("token", BILLING_TOKEN))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(
            get(DemoLoginService.OPERATOR_LOGIN_PATH)
                .param("persona", "owner")
                .param("token", OWNER_TOKEN))
        .andExpect(status().isForbidden());
  }

  @Test
  void 다시_실행하면_건너뛰고_리셋하면_시연_사무소만_같은_규모로_다시_만든다() {
    Map<String, Long> seeded = snapshot();
    Long sentinel =
        jdbcTemplate.queryForObject(
            "INSERT INTO app_user (kakao_provider_key, name, created_at)"
                + " VALUES ('sentinel:demo-reset', '리셋 보존 확인', now()) RETURNING id",
            Long.class);
    long termsBefore =
        jdbcTemplate.queryForObject("SELECT count(*) FROM terms_catalog", Long.class);
    long gaonBefore = officeId(GAON_LICENSE);

    assertThat(seedService.run(false)).isEqualTo(DemoSeedService.Outcome.SKIPPED);
    assertThat(snapshot()).isEqualTo(seeded);

    long member =
        jdbcTemplate.queryForObject(
            "SELECT min(id) FROM office_membership WHERE office_id = ?", Long.class, gaonBefore);
    jdbcTemplate.update(
        "INSERT INTO recent_record (membership_id, office_id, target_type, target_id, viewed_at)"
            + " SELECT ?, ?, 'CUSTOMER', max(id), now() FROM customer WHERE office_id = ?",
        member,
        gaonBefore,
        gaonBefore);
    jdbcTemplate.update(
        "INSERT INTO view_preference (office_id, membership_id, view_key, value, updated_at)"
            + " VALUES (?, ?, 'calendar', '{}', now())",
        gaonBefore,
        member);
    jdbcTemplate.update(
        "INSERT INTO office_customer_intake_default (office_id, data_source, processing_basis,"
            + " data_purpose, retention_months, updated_by_membership_id, updated_at) VALUES (?,"
            + " '전화', 'CONSENT', '상담', 12, ?, now())",
        gaonBefore,
        member);
    jdbcTemplate.update(
        "INSERT INTO work_delegation (office_id, from_membership_id, to_membership_id, return_on,"
            + " created_by_membership_id, created_at) SELECT office_id, min(id), max(id),"
            + " current_date + 7, min(id), now() FROM office_membership WHERE office_id = ? GROUP"
            + " BY office_id",
        gaonBefore);
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
            + " changed_at) VALUES (?, 'ASSIGNED_AND_SHARED', ?, now())",
        gaonBefore,
        member);
    jdbcTemplate.update(
        "INSERT INTO office_record_scope_member (membership_id, office_id, staff_scope) VALUES"
            + " (?, ?, 'ALL')",
        member,
        gaonBefore);
    jdbcTemplate.update(
        "INSERT INTO office_record_scope_history (office_id, changed_by_membership_id, changed_at,"
            + " version, before_value, after_value) VALUES (?, ?, now(), 1, '{}', '{}')",
        gaonBefore,
        member);

    assertThat(seedService.run(true)).isEqualTo(DemoSeedService.Outcome.RESET_AND_SEEDED);
    for (String table :
        List.of(
            "recent_record",
            "view_preference",
            "office_customer_intake_default",
            "work_delegation",
            "office_record_scope",
            "office_record_scope_member",
            "office_record_scope_history")) {
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM " + table + " WHERE office_id = ?", Long.class, gaonBefore))
          .as(table)
          .isZero();
    }
    assertThat(snapshot()).isEqualTo(seeded);
    assertThat(officeId(GAON_LICENSE)).isEqualTo(gaonBefore);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM app_user WHERE id = ?", Long.class, sentinel))
        .isOne();
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM terms_catalog", Long.class))
        .isEqualTo(termsBefore);
    jdbcTemplate.update("DELETE FROM app_user WHERE id = ?", sentinel);
  }

  @Test
  void 외부_발송과_결제는_모두_스텁이고_실제_매출_기록이_없다() {
    assertThat(mailSender).isInstanceOf(StubMailSender.class);
    assertThat(smsSender).isInstanceOf(StubSmsSender.class);
    assertThat(channelSender).isInstanceOf(StubNotificationChannelSender.class);
    assertThat(paymentGateway).isInstanceOf(StubPaymentGateway.class);
    assertThat(kakaoOAuth).isInstanceOf(StubKakaoOAuth.class);
    assertThat(objectStorage).isInstanceOf(DemoObjectStorage.class);
    assertThat(((StubPaymentGateway) paymentGateway).charges()).isEmpty();
    assertThat(((StubPaymentGateway) paymentGateway).confirms()).isEmpty();
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM billing_invoice", Long.class))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM billing_charge_attempt", Long.class))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM billing_customer WHERE billing_key_pg_environment IS DISTINCT FROM 'TEST'",
                Long.class))
        .isZero();
  }

  @Test
  void 매물_사진은_메모리_저장소에서_바로_내려받을_수_있다() {
    List<String> keys =
        jdbcTemplate.queryForList("SELECT object_key FROM property_photo", String.class);
    assertThat(keys).isNotEmpty();
    DemoObjectStorage storage = (DemoObjectStorage) objectStorage;
    assertThat(keys).allMatch(storage::contains);
    assertThat(storage.find(keys.get(0)))
        .hasValueSatisfying(bytes -> assertThat(bytes).hasSizeGreaterThan(100));
  }
}
