package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;

@IntegrationTest
@TestPropertySource(properties = "sairo.mobile.device-registration-enabled=true")
class AccountDeviceIntegrationTest extends PropertyIntegrationTestBase {

  private static final String DEVICES = "/api/me/devices";
  private static final String EMAIL = "push-device@example.com";

  private static String body(String token) {
    return "{\"platform\":\"ANDROID\",\"tokenKind\":\"FID\",\"token\":\""
        + token
        + "\",\"appBuild\":7}";
  }

  private static String tokenOf(String seed) {
    return ("fid-" + seed + "-").repeat(5);
  }

  private long register(Cookie cookie, String token) throws Exception {
    MvcResult result = mockMvc.perform(jsonPostAs(DEVICES, body(token), cookie)).andReturn();
    assertThat(result.getResponse().getStatus()).isIn(200, 201);
    assertThat(result.getResponse().getContentAsString()).doesNotContain(token);
    return AuthFlowSupport.json(result).get("id").longValue();
  }

  private List<String> sessionsOfDevices() {
    return jdbcTemplate.queryForList(
        "SELECT session_hash FROM mobile_device ORDER BY id", String.class);
  }

  private Cookie loginFrom(Cookie previous, String email) throws Exception {
    MvcResult result =
        mockMvc
            .perform(
                jsonPost(
                    "/api/auth/login",
                    "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}",
                    previous))
            .andExpect(status().isOk())
            .andReturn();
    return AuthFlowSupport.sessionCookie(result);
  }

  @Test
  void 사무소가_없어도_로그인한_계정으로_등록하고_목록과_해제를_쓴다() throws Exception {
    saveEmailUser(EMAIL, null);
    Cookie cookie = login(EMAIL, PASSWORD);
    String token = tokenOf("plain");
    long id = register(cookie, token);

    assertThat(register(cookie, token)).isEqualTo(id);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT office_id, token_kind, session_hash FROM mobile_device"))
        .containsEntry("office_id", null)
        .containsEntry("token_kind", "FID")
        .containsEntry("session_hash", HmacSupport.sha256Hex(sessionIdOf(cookie)));
    mockMvc
        .perform(authedGet(DEVICES, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1));
    mockMvc.perform(deleteAs(DEVICES + "/" + id, cookie)).andExpect(status().isNoContent());
    register(cookie, token);
    mockMvc
        .perform(jsonPostAs(DEVICES + "/unregister", "{\"token\":\"" + token + "\"}", cookie))
        .andExpect(status().isNoContent());
    assertThat(sessionsOfDevices()).isEmpty();
    assertError(mockMvc.perform(jsonPostAs(DEVICES, body(token), null)), ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void 로그아웃하면_그_로그인의_기기만_지운다() throws Exception {
    saveEmailUser(EMAIL, null);
    Cookie phone = login(EMAIL, PASSWORD);
    Cookie tablet = login(EMAIL, PASSWORD);
    register(phone, tokenOf("phone"));
    register(tablet, tokenOf("tablet"));

    mockMvc.perform(jsonPost("/api/auth/logout", "{}", phone)).andExpect(status().isNoContent());

    assertThat(sessionsOfDevices()).containsExactly(HmacSupport.sha256Hex(sessionIdOf(tablet)));
  }

  @Test
  void 같은_휴대폰에서_다시_로그인하면_기기가_새_로그인으로_옮겨진다() throws Exception {
    saveEmailUser(EMAIL, null);
    Cookie first = login(EMAIL, PASSWORD);
    register(first, tokenOf("same"));

    Cookie second = loginFrom(first, EMAIL);

    assertThat(sessionIdOf(second)).isNotEqualTo(sessionIdOf(first));
    assertThat(sessionsOfDevices()).containsExactly(HmacSupport.sha256Hex(sessionIdOf(second)));
  }

  @Test
  void 세션이_만료된_휴대폰에서_다른_사람이_로그인하면_앞_사람의_기기를_지운다() throws Exception {
    saveEmailUser(EMAIL, null);
    saveEmailUser("push-other@example.com", null);
    Cookie first = login(EMAIL, PASSWORD);
    register(first, tokenOf("shared"));
    sessionRepository.deleteById(sessionIdOf(first));

    loginFrom(first, "push-other@example.com");

    assertThat(sessionsOfDevices()).isEmpty();
  }

  @Test
  void 다른_계정이_같은_기기를_등록하면_한_행만_남고_앞_사람에게는_보이지_않는다() throws Exception {
    TestData.Staff first = newStaff(OfficeMembershipRole.AGENT);
    TestData.Staff second = newStaff(OfficeMembershipRole.AGENT);
    String token = tokenOf("moved");
    register(cookieOf(first), token);
    jdbcTemplate.update("UPDATE mobile_device SET created_at = now() - interval '2 days'");
    register(cookieOf(second), token);

    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT user_id, office_id, created_at > now() - interval '1 day' AS fresh FROM"
                    + " mobile_device"))
        .containsEntry("user_id", second.user().getId())
        .containsEntry("office_id", second.office().getId())
        .containsEntry("fresh", true);
    mockMvc
        .perform(authedGet(DEVICES, cookieOf(first)))
        .andExpect(jsonPath("$.items.length()").value(0));
  }

  @Test
  void 잘못된_식별자나_종류는_400이고_저장하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.AGENT));
    for (String invalid :
        List.of(
            body("short"),
            body(tokenOf("bad") + " x"),
            body(tokenOf("kind")).replace("FID", "APNS"),
            body(tokenOf("os")).replace("ANDROID", "WINDOWS"))) {
      assertError(mockMvc.perform(jsonPostAs(DEVICES, invalid, cookie)), ErrorCode.INVALID_REQUEST);
    }
    assertThat(sessionsOfDevices()).isEmpty();
  }
}
