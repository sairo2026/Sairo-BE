package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SessionTerminator;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.mobile.device-registration-enabled=true")
class MobileDeviceIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private SessionTerminator sessionTerminator;

  private static String tokenOf(String seed) {
    return ("push-" + seed + "-").repeat(6);
  }

  private static String body(String platform, String token, Object build) {
    return "{\"platform\":\""
        + platform
        + "\",\"token\":\""
        + token
        + "\",\"appBuild\":"
        + build
        + "}";
  }

  private MvcResult register(Cookie cookie, String body) throws Exception {
    return mockMvc.perform(jsonPostAs("/api/devices", body, cookie)).andReturn();
  }

  private long registerOk(Cookie cookie, String token) throws Exception {
    MvcResult result = register(cookie, body("ANDROID", token, 7));
    assertThat(result.getResponse().getStatus()).isIn(200, 201);
    return AuthFlowSupport.json(result).get("id").longValue();
  }

  private long deviceCount() {
    Long count = jdbcTemplate.queryForObject("SELECT count(*) FROM mobile_device", Long.class);
    return count == null ? -1 : count;
  }

  private Cookie newStaffCookie() {
    return cookieOf(newStaff(OfficeMembershipRole.AGENT));
  }

  @Test
  void 로그인이_없으면_401이고_소속이_없으면_403이다() throws Exception {
    Cookie plain = kakaoSessionFor(saveEmailUser("device-plain@example.com", "010-3434-5656"));
    String token = tokenOf("a");
    for (Cookie cookie : new Cookie[] {null, plain}) {
      ErrorCode expected = cookie == null ? ErrorCode.UNAUTHENTICATED : ErrorCode.FORBIDDEN;
      assertError(
          mockMvc.perform(jsonPostAs("/api/devices", body("IOS", token, 1), cookie)), expected);
      assertError(mockMvc.perform(authedGet("/api/devices", cookie)), expected);
      assertError(mockMvc.perform(deleteAs("/api/devices/1", cookie)), expected);
      assertError(
          mockMvc.perform(
              jsonPostAs("/api/devices/unregister", "{\"token\":\"" + token + "\"}", cookie)),
          expected);
    }
    assertThat(deviceCount()).isZero();
  }

  @Test
  void 직원은_기기를_등록하고_응답과_저장소에_토큰_원문이_남지_않는다() throws Exception {
    TestData.Staff staff = newStaff(OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(staff);
    String token = tokenOf("raw");

    MvcResult result =
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/devices",
                    "{\"platform\":\"IOS\",\"token\":\""
                        + token
                        + "\",\"appBuild\":42,\"appVersion\":\"1.4.2\","
                        + "\"deviceLabel\":\"내 휴대폰\"}",
                    cookie))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.platform").value("IOS"))
            .andExpect(jsonPath("$.appBuild").value(42))
            .andExpect(jsonPath("$.appVersion").value("1.4.2"))
            .andExpect(jsonPath("$.deviceLabel").value("내 휴대폰"))
            .andExpect(jsonPath("$.createdAt").exists())
            .andExpect(jsonPath("$.lastRegisteredAt").exists())
            .andReturn();

    assertThat(result.getResponse().getContentAsString()).doesNotContain(token);
    Map<String, Object> row = jdbcTemplate.queryForMap("SELECT * FROM mobile_device");
    assertThat(row.get("user_id")).isEqualTo(staff.user().getId());
    assertThat(row.get("office_id")).isEqualTo(staff.office().getId());
    assertThat(row.get("token_hash")).isEqualTo(HmacSupport.sha256Hex(token));
    assertThat(row.values().stream().map(value -> String.valueOf(value)))
        .noneMatch(value -> value.contains(token));
    assertThat(row.get("token_cipher").toString()).isNotBlank();

    String listed =
        mockMvc
            .perform(authedGet("/api/devices", cookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(1))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(listed).doesNotContain(token);
  }

  @Test
  void 같은_토큰을_다시_등록하면_같은_ID로_갱신되고_중복이_생기지_않는다() throws Exception {
    Cookie cookie = newStaffCookie();
    String token = tokenOf("idem");
    long first = registerOk(cookie, token);

    MvcResult again =
        mockMvc
            .perform(jsonPostAs("/api/devices", body("ANDROID", token, 99), cookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.id").value(first))
            .andExpect(jsonPath("$.appBuild").value(99))
            .andReturn();

    assertThat(AuthFlowSupport.json(again).get("id").longValue()).isEqualTo(first);
    assertThat(deviceCount()).isEqualTo(1);
    assertThat(jdbcTemplate.queryForObject("SELECT app_build FROM mobile_device", Integer.class))
        .isEqualTo(99);
  }

  @Test
  void 같은_토큰을_다른_계정이_등록하면_이전_계정에서_옮겨진다() throws Exception {
    TestData.Staff first = newStaff(OfficeMembershipRole.AGENT);
    TestData.Staff second = newStaff(OfficeMembershipRole.AGENT);
    String token = tokenOf("shared");
    long id = registerOk(cookieOf(first), token);

    registerOk(cookieOf(second), token);

    assertThat(deviceCount()).isEqualTo(1);
    Map<String, Object> row =
        jdbcTemplate.queryForMap("SELECT user_id, office_id FROM mobile_device");
    assertThat(row.get("user_id")).isEqualTo(second.user().getId());
    assertThat(row.get("office_id")).isEqualTo(second.office().getId());
    mockMvc
        .perform(authedGet("/api/devices", cookieOf(first)))
        .andExpect(jsonPath("$.items.length()").value(0));
    assertError(
        mockMvc.perform(deleteAs("/api/devices/" + id, cookieOf(first))),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 계정당_상한을_넘으면_422이고_이미_등록한_토큰은_상한에서도_갱신된다() throws Exception {
    Cookie cookie = newStaffCookie();
    long firstId = 0;
    for (int i = 0; i < 10; i++) {
      long id = registerOk(cookie, tokenOf("cap" + i));
      if (i == 0) {
        firstId = id;
      }
    }

    assertError(
        mockMvc.perform(jsonPostAs("/api/devices", body("IOS", tokenOf("cap-over"), 1), cookie)),
        ErrorCode.DEVICE_LIMIT_EXCEEDED);
    assertThat(deviceCount()).isEqualTo(10);

    mockMvc
        .perform(jsonPostAs("/api/devices", body("ANDROID", tokenOf("cap0"), 8), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(firstId));

    mockMvc.perform(deleteAs("/api/devices/" + firstId, cookie)).andExpect(status().isNoContent());
    mockMvc
        .perform(jsonPostAs("/api/devices", body("IOS", tokenOf("cap-over"), 1), cookie))
        .andExpect(status().isCreated());
    assertThat(deviceCount()).isEqualTo(10);
  }

  @Test
  void 상한은_계정마다_따로_센다() throws Exception {
    Cookie full = newStaffCookie();
    for (int i = 0; i < 10; i++) {
      registerOk(full, tokenOf("own" + i));
    }
    Cookie other = newStaffCookie();

    mockMvc
        .perform(jsonPostAs("/api/devices", body("IOS", tokenOf("other"), 1), other))
        .andExpect(status().isCreated());
  }

  @Test
  void 다른_사람의_기기는_조회도_삭제도_되지_않는다() throws Exception {
    Cookie owner = newStaffCookie();
    Cookie intruder = newStaffCookie();
    String token = tokenOf("hidden");
    long id = registerOk(owner, token);

    mockMvc
        .perform(authedGet("/api/devices", intruder))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));
    assertError(
        mockMvc.perform(deleteAs("/api/devices/" + id, intruder)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(deleteAs("/api/devices/999999", intruder)), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(jsonPostAs("/api/devices/unregister", "{\"token\":\"" + token + "\"}", intruder))
        .andExpect(status().isNoContent());

    assertThat(deviceCount()).isEqualTo(1);
    mockMvc
        .perform(authedGet("/api/devices", owner))
        .andExpect(jsonPath("$.items[0].id").value(id));
  }

  @Test
  void 해제는_삭제하고_ID_삭제는_재시도하면_404_토큰_해제는_재시도해도_204다() throws Exception {
    Cookie cookie = newStaffCookie();
    long id = registerOk(cookie, tokenOf("bye1"));
    String second = tokenOf("bye2");
    registerOk(cookie, second);

    mockMvc.perform(deleteAs("/api/devices/" + id, cookie)).andExpect(status().isNoContent());
    assertError(
        mockMvc.perform(deleteAs("/api/devices/" + id, cookie)), ErrorCode.RESOURCE_NOT_FOUND);

    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(jsonPostAs("/api/devices/unregister", "{\"token\":\"" + second + "\"}", cookie))
          .andExpect(status().isNoContent());
    }
    assertThat(deviceCount()).isZero();
  }

  @Test
  void 잘못된_입력은_400이고_저장하지_않는다() throws Exception {
    Cookie cookie = newStaffCookie();
    String token = tokenOf("valid");
    List<String> bodies =
        List.of(
            body("WINDOWS", token, 1),
            body("IOS", "short", 1),
            body("IOS", token.substring(0, 40) + " " + token.substring(41), 1),
            body("IOS", token, -1),
            body("IOS", token, "\"abc\""),
            "{\"platform\":\"IOS\",\"token\":\"" + token + "\"}",
            "{\"token\":\"" + token + "\",\"appBuild\":1}",
            "{\"platform\":\"IOS\",\"appBuild\":1}",
            "{\"platform\":\"IOS\",\"token\":\""
                + token
                + "\",\"appBuild\":1,"
                + "\"appVersion\":\"1.0 beta!\"}",
            "{\"platform\":\"IOS\",\"token\":\""
                + token
                + "\",\"appBuild\":1,"
                + "\"deviceLabel\":\"<b>휴대폰</b>\"}");
    for (String invalid : bodies) {
      assertError(
          mockMvc.perform(jsonPostAs("/api/devices", invalid, cookie)), ErrorCode.INVALID_REQUEST);
    }
    assertFieldError(
        mockMvc.perform(jsonPostAs("/api/devices", body("IOS", "short", 1), cookie)),
        "token",
        "TOO_SHORT");
    assertThat(deviceCount()).isZero();
  }

  @Test
  void 오류_응답에_토큰_원문이_담기지_않는다() throws Exception {
    Cookie cookie = newStaffCookie();
    String token = tokenOf("leak") + "!";

    MvcResult result = register(cookie, body("IOS", token, 1));

    assertThat(result.getResponse().getStatus()).isEqualTo(400);
    assertThat(result.getResponse().getContentAsString()).doesNotContain(token);
  }

  @Test
  void CSRF_헤더가_없으면_등록과_해제_모두_403이다() throws Exception {
    Cookie cookie = newStaffCookie();
    String token = tokenOf("csrf");
    long id = registerOk(cookie, token);

    assertError(
        mockMvc.perform(
            post("/api/devices")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("IOS", tokenOf("csrf2"), 1))),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(
            post("/api/devices/unregister")
                .cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"token\":\"" + token + "\"}")),
        ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(delete("/api/devices/" + id).cookie(cookie)), ErrorCode.FORBIDDEN);
    assertThat(deviceCount()).isEqualTo(1);
  }

  @Test
  void 쓰기_요청이_한도를_넘으면_429다() throws Exception {
    Cookie cookie = newStaffCookie();
    String payload = "{\"token\":\"" + tokenOf("rate") + "\"}";
    for (int i = 0; i < 30; i++) {
      mockMvc
          .perform(jsonPostAs("/api/devices/unregister", payload, cookie))
          .andExpect(status().isNoContent());
    }

    assertError(
        mockMvc.perform(jsonPostAs("/api/devices/unregister", payload, cookie)),
        ErrorCode.RATE_LIMITED);
    assertError(
        mockMvc.perform(jsonPostAs("/api/devices", body("IOS", tokenOf("rate2"), 1), cookie)),
        ErrorCode.RATE_LIMITED);
  }

  @Test
  void 세션이_한꺼번에_끝나면_그_계정의_기기만_지워진다() throws Exception {
    TestData.Staff leaving = newStaff(OfficeMembershipRole.AGENT);
    TestData.Staff staying = newStaff(OfficeMembershipRole.AGENT);
    registerOk(cookieOf(leaving), tokenOf("gone1"));
    registerOk(cookieOf(leaving), tokenOf("gone2"));
    registerOk(cookieOf(staying), tokenOf("kept"));

    sessionTerminator.terminateAll(leaving.user().getId());

    assertThat(deviceCount()).isEqualTo(1);
    assertThat(jdbcTemplate.queryForObject("SELECT user_id FROM mobile_device", Long.class))
        .isEqualTo(staying.user().getId());
  }

  @Test
  void 이미_끝난_세션의_쿠키로는_기기를_등록하지_않는다() throws Exception {
    TestData.Staff staff = newStaff(OfficeMembershipRole.AGENT);
    Cookie stale = cookieOf(staff);

    sessionTerminator.terminateAll(staff.user().getId());
    MvcResult result = register(stale, body("ANDROID", tokenOf("stale"), 7));

    assertThat(result.getResponse().getStatus()).isEqualTo(401);
    assertThat(deviceCount()).isZero();
  }

  @Test
  void 대표가_직원을_접근정지하면_직원의_기기_등록이_지워진다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff colleague = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    registerOk(cookieOf(agent), tokenOf("agent"));
    registerOk(cookieOf(colleague), tokenOf("colleague"));

    mockMvc
        .perform(
            jsonPostAs(
                "/api/memberships/" + agent.membership().getId() + "/suspend",
                "{\"reason\":\"점검\"}",
                cookieOf(owner)))
        .andExpect(status().isOk());

    assertThat(jdbcTemplate.queryForList("SELECT user_id FROM mobile_device", Long.class))
        .containsExactly(colleague.user().getId());
  }

  @Test
  void 스스로_사무소를_나가면_그_사무소로_등록한_본인_기기만_지워진다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff leaving = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff colleague = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff elsewhere = newStaff(OfficeMembershipRole.OWNER);
    registerOk(cookieOf(leaving), tokenOf("leave1"));
    registerOk(cookieOf(leaving), tokenOf("leave2"));
    registerOk(cookieOf(colleague), tokenOf("stay"));
    jdbcTemplate.update(
        "INSERT INTO mobile_device (user_id, office_id, platform, token_hash, token_cipher,"
            + " app_build) VALUES (?, ?, 'IOS', ?, 'cipher', 1)",
        leaving.user().getId(),
        elsewhere.office().getId(),
        HmacSupport.sha256Hex(tokenOf("other-office")));

    mockMvc
        .perform(jsonPostAs("/api/memberships/me/leave", "{}", cookieOf(leaving)))
        .andExpect(status().isNoContent());

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM mobile_device WHERE user_id = ? AND office_id = ?",
                Long.class,
                leaving.user().getId(),
                owner.office().getId()))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM mobile_device WHERE user_id = ?",
                Long.class,
                leaving.user().getId()))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM mobile_device WHERE user_id = ?",
                Long.class,
                colleague.user().getId()))
        .isEqualTo(1);
  }

  @Test
  void 토큰_해시_열은_소문자_16진수_64자이고_목록에_토큰_필드가_없다() throws Exception {
    Cookie cookie = newStaffCookie();
    registerOk(cookie, tokenOf("hex"));

    String hash = jdbcTemplate.queryForObject("SELECT token_hash FROM mobile_device", String.class);

    assertThat(hash).matches("[0-9a-f]{64}");
    JsonNode listed =
        AuthFlowSupport.json(mockMvc.perform(authedGet("/api/devices", cookie)).andReturn());
    assertThat(listed.get("items").get(0).has("token")).isFalse();
    assertThat(listed.get("items").get(0).has("tokenHash")).isFalse();
  }
}
