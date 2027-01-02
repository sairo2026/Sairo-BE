package com.sairo.be.domain.ops.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockWaits.Lock;
import com.sairo.be.support.OpsIntegrationTestBase;
import com.sairo.be.support.ReauthenticationCheck;
import com.sairo.be.support.SupportIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class OpsImportExecuteStepUpIntegrationTest extends SupportIntegrationTestBase {

  @Autowired private TransactionTemplate transaction;
  @MockitoSpyBean private OperatorStepUpState stepUpState;

  private long batchId;
  private Cookie operator;
  private ReauthenticationCheck.Call call;

  @BeforeEach
  void setUp() throws Exception {
    long operatorId =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES ('kakao-execute-step-up', '이전담당', 'ACTIVE', true,"
                + " 'x') RETURNING id",
            Long.class);
    jdbcTemplate.update(
        "INSERT INTO operator_role_assignment (operator_account_id, role) VALUES (?, 'MIGRATION')",
        operatorId);
    String sessionId =
        sessions.createOperatorSession(
            new OperatorPrincipal(operatorId, "이전담당", List.of(OperatorRole.MIGRATION)),
            Instant.now(),
            Instant.now());
    operator =
        new Cookie(
            OpsIntegrationTestBase.OPS_COOKIE_NAME,
            Base64.getEncoder().encodeToString(sessionId.getBytes(StandardCharsets.UTF_8)));
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    batchId = uploadCustomers(owner, "C-1,홍길동,,,");
    long requestId = toReview(owner, batchId, operatorId);
    approve(owner, requestId);
    long version = supportVersion(requestId);
    call =
        new ReauthenticationCheck.Call(
            operatorId,
            () ->
                mockMvc.perform(
                    postWithVersion(
                        "/api/ops/import-support-requests/" + requestId + "/execute",
                        null,
                        operator,
                        version)),
            "import_batch",
            batchId,
            Lock.row("import_batch", batchId),
            "IMPORT_SUPPORT_EXECUTED",
            status().isAccepted(),
            ErrorCode.INVALID_TRANSITION);
  }

  private void stepUpUntil(Instant until) {
    setSessionAttribute(operator, OperatorStepUpState.STEP_UP_UNTIL_ATTRIBUTE, until);
  }

  private ReauthenticationCheck check() {
    return new ReauthenticationCheck(jdbcTemplate, transaction, stepUpState);
  }

  @Test
  void 이전_실행은_재인증한_뒤_같은_요청을_한_번만_처리한다() throws Throwable {
    check()
        .acceptsTheSameRequestOnceAfterReauthentication(
            call,
            () -> stepUpUntil(Instant.now().minusSeconds(1)),
            () -> stepUpUntil(Instant.now().plusSeconds(300)));
    assertThat(batchStatus(batchId)).isEqualTo("COMPLETED");
  }

  @Test
  void 이전_실행은_잠금을_기다리는_사이_자격을_잃으면_시작하지_않는다() throws Exception {
    stepUpUntil(Instant.now().plusSeconds(300));
    check().rejectsWhenAuthorityIsLostWhileWaiting(call);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id = (SELECT office_id FROM"
                    + " import_batch WHERE id = ?)",
                Long.class,
                batchId))
        .isZero();
  }
}
