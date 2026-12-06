package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;

class SecurityEventLogTest {

  private enum Sample {
    AGENT,
    CRITICAL
  }

  private static final Pattern LINE_FORMAT =
      Pattern.compile(
          "SECURITY_EVENT type=[A-Z_]+ outcome=(DENIED|FAILED|GRANTED|DETECTED)( [A-Za-z]+=[A-Za-z0-9_./{}:-]+)*");

  @Test
  void 형식은_type_outcome_키값_순서로_고정이고_키_순서는_호출_순서와_무관하다() {
    String line =
        SecurityEventLog.of(SecurityEventLog.Type.ACCESS_DENIED_BURST_CANDIDATE)
            .role(Sample.AGENT)
            .route("/api/offices/{officeId}/members")
            .principal(Sample.CRITICAL)
            .format();

    assertThat(line)
        .isEqualTo(
            "SECURITY_EVENT type=ACCESS_DENIED_BURST_CANDIDATE outcome=DENIED"
                + " route=/api/offices/{officeId}/members principal=CRITICAL role=AGENT");
  }

  @Test
  void 모든_타입은_고정_outcome을_가진_정해진_형식이다() {
    for (SecurityEventLog.Type type : SecurityEventLog.Type.values()) {
      String line =
          SecurityEventLog.of(type)
              .officeId(7L)
              .operatorId(8L)
              .targetOperatorId(9L)
              .invoiceId(10L)
              .route("/api/x/{id}")
              .principal(Sample.AGENT)
              .role(Sample.AGENT)
              .rule("auth-login-ip")
              .severity(Sample.CRITICAL)
              .alertType(Sample.AGENT)
              .reason(Sample.AGENT)
              .format();

      assertThat(line).matches(LINE_FORMAT);
      assertThat(line).startsWith("SECURITY_EVENT type=" + type.name() + " outcome=");
      assertThat(line)
          .contains(
              " officeId=7 operatorId=8 targetOperatorId=9 invoiceId=10 route=/api/x/{id}"
                  + " principal=AGENT role=AGENT rule=auth-login-ip severity=CRITICAL"
                  + " alertType=AGENT reason=AGENT");
    }
  }

  @Test
  void 콘솔_마스킹이_어떤_이벤트_줄도_바꾸지_않는다() {
    for (SecurityEventLog.Type type : SecurityEventLog.Type.values()) {
      String line =
          SecurityEventLog.of(type)
              .officeId(7L)
              .operatorId(8L)
              .targetOperatorId(9L)
              .invoiceId(10L)
              .route("/api/offices/{officeId}/members")
              .principal(Sample.AGENT)
              .role(Sample.AGENT)
              .rule("auth-login-ip")
              .severity(Sample.CRITICAL)
              .alertType(Sample.AGENT)
              .reason(Sample.AGENT)
              .format();

      assertThat(LogMasking.maskSensitive(line)).isEqualTo(line);
    }
  }

  @Test
  void 값이_없으면_키를_생략한다() {
    String line =
        SecurityEventLog.of(SecurityEventLog.Type.LOGIN_FAILURE)
            .officeId(null)
            .route(null)
            .role(null)
            .format();

    assertThat(line).isEqualTo("SECURITY_EVENT type=LOGIN_FAILURE outcome=FAILED");
  }

  @Test
  void 이메일_전화번호_이름_공백_등호_제어문자는_값에_남지_않는다() {
    String line =
        SecurityEventLog.of(SecurityEventLog.Type.RATE_LIMIT_BLOCKED)
            .rule("user@example.com\nSECURITY_EVENT type=FAKE outcome=GRANTED 010-1234-5678 홍길동=x")
            .format();

    assertThat(line).doesNotContain("\n").doesNotContain("\r");
    assertThat(line).doesNotContain("@").doesNotContain("홍길동");
    assertThat(line).doesNotContain(" type=FAKE").doesNotContain(" outcome=GRANTED");
    assertThat(line).matches(LINE_FORMAT);
    assertThat(line).startsWith("SECURITY_EVENT type=RATE_LIMIT_BLOCKED outcome=DENIED rule=");
  }

  @Test
  void 값은_120자로_자른다() {
    String line =
        SecurityEventLog.of(SecurityEventLog.Type.RATE_LIMIT_BLOCKED)
            .rule("a".repeat(500))
            .format();

    assertThat(line).endsWith(" rule=" + "a".repeat(120));
  }

  @Test
  void 경보형은_WARN_감사형은_INFO_한_줄로_남긴다() {
    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      SecurityEventLog.of(SecurityEventLog.Type.LOGIN_LOCKOUT).log();
      SecurityEventLog.of(SecurityEventLog.Type.OPERATOR_ROLE_GRANTED)
          .operatorId(1L)
          .targetOperatorId(2L)
          .role(Sample.AGENT)
          .log();

      assertThat(capture.events()).hasSize(2);
      assertThat(capture.events().get(0).getLevel()).isEqualTo(Level.WARN);
      assertThat(capture.events().get(0).getLoggerName()).isEqualTo("SECURITY_EVENT");
      assertThat(capture.lines().get(0))
          .isEqualTo("SECURITY_EVENT type=LOGIN_LOCKOUT outcome=DETECTED");
      assertThat(capture.events().get(1).getLevel()).isEqualTo(Level.INFO);
      assertThat(capture.lines().get(1))
          .isEqualTo(
              "SECURITY_EVENT type=OPERATOR_ROLE_GRANTED outcome=GRANTED"
                  + " operatorId=1 targetOperatorId=2 role=AGENT");
    }
  }

  @Test
  void 트랜잭션_밖의_logAfterCommit은_바로_남긴다() {
    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      SecurityEventLog.of(SecurityEventLog.Type.OPERATOR_ROLE_REVOKED).logAfterCommit();

      assertThat(capture.lines())
          .containsExactly("SECURITY_EVENT type=OPERATOR_ROLE_REVOKED outcome=GRANTED");
    }
  }

  @Test
  void 라우트는_매칭된_템플릿만_쓰고_없으면_UNMATCHED이다() {
    MockHttpServletRequest matched = new MockHttpServletRequest("GET", "/api/links/secret-value");
    matched.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/links/{token}");
    MockHttpServletRequest unmatched =
        new MockHttpServletRequest("GET", "/api/unknown/secret-value");

    assertThat(SecurityEventLog.routeOf(matched)).isEqualTo("/api/links/{token}");
    assertThat(SecurityEventLog.routeOf(unmatched)).isEqualTo("UNMATCHED");
  }

  @Test
  void 시험이_끝나면_로거_레벨을_원래대로_돌린다() {
    ch.qos.logback.classic.Logger logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(SecurityEventLog.LOGGER_NAME);
    Level before = logger.getLevel();

    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      assertThat(capture.events()).isEmpty();
    }

    assertThat(logger.getLevel()).isEqualTo(before);
  }
}
