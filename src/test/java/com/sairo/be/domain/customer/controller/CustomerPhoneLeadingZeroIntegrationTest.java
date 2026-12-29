package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

  @Test
  void 앞의_0이_빠진_휴대전화는_고치라고_알리고_이미_저장된_값은_막지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/customers",
                customerBody("번호 고객", "101234567", owner.membership().getId(), ""),
                cookie)),
        "phone",
        "INVALID_FORMAT");
    long id = createCustomer(cookie, "번호 고객", "010-1234-5678", owner.membership().getId());
    String url = "/api/customers/" + id;
    assertFieldError(
        mockMvc.perform(
            jsonPatchAs(url, "{\"phone\":\"10-123-4567\"}", cookie, customerVersion(id))),
        "phone",
        "INVALID_FORMAT");
    assertThat(phone(id)).isEqualTo("010-1234-5678");
    jdbcTemplate.update("UPDATE customer SET phone = '10-123-4567' WHERE id = ?", id);
    mockMvc
        .perform(
            jsonPatchAs(
                url, "{\"name\":\"이름 변경\",\"phone\":\"10-123-4567\"}", cookie, customerVersion(id)))
        .andExpect(status().isOk());
    assertThat(phone(id)).isEqualTo("10-123-4567");
  }

  private String phone(long id) {
    return jdbcTemplate.queryForObject("SELECT phone FROM customer WHERE id = ?", String.class, id);
  }
}
