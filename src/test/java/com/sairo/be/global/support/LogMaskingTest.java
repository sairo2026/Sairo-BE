package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LogMaskingTest {

  @Test
  void 요청_본문의_링크_토큰을_가린다() {
    assertThat(
            LogMasking.maskSensitive(
                "{\"token\":\"new-secret\",\"payload\":{\"previousToken\":\"old\\\"secret\"}}"))
        .isEqualTo("{\"token\":\"***\",\"payload\":{\"previousToken\":\"***\"}}");
    assertThat(LogMasking.maskSensitive("truncated {\"linkToken\":\"long-secret"))
        .isEqualTo("truncated {\"linkToken\":\"***");
    assertThat(
            LogMasking.maskSensitive("{\"mergeTicket\":\"long-secret\"} mergeTicket=long-secret"))
        .isEqualTo("{\"mergeTicket\":\"***\"} mergeTicket=***");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      quoteCharacter = '`',
      value = {
        "GET /a Authorization: Bearer syn-secret.a/b+c== 200|GET /a Authorization: Bearer *** 200",
        "authorization=[bearer syn-secret], Accept=x|authorization=[bearer ***], Accept=x",
        "{Authorization=Bearer syn-secret}|{Authorization=Bearer ***}",
        "{\"Authorization\":\"Bearer syn-secret\"}|{\"Authorization\":\"Bearer ***\"}",
        "header Bearer syn-secret-0123456789abcdef end|header Bearer *** end",
        "{\"accessToken\":\"syn-secret\",\"a\":1}|{\"accessToken\":\"***\",\"a\":1}",
        "{\"refreshToken\" : \"syn\\\"secret\"}|{\"refreshToken\" : \"***\"}",
        "{\"idToken\":\"syn-secret|{\"idToken\":\"***",
        "{\"access_token\":\"syn-secret\"}|{\"access_token\":\"***\"}",
        "Bearer 인증을 씁니다|Bearer 인증을 씁니다"
      })
  void 인증_머리말과_JSON의_토큰을_가린다(String raw, String expected) {
    assertThat(LogMasking.maskSensitive(raw)).isEqualTo(expected);
  }

  @Test
  void 이메일은_첫_글자와_도메인만_남긴다() {
    assertThat(LogMasking.email("agent@example.com")).isEqualTo("a***@example.com");
    assertThat(LogMasking.email("not-mail")).isEqualTo("***");
    assertThat(LogMasking.email(null)).isEqualTo("***");
  }

  @Test
  void 전화번호는_끝_네_자리만_남긴다() {
    assertThat(LogMasking.phone("010-1234-5678")).isEqualTo("***5678");
    assertThat(LogMasking.phone("01012345678")).isEqualTo("***5678");
    assertThat(LogMasking.phone("12")).isEqualTo("***");
  }

  @Test
  void 토큰은_앞_네_글자만_남긴다() {
    assertThat(LogMasking.token("abcd1234efgh5678")).isEqualTo("abcd***");
    assertThat(LogMasking.token("short")).isEqualTo("***");
    assertThat(LogMasking.token(null)).isEqualTo("***");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "로그인 실패 agent@example.com 계정|로그인 실패 a***@example.com 계정",
        "발송 대상 010-1234-5678 입니다|발송 대상 ***5678 입니다",
        "발송 대상 01012345678 입니다|발송 대상 ***5678 입니다",
        "GET /api/auth?token=abc123def&x=1|GET /api/auth?token=***&x=1",
        "verifiedPhoneTicket=aaa.bbb~ccc 요청|verifiedPhoneTicket=*** 요청",
        "GET /api/public/customer-visit-links/abc.def-123?x=1|GET"
            + " /api/public/customer-visit-links/***?x=1",
        "PUT /api/public/approver-property-links/abc.def-123/conditions|PUT"
            + " /api/public/approver-property-links/***/conditions",
        "password=hunter2|password=***",
        "code=123456 확인|code=*** 확인",
        "promotionCode=SAIRO_OPEN_2026_VIP|promotionCode=***",
        "code=SAIRO_OPEN_2026_VIP|code=***",
        "Campaign[id=1, code=SAIRO_OPEN_2026_VIP, name=x]|Campaign[id=1, code=*** name=x]",
        "Toss denied: status=403, code=API_KEY_ACCESS_DENIED, message=x|Toss denied: status=403,"
            + " code=*** message=x"
      })
  void 로그_문장_안의_민감값을_가린다(String raw, String expected) {
    assertThat(LogMasking.maskSensitive(raw)).isEqualTo(expected);
  }

  @Test
  void 공급자_오류_식별자는_비밀이_아닌_reason_키로_기록하면_그대로_남는다() {
    assertThat(
            LogMasking.maskSensitive(
                "Toss denied: operation=charge, status=403, reason=API_KEY_ACCESS_DENIED,"
                    + " message=x"))
        .isEqualTo(
            "Toss denied: operation=charge, status=403, reason=API_KEY_ACCESS_DENIED, message=x");
    assertThat(LogMasking.maskSensitive("배치 작업을 건너뛰었습니다. job=a key=k1 reason=NOT_CONFIGURED"))
        .isEqualTo("배치 작업을 건너뛰었습니다. job=a key=k1 reason=NOT_CONFIGURED");
  }

  @Test
  void 민감값이_없는_문장은_그대로_둔다() {
    assertThat(LogMasking.maskSensitive("사용자 id=42 로그인")).isEqualTo("사용자 id=42 로그인");
    assertThat(LogMasking.maskSensitive(null)).isNull();
  }
}
