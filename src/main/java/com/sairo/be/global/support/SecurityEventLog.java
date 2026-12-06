package com.sairo.be.global.support;

import jakarta.servlet.http.HttpServletRequest;
import java.util.EnumMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.HandlerMapping;

/**
 * 보안 이벤트를 CloudWatch 지표 필터가 셀 수 있도록 한 줄로 남기는 정적 도우미다. 운영자 감사 기록은 DB에만 있으므로 경보가 필요한 결정 지점에서만 호출한다.
 * 정상 흐름의 매 요청에서는 호출하지 않는다.
 *
 * <h2>로그 한 줄 형식</h2>
 *
 * <pre>
 * SECURITY_EVENT type=&lt;TYPE&gt; outcome=&lt;OUTCOME&gt; [key=value ...]
 * </pre>
 *
 * <ul>
 *   <li>로거 이름은 {@code SECURITY_EVENT}이다. 메시지 앞에 시각, 레벨, traceId, 로거 이름이 붙으므로 지표 필터는 줄 처음 고정이 아니라
 *       {@code "SECURITY_EVENT type=LOGIN_LOCKOUT"}처럼 문구 포함으로 건다.
 *   <li>{@code type}은 아래 표의 이름 하나, {@code outcome}은 {@code DENIED|FAILED|GRANTED|DETECTED} 중 하나이며
 *       type마다 고정이다. 키는 아래 표의 고정 목록이고 항상 같은 순서(표 순서)로 나온다.
 *   <li>값은 열거형 이름, 숫자 id, 경로 템플릿, 규칙 이름만 쓴다. 이메일, 전화번호, 이름, 토큰, IP, 요청 본문, 자유 문구는 호출 지점에서도 넘기지 않는다.
 *       문자열 값은 {@code [A-Za-z0-9_./{}:-]} 밖의 문자(공백, {@code =}, {@code @}, 제어 문자, 한글)를 {@code _}로
 *       바꾸고 120자로 자른다. 값이 없으면 키를 생략한다.
 *   <li>키 이름에는 {@code token, ticket, code, password, secret}을 넣지 않는다. 콘솔 마스킹이 {@code 키=값}을 가려 버린다.
 * </ul>
 *
 * <h2>이벤트 표</h2>
 *
 * <table>
 *   <caption>type, outcome, 로그 레벨</caption>
 *   <tr><th>type</th><th>outcome</th><th>레벨</th><th>뜻</th></tr>
 *   <tr><td>LOGIN_FAILURE</td><td>FAILED</td><td>WARN</td><td>이메일 로그인 비밀번호 불일치 또는 미가입</td></tr>
 *   <tr><td>LOGIN_LOCKOUT</td><td>DETECTED</td><td>WARN</td><td>연속 실패로 계정 잠금이 걸린 순간(잠금당 한 번)</td></tr>
 *   <tr><td>RATE_LIMIT_BLOCKED</td><td>DENIED</td><td>WARN</td><td>요청 한도 초과로 429를 돌려준 요청</td></tr>
 *   <tr><td>OPERATOR_LOGIN_FAILURE</td><td>FAILED</td><td>WARN</td><td>운영자 로그인 거부 또는 2차 인증 실패</td></tr>
 *   <tr><td>STEP_UP_FAILED</td><td>FAILED</td><td>WARN</td><td>재인증 실패</td></tr>
 *   <tr><td>OPERATOR_ROLE_GRANTED</td><td>GRANTED</td><td>INFO</td><td>운영자 역할 부여 확정(커밋 뒤)</td></tr>
 *   <tr><td>OPERATOR_ROLE_REVOKED</td><td>GRANTED</td><td>INFO</td><td>운영자 역할 회수 확정(커밋 뒤). GRANTED는 권한 변경이 적용됐다는 뜻이다</td></tr>
 *   <tr><td>SELF_APPROVAL_DENIED</td><td>DENIED</td><td>WARN</td><td>요청자 본인 승인 시도 차단</td></tr>
 *   <tr><td>ACCESS_DENIED_BURST_CANDIDATE</td><td>DENIED</td><td>WARN</td><td>접근 정책이 403으로 막은 요청. 짧은 시간에 몰리면 경보 후보</td></tr>
 *   <tr><td>CSRF_REJECTED</td><td>DENIED</td><td>WARN</td><td>CSRF 토큰 불일치로 거절된 요청</td></tr>
 *   <tr><td>PG_MERCHANT_MISMATCH</td><td>DETECTED</td><td>WARN</td><td>결제사 응답 상점이 기록된 출처와 다름</td></tr>
 *   <tr><td>RECONCILIATION_ALERT</td><td>DETECTED</td><td>WARN</td><td>대사 경보가 실제로 발송된 순간(중복 제외)</td></tr>
 * </table>
 *
 * <h2>키 표(출력 순서)</h2>
 *
 * <p>{@code officeId, operatorId, targetOperatorId, invoiceId, route, principal, role, rule,
 * severity, alertType, reason}. {@code route}는 {@code /api/offices/{officeId}/...}처럼 경로 값이 아닌
 * 템플릿이다.
 *
 * <p>예: {@code SECURITY_EVENT type=ACCESS_DENIED_BURST_CANDIDATE outcome=DENIED route=/api/home
 * principal=MEMBER role=AGENT}
 */
public final class SecurityEventLog {

  public static final String LOGGER_NAME = "SECURITY_EVENT";

  private static final Logger LOG = LoggerFactory.getLogger(LOGGER_NAME);
  private static final int MAX_VALUE_LENGTH = 120;

  public enum Outcome {
    DENIED,
    FAILED,
    GRANTED,
    DETECTED
  }

  public enum Type {
    LOGIN_FAILURE(Outcome.FAILED, false),
    LOGIN_LOCKOUT(Outcome.DETECTED, false),
    RATE_LIMIT_BLOCKED(Outcome.DENIED, false),
    OPERATOR_LOGIN_FAILURE(Outcome.FAILED, false),
    STEP_UP_FAILED(Outcome.FAILED, false),
    OPERATOR_ROLE_GRANTED(Outcome.GRANTED, true),
    OPERATOR_ROLE_REVOKED(Outcome.GRANTED, true),
    SELF_APPROVAL_DENIED(Outcome.DENIED, false),
    ACCESS_DENIED_BURST_CANDIDATE(Outcome.DENIED, false),
    CSRF_REJECTED(Outcome.DENIED, false),
    PG_MERCHANT_MISMATCH(Outcome.DETECTED, false),
    RECONCILIATION_ALERT(Outcome.DETECTED, false);

    private final Outcome outcome;
    private final boolean audit;

    Type(Outcome outcome, boolean audit) {
      this.outcome = outcome;
      this.audit = audit;
    }

    public Outcome outcome() {
      return outcome;
    }

    /** 감사 성격이면 INFO, 아니면 WARN으로 남긴다. */
    public boolean isAudit() {
      return audit;
    }
  }

  private enum Key {
    OFFICE_ID("officeId"),
    OPERATOR_ID("operatorId"),
    TARGET_OPERATOR_ID("targetOperatorId"),
    INVOICE_ID("invoiceId"),
    ROUTE("route"),
    PRINCIPAL("principal"),
    ROLE("role"),
    RULE("rule"),
    SEVERITY("severity"),
    ALERT_TYPE("alertType"),
    REASON("reason");

    private final String label;

    Key(String label) {
      this.label = label;
    }
  }

  private SecurityEventLog() {}

  public static Event of(Type type) {
    return new Event(type);
  }

  /** 한 건의 보안 이벤트. 값은 열거형, 숫자 id, 템플릿 문자열만 받는다. */
  public static final class Event {

    private final Type type;
    private final Map<Key, String> fields = new EnumMap<>(Key.class);

    private Event(Type type) {
      this.type = type;
    }

    public Event officeId(Long id) {
      return put(Key.OFFICE_ID, id);
    }

    public Event operatorId(Long id) {
      return put(Key.OPERATOR_ID, id);
    }

    public Event targetOperatorId(Long id) {
      return put(Key.TARGET_OPERATOR_ID, id);
    }

    public Event invoiceId(Long id) {
      return put(Key.INVOICE_ID, id);
    }

    /** 경로 값이 들어 있지 않은 라우트 템플릿. */
    public Event route(String template) {
      return put(Key.ROUTE, template);
    }

    public Event principal(Enum<?> principalType) {
      return put(Key.PRINCIPAL, principalType);
    }

    public Event role(Enum<?> role) {
      return put(Key.ROLE, role);
    }

    /** 요청 한도 규칙 이름(상수). 식별자 값은 넘기지 않는다. */
    public Event rule(String ruleName) {
      return put(Key.RULE, ruleName);
    }

    public Event severity(Enum<?> severity) {
      return put(Key.SEVERITY, severity);
    }

    public Event alertType(Enum<?> alertType) {
      return put(Key.ALERT_TYPE, alertType);
    }

    public Event reason(Enum<?> reason) {
      return put(Key.REASON, reason);
    }

    private Event put(Key key, Object value) {
      if (value != null) {
        fields.put(key, sanitize(value instanceof Enum<?> e ? e.name() : value.toString()));
      }
      return this;
    }

    /** 한 줄 문자열로 만든다. 로거 레벨과 무관하게 항상 같은 형식이다. */
    public String format() {
      StringBuilder line =
          new StringBuilder(96)
              .append("SECURITY_EVENT type=")
              .append(type.name())
              .append(" outcome=")
              .append(type.outcome().name());
      fields.forEach((key, value) -> line.append(' ').append(key.label).append('=').append(value));
      return line.toString();
    }

    /** 트랜잭션 안에서 부르면 커밋된 뒤에만 남긴다. 롤백된 변경은 남기지 않는다. */
    public void logAfterCommit() {
      AfterCommit.run(this::log);
    }

    public void log() {
      if (type.isAudit()) {
        if (LOG.isInfoEnabled()) {
          LOG.info(format());
        }
      } else if (LOG.isWarnEnabled()) {
        LOG.warn(format());
      }
    }
  }

  /** 요청에 매칭된 라우트 템플릿. 매칭된 처리기가 없으면 원본 경로 대신 UNMATCHED를 쓴다. */
  public static String routeOf(HttpServletRequest request) {
    Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    return pattern instanceof String template ? template : "UNMATCHED";
  }

  static String sanitize(String raw) {
    if (raw == null || raw.isEmpty()) {
      return "-";
    }
    int length = Math.min(raw.length(), MAX_VALUE_LENGTH);
    StringBuilder out = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      char c = raw.charAt(i);
      boolean allowed =
          (c >= 'A' && c <= 'Z')
              || (c >= 'a' && c <= 'z')
              || (c >= '0' && c <= '9')
              || c == '_'
              || c == '.'
              || c == '/'
              || c == '{'
              || c == '}'
              || c == ':'
              || c == '-';
      out.append(allowed ? c : '_');
    }
    return out.toString();
  }
}
