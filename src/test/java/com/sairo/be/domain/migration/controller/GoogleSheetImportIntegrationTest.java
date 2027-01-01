package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.GoogleDriveClient;
import com.sairo.be.domain.migration.service.GoogleDriveClients;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.FakeGoogle;
import com.sairo.be.support.FakeGoogle.Answer;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
class GoogleSheetImportIntegrationTest extends ImportIntegrationTestBase {

  private static final String URL = "/api/import-batches/google-sheets";
  private static final String FILE = "synthetic-file-0001";
  private static final FakeGoogle GOOGLE = new FakeGoogle();

  private final List<String> tokens = new CopyOnWriteArrayList<>();

  @TestConfiguration
  static class FakeAddress {
    @Bean
    @Primary
    GoogleDriveClient fakeGoogleDriveClient() {
      return GoogleDriveClients.at(GOOGLE.url());
    }
  }

  @DynamicPropertySource
  static void openGoogleSheets(DynamicPropertyRegistry registry) {
    registry.add("sairo.google-sheets.enabled", () -> true);
    registry.add("sairo.google-sheets.client-id", () -> "client");
    registry.add("sairo.google-sheets.picker-api-key", () -> "picker");
    registry.add("sairo.google-sheets.app-id", () -> "1234");
  }

  @BeforeEach
  void resetGoogle() {
    GOOGLE.reset();
    GOOGLE.export(customers());
  }

  @AfterAll
  static void closeGoogle() {
    GOOGLE.close();
  }

  private static byte[] customers() {
    return xlsx(
        sheets(
            "표지",
            List.of(row("안내")),
            "고객",
            List.of(
                row("고객번호", "성명", "연락처", "이메일", "메모"),
                row("C-1", "가람", "010-1111-2222", "", ""),
                row("C-2", "나래", "010-3333-4444", "", ""))));
  }

  private String body(String extra) {
    String token = "synthetic.token-for_test-" + UUID.randomUUID();
    tokens.add(token);
    return "{\"fileId\":\""
        + FILE
        + "\",\"accessToken\":\""
        + token
        + "\",\"targetType\":\"CUSTOMER\""
        + extra
        + "}";
  }

  private ResultActions send(Cookie cookie, String body, String key) throws Exception {
    MockHttpServletRequestBuilder request = jsonPostAs(URL, body, cookie);
    if (key != null) {
      request.header("Idempotency-Key", key);
    }
    return mockMvc.perform(request);
  }

  private JsonNode received(Cookie cookie, String body, String key) throws Exception {
    return AuthFlowSupport.json(send(cookie, body, key).andExpect(status().isOk()).andReturn());
  }

  @Test
  void 고른_시트를_파일과_같은_길로_가져오고_토큰은_철회하고_어디에도_남기지_않는다(CapturedOutput output) throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(jsonPath("$.googleSheets.clientId").value("client"))
        .andExpect(jsonPath("$.googleSheets.pickerApiKey").value("picker"))
        .andExpect(jsonPath("$.googleSheets.appId").value("1234"))
        .andExpect(
            jsonPath("$.googleSheets.scope").value("https://www.googleapis.com/auth/drive.file"));

    JsonNode result = received(cookie, body(""), null);

    assertThat(result.get("accessRevoked").booleanValue()).isTrue();
    assertThat(GOOGLE.revoked()).isEqualTo(1);
    JsonNode batch = result.get("batch");
    long id = batch.get("batchId").longValue();
    assertThat(batch.get("fileName").asString()).isEqualTo("고객 명단.xlsx");
    assertThat(batch.get("sheets")).hasSize(2);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-batches/" + id + "/sheet",
                "{\"sheetName\":\"고객\"}",
                cookie,
                batchVersion(id)))
        .andExpect(status().isOk());
    confirmMapping(cookie, id, CUSTOMER_MAPPING);
    mockMvc
        .perform(authedGet("/api/import-batches/" + id + "/preview", cookie))
        .andExpect(status().isOk());
    executeBatch(cookie, id);

    assertThat(batchStatus(id)).isEqualTo("COMPLETED");
    assertThat(count("customer")).isEqualTo(2);
    assertThat(GOOGLE.calls()).hasSize(3);
    assertThat(output.getAll()).doesNotContain(tokens).doesNotContain(FILE, "고객 명단", "가람");
    assertThat(tokenStored()).isFalse();
  }

  @Test
  void 같은_키로_다시_보내면_구글을_다시_읽지_않고_같은_건을_준다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String key = UUID.randomUUID().toString();
    long first = received(cookie, body(""), key).get("batch").get("batchId").longValue();
    long read = GOOGLE.read();
    GOOGLE.metadata(Answer.error(404, "notFound"));

    JsonNode again = received(cookie, body(""), key);

    assertThat(again.get("batch").get("batchId").longValue()).isEqualTo(first);
    assertThat(again.get("accessRevoked").booleanValue()).isFalse();
    assertThat(GOOGLE.read()).isEqualTo(read);
    assertThat(GOOGLE.revoked()).isEqualTo(1);
    assertThat(count("import_batch")).isEqualTo(1);
    assertFieldError(
        send(cookie, body("").replace(FILE, "synthetic-file-0002"), key),
        "Idempotency-Key",
        "NOT_ALLOWED");
    assertThat(GOOGLE.read()).isEqualTo(read);
  }

  @Test
  void 구글이_한도나_장애로_답해도_기존_접근_권한은_반납한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    GOOGLE.metadata(Answer.error(429, "rateLimitExceeded"));
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    assertThat(GOOGLE.revoked()).isEqualTo(1);
    GOOGLE.metadata(Answer.error(403, "quotaExceeded"));
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    assertThat(GOOGLE.revoked()).isEqualTo(2);
    GOOGLE.metadata(Answer.error(503, "backendError"));
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    assertThat(GOOGLE.revoked()).isEqualTo(3);
    assertThat(count("import_batch")).isZero();
  }

  @Test
  void 오류로_끝나면_아무것도_만들지_않고_권한을_철회한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    GOOGLE.metadata(Answer.error(404, "notFound"));
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_ACCESS_DENIED);
    assertThat(GOOGLE.revoked()).isEqualTo(1);
    GOOGLE.metadata(Answer.error(401, "authError"));
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_AUTH_EXPIRED);
    assertThat(GOOGLE.revoked()).isEqualTo(2);
    GOOGLE.metadata("고객 명단", FakeGoogle.SHEET, false);
    GOOGLE.export(xlsx(sheets("빈 시트", List.of())));
    send(cookie, body(""), null).andExpect(status().is4xxClientError());
    assertThat(GOOGLE.revoked()).isEqualTo(3);
    GOOGLE.metadata(Answer.error(503, "backendError"));
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    assertThat(GOOGLE.revoked()).isEqualTo(4);

    assertThat(count("import_batch")).isZero();
    GOOGLE.reset();
    GOOGLE.export(customers());
    GOOGLE.revoke(Answer.json(500, ""));
    assertThat(received(cookie, body(""), null).get("accessRevoked").booleanValue()).isFalse();
    assertThat(count("import_batch")).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"SUCCESS", "DENIED", "DROPPED"})
  void 키를_보낸_요청이_어떻게_끝나도_토큰은_어디에도_남지_않는다(String outcome, CapturedOutput output) throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String key = UUID.randomUUID().toString();
    AtomicBoolean storedWhileReading = new AtomicBoolean(true);
    GOOGLE.beforeExport(
        () -> {
          storedWhileReading.set(tokenStored());
          if (outcome.equals("DROPPED")) {
            throw new IOException("dropped");
          }
        });
    if (outcome.equals("DENIED")) {
      GOOGLE.export(Answer.error(403, "appNotAuthorizedToFile"));
    }

    ResultActions result = send(cookie, body(""), key);

    switch (outcome) {
      case "SUCCESS" -> result.andExpect(status().isOk());
      case "DENIED" -> assertError(result, ErrorCode.GOOGLE_SHEET_ACCESS_DENIED);
      default -> assertError(result, ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    }
    assertThat(storedWhileReading).isFalse();
    assertThat(tokenStored()).isFalse();
    assertThat(output.getAll()).doesNotContain(tokens).doesNotContain(FILE, "고객 명단", "가람");
    assertThat(result.andReturn().getResponse().getContentAsString()).doesNotContain(tokens);
  }

  private boolean tokenStored() {
    for (String table :
        jdbcTemplate.queryForList(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'"
                + " AND table_type = 'BASE TABLE'",
            String.class)) {
      for (String token : tokens) {
        Long found =
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public." + table + " t WHERE strpos(t::text, ?) > 0",
                Long.class,
                token);
        if (found == null || found > 0) {
          return true;
        }
      }
    }
    for (String redisKey : redisTemplate.keys("*")) {
      Object value =
          switch (redisTemplate.type(redisKey)) {
            case STRING -> redisTemplate.opsForValue().get(redisKey);
            case HASH -> redisTemplate.opsForHash().entries(redisKey);
            case LIST -> redisTemplate.opsForList().range(redisKey, 0, -1);
            case SET -> redisTemplate.opsForSet().members(redisKey);
            case ZSET -> redisTemplate.opsForZSet().range(redisKey, 0, -1);
            case null, default -> null;
          };
      if (tokens.stream()
          .anyMatch(token -> redisKey.contains(token) || String.valueOf(value).contains(token))) {
        return true;
      }
    }
    return false;
  }

  @Test
  void 같은_키가_겹치면_한_번만_읽고_나중에_보낸_쪽은_이미_만든_건을_받는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String key = UUID.randomUUID().toString();
    CountDownLatch reading = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    GOOGLE.beforeExport(
        () -> {
          reading.countDown();
          release.await(20, TimeUnit.SECONDS);
        });
    CompletableFuture<JsonNode> first =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return received(cookie, body(""), key);
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    assertThat(reading.await(20, TimeUnit.SECONDS)).isTrue();

    assertError(send(cookie, body(""), key), ErrorCode.RATE_LIMITED);
    assertThat(GOOGLE.revoked()).isZero();
    release.countDown();
    long batchId = first.get(30, TimeUnit.SECONDS).get("batch").get("batchId").longValue();
    JsonNode again = received(cookie, body(""), key);

    assertThat(again.get("batch").get("batchId").longValue()).isEqualTo(batchId);
    assertThat(GOOGLE.read()).isEqualTo(2);
    assertThat(GOOGLE.revoked()).isEqualTo(1);
    assertThat(count("import_batch")).isEqualTo(1);
  }

  @Test
  void 다른_서버에서_같은_직원의_요청이_도는_중이면_구글을_읽지_않는다() throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(staff);
    String lane = "sairo:google-sheet:lane:" + staff.membership().getId();
    redisTemplate.opsForValue().set(lane, "other-server", Duration.ofMinutes(1));

    assertError(send(cookie, body(""), null), ErrorCode.RATE_LIMITED);
    assertThat(GOOGLE.calls()).isEmpty();
    assertThat(redisTemplate.opsForValue().get(lane)).isEqualTo("other-server");

    redisTemplate.delete(lane);
    AtomicLong remaining = new AtomicLong();
    GOOGLE.beforeExport(
        () -> {
          remaining.set(redisTemplate.getExpire(lane));
          redisTemplate.opsForValue().set(lane, "later-owner", Duration.ofMinutes(1));
        });
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_UNAVAILABLE);

    assertThat(count("import_batch")).isZero();
    assertThat(GOOGLE.revoked()).isZero();
    assertThat(remaining.get()).isBetween(1L, 30L);
    assertThat(redisTemplate.opsForValue().get(lane)).isEqualTo("later-owner");
    redisTemplate.delete(lane);
    GOOGLE.beforeExport(() -> {});
    received(cookie, body(""), null);
    assertThat(redisTemplate.hasKey(lane)).isFalse();
  }

  @Test
  void 구글이_요청을_거절하거나_설정이_잘못되면_다시_시도하게_하지_않고_토큰을_철회한다(CapturedOutput output) throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    int revoked = 0;
    for (Answer answer :
        new Answer[] {
          Answer.error(400, "badRequest"),
          Answer.error(403, "accessNotConfigured"),
          Answer.json(200, "<html>")
        }) {
      GOOGLE.metadata(answer);
      send(cookie, body(""), null)
          .andExpect(status().isUnprocessableContent())
          .andExpect(jsonPath("$.code").value("GOOGLE_SHEET_FAILED"))
          .andExpect(jsonPath("$.retryable").value(false));
      assertThat(GOOGLE.revoked()).isEqualTo(++revoked);
    }

    assertThat(output.getAll().lines().filter(line -> line.contains("구글 시트 요청이 거절됐습니다")))
        .hasSize(3)
        .allSatisfy(
            line -> assertThat(line).contains("ERROR").doesNotContain(tokens).doesNotContain(FILE));
    assertThat(output.getAll()).contains("accessNotConfigured").doesNotContain("private detail");
  }

  @Test
  void 빈_내용은_빈_파일을_올린_것과_같은_오류로_끝낸다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    GOOGLE.export(new byte[0]);

    assertFieldError(send(cookie, body(""), null), "file", "REQUIRED");

    assertThat(GOOGLE.revoked()).isEqualTo(1);
    assertThat(count("import_batch")).isZero();
  }

  @Test
  void 읽기만_되는_사무소의_목록에는_버튼_설정을_내보내지_않는다() throws Exception {
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(staff);
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO', 'SUSPENDED')",
        staff.office().getId());

    for (String url : new String[] {"/api/import-batches", "/api/import-batches?page=0&size=25"}) {
      mockMvc
          .perform(authedGet(url, cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.googleSheets").doesNotHaveJsonPath());
    }
    assertError(send(cookie, body(""), null), ErrorCode.OFFICE_WRITE_RESTRICTED);
    assertThat(GOOGLE.calls()).isEmpty();
  }

  @Test
  void 주소나_형식이_틀린_값은_구글에_보내지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (String file :
        new String[] {
          "https://example.com/a", "../../../etc/passwd", "abc?alt=media&x=1", "a%2F..%2Fabout12"
        }) {
      assertFieldError(
          send(cookie, body("").replace(FILE, file), null), "fileId", "INVALID_FORMAT");
    }
    assertFieldError(
        send(cookie, body("").replace("synthetic.token", "synthetic token"), null),
        "accessToken",
        "INVALID_FORMAT");
    assertFieldError(send(cookie, "{\"targetType\":\"CUSTOMER\"}", null), "fileId", "REQUIRED");
    assertFieldError(send(cookie, body(""), "not-a-uuid"), "Idempotency-Key", "INVALID_FORMAT");

    assertThat(GOOGLE.calls()).isEmpty();
  }

  @Test
  void 권한이_없으면_구글을_부르지_않고_읽는_도중_회수되면_저장하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie ownerCookie = cookieOf(owner);
    Cookie cookie = cookieOf(agent);
    String permission = "/api/import-permissions/" + agent.membership().getId();
    GOOGLE.beforeExport(
        () ->
            mockMvc
                .perform(jsonPutAs(permission, "{\"allowed\":false}", ownerCookie, null))
                .andExpect(status().isOk()));

    assertError(send(cookie, body(""), null), ErrorCode.FORBIDDEN);

    assertThat(count("import_batch")).isZero();
    assertThat(GOOGLE.revoked()).isEqualTo(1);
    long calls = GOOGLE.calls().size();
    assertError(send(cookie, body(""), null), ErrorCode.FORBIDDEN);
    assertThat(GOOGLE.calls()).hasSize((int) calls);
  }

  @Test
  void 같은_직원의_요청이_도는_동안_또_보내면_기다리게_한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    CountDownLatch reading = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    GOOGLE.beforeExport(
        () -> {
          reading.countDown();
          release.await(20, TimeUnit.SECONDS);
        });
    CompletableFuture<MockHttpServletResponse> first =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return send(cookie, body(""), null).andReturn().getResponse();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    assertThat(reading.await(20, TimeUnit.SECONDS)).isTrue();

    assertError(send(cookie, body(""), null), ErrorCode.RATE_LIMITED);

    release.countDown();
    assertThat(first.get(30, TimeUnit.SECONDS).getStatus()).isEqualTo(200);
    assertThat(count("import_batch")).isEqualTo(1);
    GOOGLE.beforeExport(() -> {});
    received(cookie, body(""), null);
  }

  @Test
  void 묶음에_넣을_수_있고_남의_묶음에는_넣지_못한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long session =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs("/api/import-sessions", "{}", cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("sessionId")
            .longValue();
    String withSession = body(",\"sessionId\":" + session);

    assertError(send(other, withSession, null), ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(GOOGLE.calls()).isEmpty();
    received(cookie, withSession, null);

    mockMvc
        .perform(authedGet("/api/import-sessions/" + session, cookie))
        .andExpect(jsonPath("$.files.length()").value(1));
  }
}
