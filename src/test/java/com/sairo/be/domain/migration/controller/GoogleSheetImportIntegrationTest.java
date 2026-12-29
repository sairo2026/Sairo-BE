package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.FakeGoogle;
import com.sairo.be.support.FakeGoogle.Answer;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
  private static final String TOKEN = "synthetic.token-for_test-0001";
  private static final FakeGoogle GOOGLE = new FakeGoogle();

  @DynamicPropertySource
  static void openGoogleSheets(DynamicPropertyRegistry registry) {
    registry.add("sairo.google-sheets.enabled", () -> true);
    registry.add("sairo.google-sheets.client-id", () -> "client");
    registry.add("sairo.google-sheets.picker-api-key", () -> "picker");
    registry.add("sairo.google-sheets.app-id", () -> "1234");
    registry.add("sairo.google-sheets.api-base-url", GOOGLE::url);
    registry.add("sairo.google-sheets.oauth-base-url", GOOGLE::url);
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
            java.util.List.of(row("안내")),
            "고객",
            java.util.List.of(
                row("고객번호", "성명", "연락처", "이메일", "메모"),
                row("C-1", "가람", "010-1111-2222", "", ""),
                row("C-2", "나래", "010-3333-4444", "", ""))));
  }

  private static String body(String extra) {
    return "{\"fileId\":\""
        + FILE
        + "\",\"accessToken\":\""
        + TOKEN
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
    assertThat(output.getAll()).doesNotContain(TOKEN, FILE, "고객 명단", "가람");
    for (String table :
        jdbcTemplate.queryForList(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'"
                + " AND table_type = 'BASE TABLE'",
            String.class)) {
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT count(*) FROM public." + table + " t WHERE strpos(t::text, ?) > 0",
                  Long.class,
                  TOKEN))
          .as(table)
          .isZero();
    }
  }

  @Test
  void 같은_키로_다시_보내면_구글을_다시_읽지_않고_같은_건을_준다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String key = UUID.randomUUID().toString();
    long first = received(cookie, body(""), key).get("batch").get("batchId").longValue();
    long read = GOOGLE.read();
    GOOGLE.metadata(Answer.error(404, "notFound"));

    JsonNode again = received(cookie, body("").replace(TOKEN, "another.token-for_test-0002"), key);

    assertThat(again.get("batch").get("batchId").longValue()).isEqualTo(first);
    assertThat(GOOGLE.read()).isEqualTo(read);
    assertThat(GOOGLE.revoked()).isEqualTo(2);
    assertThat(count("import_batch")).isEqualTo(1);
    assertFieldError(
        send(cookie, body("").replace(FILE, "synthetic-file-0002"), key),
        "Idempotency-Key",
        "NOT_ALLOWED");
    assertThat(GOOGLE.read()).isEqualTo(read);
  }

  @Test
  void 오류로_끝나면_아무것도_만들지_않고_다시_할_수_있는_장애일_때만_권한을_남긴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    GOOGLE.metadata(Answer.error(404, "notFound"));
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_ACCESS_DENIED);
    assertThat(GOOGLE.revoked()).isEqualTo(1);
    GOOGLE.metadata(Answer.error(401, "authError"));
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_AUTH_EXPIRED);
    assertThat(GOOGLE.revoked()).isEqualTo(2);
    GOOGLE.metadata("고객 명단", FakeGoogle.SHEET, false);
    GOOGLE.export(xlsx(sheets("빈 시트", java.util.List.of())));
    send(cookie, body(""), null).andExpect(status().is4xxClientError());
    assertThat(GOOGLE.revoked()).isEqualTo(3);
    GOOGLE.metadata(Answer.error(503, "backendError"));
    assertError(send(cookie, body(""), null), ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    assertThat(GOOGLE.revoked()).isEqualTo(3);

    assertThat(count("import_batch")).isZero();
    GOOGLE.reset();
    GOOGLE.export(customers());
    GOOGLE.revoke(Answer.json(500, ""));
    assertThat(received(cookie, body(""), null).get("accessRevoked").booleanValue()).isFalse();
    assertThat(count("import_batch")).isEqualTo(1);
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
        send(cookie, body("").replace(TOKEN, "synthetic token with spaces"), null),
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
