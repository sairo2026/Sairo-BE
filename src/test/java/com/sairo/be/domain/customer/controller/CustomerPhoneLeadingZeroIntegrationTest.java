package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@IntegrationTest
class CustomerPhoneLeadingZeroIntegrationTest extends CustomerIntegrationTestBase {

  @ParameterizedTest
  @CsvSource({
    "01012345678,010-1234-5678",
    "010-1234-5678,010-1234-5678",
    "0212345678,0212345678",
    "031-123-4567,031-123-4567"
  })
  void 앞의_0은_저장_조회_검색_수정에서_그대로_남는다(String input, String stored) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createCustomer(cookie, "번호 고객", input, owner.membership().getId());
    assertThat(phone(id)).isEqualTo(stored);
    mockMvc
        .perform(authedGet("/api/customers/" + id, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.phone").value(stored));
    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers/slice", "{\"criteria\":{\"keyword\":\"" + input + "\"}}", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].phone").value(stored));
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/customers/" + id, "{\"name\":\"이름 변경\"}", cookie, customerVersion(id)))
        .andExpect(status().isOk());
    assertThat(phone(id)).isEqualTo(stored);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"1012345678", "10-1234-5678", "10 1234 5678", "(10) 1234-5678", "101234567"})
  void 앞의_0이_빠진_휴대전화는_저장하지_않고_고칠_칸을_알린다(String input) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long me = owner.membership().getId();
    assertFieldError(
        mockMvc.perform(jsonPostAs("/api/customers", customerBody("번호 고객", input, me, ""), cookie)),
        "phone",
        "INVALID_FORMAT");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/customers",
                customerBody("번호 고객", null, me, ",\"secondaryPhone\":\"" + input + "\""),
                cookie)),
        "secondaryPhone",
        "INVALID_FORMAT");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/quick-records/customers",
                "{\"name\":\"빠른 고객\",\"phone\":\""
                    + input
                    + "\",\"dataSource\":\"전화 문의\",\"processingBasis\":\"CONTRACT_PERFORMANCE\","
                    + "\"dataPurpose\":\"매물 상담\",\"retentionUntil\":\"2030-01-01\"}",
                cookie)),
        "phone",
        "INVALID_FORMAT");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer", Long.class)).isZero();

    long id = createCustomer(cookie, "번호 고객", "010-1234-5678", me);
    assertFieldError(
        mockMvc.perform(
            jsonPatchAs(
                "/api/customers/" + id,
                "{\"phone\":\"" + input + "\"}",
                cookie,
                customerVersion(id))),
        "phone",
        "INVALID_FORMAT");
    assertThat(phone(id)).isEqualTo("010-1234-5678");
  }

  @ParameterizedTest
  @ValueSource(strings = {"1012345678", "10 1234 5678", "10-123-4567"})
  void 이미_저장된_0이_빠진_번호는_다른_항목을_고칠_때_막지도_바꾸지도_않는다(String stored) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = createCustomer(cookie, "번호 고객", "010-1234-5678", owner.membership().getId());
    String url = "/api/customers/" + id;
    jdbcTemplate.update(
        "UPDATE customer SET phone = ?, secondary_phone = ? WHERE id = ?", stored, stored, id);
    for (String body :
        List.of(
            "{\"name\":\"이름 변경\"}",
            "{\"memo\":\"메모 변경\",\"phone\":\"" + stored + "\"}",
            "{\"name\":\"다시 변경\",\"phone\":\""
                + stored
                + "\",\"secondaryPhone\":\""
                + stored
                + "\"}")) {
      mockMvc
          .perform(jsonPatchAs(url, body, cookie, customerVersion(id)))
          .andExpect(status().isOk());
      assertThat(phone(id)).isEqualTo(stored);
    }
    mockMvc
        .perform(jsonPatchAs(url, "{\"phone\":\"010-1234-5678\"}", cookie, customerVersion(id)))
        .andExpect(status().isOk());
    assertThat(phone(id)).isEqualTo("010-1234-5678");
  }

  @ParameterizedTest
  @ValueSource(strings = {"1600-1234", "1800-1234", "1600-1234 12", "+82-10-1234-5678"})
  void 대표번호와_국제번호는_0이_빠진_것으로_보지_않는다(String input) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = createCustomer(cookieOf(owner), "번호 고객", input, owner.membership().getId());
    assertThat(phone(id)).isEqualTo(input);
  }

  private String phone(long id) {
    return jdbcTemplate.queryForObject("SELECT phone FROM customer WHERE id = ?", String.class, id);
  }
}
