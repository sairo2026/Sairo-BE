package com.sairo.be.global.error;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.support.PlainText;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerTest {

  private static final String UUID_PATTERN =
      "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
    validator.afterPropertiesSet();
    mockMvc =
        MockMvcBuilders.standaloneSetup(new Probe())
            .setControllerAdvice(new GlobalExceptionHandler())
            .setValidator(validator)
            .build();
  }

  @Test
  void 업무_예외는_코드_메시지_추적ID만_담은_문서_형식으로_응답한다() throws Exception {
    mockMvc
        .perform(get("/business").param("code", "RESOURCE_NOT_FOUND"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
        .andExpect(jsonPath("$.message").value("요청한 리소스를 찾을 수 없습니다."))
        .andExpect(jsonPath("$.traceId").value(matchesPattern(UUID_PATTERN)))
        .andExpect(jsonPath("$.fieldErrors").doesNotExist())
        .andExpect(jsonPath("$.instance").doesNotExist())
        .andExpect(jsonPath("$.title").doesNotExist());
  }

  @Test
  void 메일_공급자_거절은_공급자_문구와_주소_없이_503_고정_코드로_응답한다() throws Exception {
    mockMvc
        .perform(get("/mail-rejected"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("EMAIL_DELIVERY_UNAVAILABLE"))
        .andExpect(jsonPath("$.message").value("이메일을 보내지 못했습니다. 잠시 후 다시 시도해 주세요."))
        .andExpect(jsonPath("$.message").value(not(containsString("example.invalid"))))
        .andExpect(jsonPath("$.message").value(not(containsString("MessageRejected"))));
  }

  @Test
  void 요청_제한_응답은_retryAfterSeconds를_본문과_헤더에_담는다() throws Exception {
    mockMvc
        .perform(get("/rate-limited"))
        .andExpect(status().isTooManyRequests())
        .andExpect(header().string("Retry-After", "30"))
        .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
        .andExpect(jsonPath("$.retryAfterSeconds").value(30));
  }

  @Test
  void 구성원_신청_한도_초과는_한도_종류_한도_현재_건수를_담는다() throws Exception {
    mockMvc
        .perform(get("/quota").param("scope", "MEMBERSHIP"))
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.code").value("VISIT_REQUEST_QUOTA_EXCEEDED"))
        .andExpect(header().doesNotExist("Retry-After"))
        .andExpect(jsonPath("$.retryable").value(false))
        .andExpect(jsonPath("$.retryAfterSeconds").value(60))
        .andExpect(jsonPath("$.quotaScope").value("MEMBERSHIP"))
        .andExpect(jsonPath("$.limit").value(40))
        .andExpect(jsonPath("$.current").value(40));
  }

  @Test
  void 출입승인_신청_한도_초과는_다른_사무소_건수를_알리지_않도록_current가_null이다() throws Exception {
    mockMvc
        .perform(get("/quota").param("scope", "APPROVAL"))
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.quotaScope").value("APPROVAL"))
        .andExpect(jsonPath("$.limit").value(10))
        .andExpect(jsonPath("$.current").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(
            result ->
                org.assertj.core.api.Assertions.assertThat(
                        result.getResponse().getContentAsString())
                    .contains("\"current\":null"));
  }

  @Test
  void 버전_충돌은_currentVersion을_담는다() throws Exception {
    mockMvc
        .perform(get("/version-conflict"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"))
        .andExpect(jsonPath("$.currentVersion").value(7));
  }

  @Test
  void 약관_버전_변경은_changedItems를_담는다() throws Exception {
    mockMvc
        .perform(get("/terms-changed"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("TERMS_VERSION_CHANGED"))
        .andExpect(jsonPath("$.changedItems[0]").value("SERVICE_TERMS"));
  }

  @Test
  void 인증번호_오입력은_remainingAttempts를_담는다() throws Exception {
    mockMvc
        .perform(get("/wrong-code"))
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("VERIFICATION_CODE_INVALID"))
        .andExpect(jsonPath("$.remainingAttempts").value(3));
  }

  @Test
  void 제한_안내는_actionUrl을_담는다() throws Exception {
    mockMvc
        .perform(get("/action-url"))
        .andExpect(status().isPaymentRequired())
        .andExpect(jsonPath("$.code").value("PAYMENT_METHOD_REQUIRED"))
        .andExpect(jsonPath("$.actionUrl").value("/settings/billing"));
  }

  @Test
  void 승인자_조건_위반은_violatedRules를_담는다() throws Exception {
    mockMvc
        .perform(get("/violated"))
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.violatedRules[0]").value("MIN_LEAD_TIME"));
  }

  @Test
  void 필드_검증_실패는_field_code_message를_담은_fieldErrors로_응답한다() throws Exception {
    mockMvc
        .perform(
            post("/validated")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"\",\"memo\":\"" + "가".repeat(11) + "\",\"count\":0}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
        .andExpect(jsonPath("$.traceId").value(matchesPattern(UUID_PATTERN)))
        .andExpect(jsonPath("$.fieldErrors", hasSize(3)))
        .andExpect(jsonPath("$.fieldErrors[?(@.field == 'title')].code").value("REQUIRED"))
        .andExpect(jsonPath("$.fieldErrors[?(@.field == 'memo')].code").value("TOO_LONG"))
        .andExpect(jsonPath("$.fieldErrors[?(@.field == 'count')].code").value("OUT_OF_RANGE"));
  }

  @Test
  void 공백만_있는_이름과_HTML이_든_이름은_서로_다른_필드_오류_코드를_받는다() throws Exception {
    mockMvc
        .perform(
            post("/validated")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"   \",\"memo\":\"<b>굵게</b>\",\"count\":1}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.fieldErrors[?(@.field == 'title')].code").value("REQUIRED"))
        .andExpect(jsonPath("$.fieldErrors[?(@.field == 'memo')].code").value("HTML_NOT_ALLOWED"));
  }

  @Test
  void 앞뒤_공백을_제외한_길이로_최소_글자_수를_검증한다() throws Exception {
    mockMvc
        .perform(
            post("/min-length")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\" 가 \"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.fieldErrors[0].code").value("TOO_SHORT"));
  }

  @Test
  void 필수_파라미터_누락은_REQUIRED_필드_오류다() throws Exception {
    mockMvc
        .perform(get("/required-param"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.fieldErrors[0].field").value("keyword"))
        .andExpect(jsonPath("$.fieldErrors[0].code").value("REQUIRED"));
  }

  @Test
  void 파라미터_형식_오류는_TYPE_MISMATCH_필드_오류다() throws Exception {
    mockMvc
        .perform(get("/typed").param("count", "abc"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.fieldErrors[0].field").value("count"))
        .andExpect(jsonPath("$.fieldErrors[0].code").value("TYPE_MISMATCH"));
  }

  @Test
  void 깨진_JSON은_필드_오류_없이_INVALID_REQUEST로_응답한다() throws Exception {
    mockMvc
        .perform(post("/validated").contentType(MediaType.APPLICATION_JSON).content("{"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
        .andExpect(jsonPath("$.fieldErrors").doesNotExist());
  }

  @Test
  void 지원하지_않는_메서드는_문서_형식의_오류_본문을_가진다() throws Exception {
    mockMvc
        .perform(post("/rate-limited"))
        .andExpect(status().isMethodNotAllowed())
        .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
        .andExpect(jsonPath("$.traceId").value(matchesPattern(UUID_PATTERN)));
  }

  @Test
  void 인증_예외는_401_UNAUTHENTICATED이고_권한_예외는_403_FORBIDDEN이다() throws Exception {
    mockMvc
        .perform(get("/authentication-failure"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    mockMvc
        .perform(get("/access-denied"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("FORBIDDEN"));
  }

  @Test
  void 예상하지_못한_예외는_내부_정보를_숨기고_500으로_응답한다() throws Exception {
    mockMvc
        .perform(get("/unexpected"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
        .andExpect(jsonPath("$.message").value("일시적인 오류가 발생했습니다."))
        .andExpect(jsonPath("$.traceId").value(matchesPattern(UUID_PATTERN)))
        .andExpect(
            result ->
                org.assertj.core.api.Assertions.assertThat(
                        result.getResponse().getContentAsString())
                    .doesNotContain("SECRET_INTERNAL_DETAIL")
                    .doesNotContain("stackTrace"));
  }

  @Test
  void DB_규칙이_상태를_이유로_거절하면_500이_아니라_409_상태_충돌이다(CapturedOutput output) throws Exception {
    mockMvc
        .perform(get("/db-state").param("state", "55000"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"))
        .andExpect(jsonPath("$.traceId").value(matchesPattern(UUID_PATTERN)))
        .andExpect(
            result ->
                org.assertj.core.api.Assertions.assertThat(
                        result.getResponse().getContentAsString())
                    .doesNotContain("trigger_detail"));
    org.assertj.core.api.Assertions.assertThat(output.getAll())
        .contains("sqlState=55000")
        .doesNotContain("trigger_detail");
  }

  @Test
  void 다른_DB_오류는_내부_정보를_숨기고_계속_500이다(CapturedOutput output) throws Exception {
    mockMvc
        .perform(get("/db-state").param("state", "23505"))
        .andExpect(status().isInternalServerError())
        .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
        .andExpect(
            result ->
                org.assertj.core.api.Assertions.assertThat(
                        result.getResponse().getContentAsString())
                    .doesNotContain("trigger_detail"));
    org.assertj.core.api.Assertions.assertThat(output.getAll())
        .contains("sqlState=23505")
        .doesNotContain("trigger_detail");
  }

  @Test
  void DB_연결을_얻지_못한_경우만_500이_아니라_재시도_안내가_있는_503이다(CapturedOutput output) throws Exception {
    for (String kind : List.of("connect", "pool", "sqlstate-08001", "sqlstate-53300")) {
      mockMvc
          .perform(get("/db-outage").param("kind", kind))
          .andExpect(status().isServiceUnavailable())
          .andExpect(header().string("Retry-After", "5"))
          .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
          .andExpect(jsonPath("$.retryable").value(true))
          .andExpect(jsonPath("$.retryAfterSeconds").value(5))
          .andExpect(jsonPath("$.traceId").value(matchesPattern(UUID_PATTERN)))
          .andExpect(
              result ->
                  org.assertj.core.api.Assertions.assertThat(
                          result.getResponse().getContentAsString())
                      .doesNotContain("secret_conn_detail")
                      .doesNotContain("stackTrace"));
    }
    org.assertj.core.api.Assertions.assertThat(output.getAll())
        .contains("DB 연결 또는 응답 장애")
        .doesNotContain("secret_conn_detail");
  }

  @Test
  void 저장_요청에서는_DB_연결_장애여도_재시도_가능으로_단정하지_않는다() throws Exception {
    mockMvc
        .perform(post("/db-outage-write"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
        .andExpect(jsonPath("$.retryable").doesNotExist())
        .andExpect(jsonPath("$.message").value(containsString("먼저 확인")))
        .andExpect(header().doesNotExist("Retry-After"));
    mockMvc
        .perform(get("/business").param("code", "EMAIL_DELIVERY_UNAVAILABLE"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(jsonPath("$.retryable").doesNotExist());
    mockMvc
        .perform(get("/business").param("code", "SMS_UNAVAILABLE"))
        .andExpect(jsonPath("$.retryable").value(false));
    mockMvc
        .perform(get("/business").param("code", "IMPORT_QUOTA_EXCEEDED"))
        .andExpect(jsonPath("$.retryable").value(false));
    mockMvc
        .perform(get("/business").param("code", "VISIT_REQUEST_QUOTA_EXCEEDED"))
        .andExpect(jsonPath("$.retryable").value(false));
    mockMvc
        .perform(get("/business").param("code", "MFA_LOCKED"))
        .andExpect(jsonPath("$.retryable").value(false));
    for (String oneTime : List.of("/oauth/callback", "/ops/raw-access-grants/1/file")) {
      mockMvc
          .perform(get(oneTime))
          .andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.retryable").doesNotExist())
          .andExpect(header().doesNotExist("Retry-After"))
          .andExpect(jsonPath("$.message").value(containsString("처음부터 다시 시작")));
    }
    mockMvc
        .perform(get("/business").param("code", "RATE_LIMITED"))
        .andExpect(jsonPath("$.retryable").value(true));
  }

  @Test
  void 처리_결과를_알_수_없는_DB_오류와_시간_초과는_503으로_단정하지_않고_500으로_둔다() throws Exception {
    for (String kind : List.of("timeout", "sqlstate-08006", "sqlstate-57014", "sqlstate-08007")) {
      mockMvc
          .perform(get("/db-outage").param("kind", kind))
          .andExpect(status().isInternalServerError())
          .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
          .andExpect(jsonPath("$.retryable").doesNotExist());
    }
  }

  @Test
  void 오류_응답의_재시도_가능_여부는_상태에_따라_정해지고_서버가_모르면_필드가_없다() throws Exception {
    mockMvc
        .perform(get("/business").param("code", "RESOURCE_NOT_FOUND"))
        .andExpect(jsonPath("$.retryable").value(false));
    mockMvc
        .perform(get("/business").param("code", "RATE_LIMITED"))
        .andExpect(jsonPath("$.retryable").value(true));
    mockMvc.perform(get("/unexpected")).andExpect(jsonPath("$.retryable").doesNotExist());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "40P01,409,VERSION_CONFLICT",
    "55P03,409,VERSION_CONFLICT",
    "40001,500,INTERNAL_ERROR"
  })
  void 교착과_잠금_대기_초과는_충돌로_응답한다(String sqlState, int status, String code) {
    var exception =
        new org.springframework.dao.CannotAcquireLockException(
            "lock", new java.sql.SQLException("lock", sqlState));

    var response = new GlobalExceptionHandler().handleDataAccess(exception);

    org.assertj.core.api.Assertions.assertThat(response.getStatusCode().value()).isEqualTo(status);
    org.assertj.core.api.Assertions.assertThat(response.getBody().code()).isEqualTo(code);
  }

  @Test
  void 원인_체인이_순환해도_멈추지_않고_500으로_응답한다() {
    // 스프링의 예외 해석기도 원인 체인을 따라가 순환하면 MockMvc로는 재현되지 않는다. 핸들러를 직접 호출한다.
    RuntimeException first = new RuntimeException("first");
    RuntimeException second = new RuntimeException("second");
    first.initCause(second);
    second.initCause(first);
    var exception =
        new org.springframework.jdbc.UncategorizedSQLException(
            "task", "sql", new java.sql.SQLException(first));

    var response = new GlobalExceptionHandler().handleDataAccess(exception);

    org.assertj.core.api.Assertions.assertThat(response.getStatusCode().value()).isEqualTo(500);
    org.assertj.core.api.Assertions.assertThat(response.getBody().code())
        .isEqualTo("INTERNAL_ERROR");
  }

  @Test
  void 응답_본문에_ProblemDetail_필드가_없다() throws Exception {
    mockMvc
        .perform(get("/business").param("code", "FORBIDDEN"))
        .andExpect(jsonPath("$.type").doesNotExist())
        .andExpect(jsonPath("$.detail").doesNotExist())
        .andExpect(
            result ->
                org.hamcrest.MatcherAssert.assertThat(
                    result.getResponse().getContentAsString(), not(containsString("about:blank"))));
  }

  public record ValidatedRequest(
      @PlainText(min = 1, max = 10) String title,
      @PlainText(min = 0, max = 10) String memo,
      @Min(1) @Max(5) int count) {}

  public record MinLengthRequest(@PlainText(min = 2, max = 10) String name) {}

  @RestController
  static class Probe {

    @GetMapping("/business")
    void business(@RequestParam ErrorCode code) {
      throw new BusinessException(code);
    }

    @GetMapping("/mail-rejected")
    void mailRejected() {
      throw new com.sairo.be.global.port.MailDeliveryException(
          true, true, "MessageRejectedException");
    }

    @GetMapping("/rate-limited")
    void rateLimited() {
      throw BusinessException.rateLimited(30);
    }

    @GetMapping("/quota")
    void quota(@RequestParam BusinessException.QuotaScope scope) {
      if (scope == BusinessException.QuotaScope.MEMBERSHIP) {
        throw BusinessException.visitRequestQuotaExceeded(60, scope, 40, 40L);
      }
      throw BusinessException.visitRequestQuotaExceeded(60, scope, 10, 10L);
    }

    @GetMapping("/version-conflict")
    void versionConflict() {
      throw BusinessException.versionConflict(7);
    }

    @GetMapping("/terms-changed")
    void termsChanged() {
      throw BusinessException.termsVersionChanged(List.of("SERVICE_TERMS"));
    }

    @GetMapping("/wrong-code")
    void wrongCode() {
      throw BusinessException.verificationCodeInvalid(3);
    }

    @GetMapping("/action-url")
    void actionUrl() {
      throw BusinessException.withActionUrl(ErrorCode.PAYMENT_METHOD_REQUIRED, "/settings/billing");
    }

    @GetMapping("/violated")
    void violated() {
      throw BusinessException.approverConditionViolated(List.of("MIN_LEAD_TIME"));
    }

    @PostMapping("/validated")
    void validated(@Valid @RequestBody ValidatedRequest request) {}

    @PostMapping("/min-length")
    void minLength(@Valid @RequestBody MinLengthRequest request) {}

    @GetMapping("/required-param")
    void requiredParam(@RequestParam String keyword) {}

    @GetMapping("/typed")
    void typed(@RequestParam int count) {}

    @GetMapping("/authentication-failure")
    void authenticationFailure() {
      throw new BadCredentialsException("bad");
    }

    @GetMapping("/access-denied")
    void accessDenied() {
      throw new AccessDeniedException("denied");
    }

    @GetMapping("/db-state")
    void dbState(@RequestParam String state) {
      throw new org.springframework.jdbc.UncategorizedSQLException(
          "task", "sql", new java.sql.SQLException("trigger_detail", state));
    }

    @PostMapping("/db-outage-write")
    void dbOutageWrite() {
      throw new org.springframework.transaction.CannotCreateTransactionException(
          "secret_conn_detail", new java.sql.SQLTransientConnectionException("secret_conn_detail"));
    }

    @GetMapping({"/oauth/callback", "/ops/raw-access-grants/{id}/file"})
    void oauthCallback() {
      throw new org.springframework.transaction.CannotCreateTransactionException(
          "secret_conn_detail", new java.sql.SQLTransientConnectionException("secret_conn_detail"));
    }

    @GetMapping("/db-outage")
    void dbOutage(@RequestParam String kind) {
      switch (kind) {
        case "connect" ->
            throw new org.springframework.transaction.CannotCreateTransactionException(
                "secret_conn_detail",
                new java.sql.SQLTransientConnectionException("secret_conn_detail"));
        case "pool" ->
            throw new org.springframework.jdbc.CannotGetJdbcConnectionException(
                "secret_conn_detail",
                new java.sql.SQLTransientConnectionException("secret_conn_detail"));
        case "timeout" ->
            throw new org.springframework.dao.QueryTimeoutException(
                "secret_conn_detail", new java.sql.SQLTimeoutException("secret_conn_detail"));
        case "sqlstate-08001" ->
            throw new org.springframework.jdbc.UncategorizedSQLException(
                "task", "sql", new java.sql.SQLException("secret_conn_detail", "08001"));
        case "sqlstate-08006" ->
            throw new org.springframework.jdbc.UncategorizedSQLException(
                "task", "sql", new java.sql.SQLException("secret_conn_detail", "08006"));
        case "sqlstate-08007" ->
            throw new org.springframework.jdbc.UncategorizedSQLException(
                "task", "sql", new java.sql.SQLException("secret_conn_detail", "08007"));
        case "sqlstate-57014" ->
            throw new org.springframework.jdbc.UncategorizedSQLException(
                "task", "sql", new java.sql.SQLException("secret_conn_detail", "57014"));
        default ->
            throw new org.springframework.jdbc.UncategorizedSQLException(
                "task", "sql", new java.sql.SQLException("secret_conn_detail", "53300"));
      }
    }

    @GetMapping("/unexpected")
    void unexpected() {
      throw new IllegalStateException("SECRET_INTERNAL_DETAIL");
    }
  }
}
