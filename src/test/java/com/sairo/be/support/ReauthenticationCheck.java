package com.sairo.be.support;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorStepUpState;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.function.Executable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.transaction.support.TransactionTemplate;

public record ReauthenticationCheck(
    JdbcTemplate jdbc, TransactionTemplate transaction, OperatorStepUpState stepUp) {

  public record Call(
      long operatorId,
      Callable<ResultActions> send,
      String table,
      long id,
      String lock,
      String auditAction,
      ResultMatcher success,
      ErrorCode replay) {}

  public void acceptsTheSameRequestOnceAfterReauthentication(
      Call call, Runnable expire, Executable reauthenticate) throws Throwable {
    String before = snapshot(call);
    assertError(call.send().call(), ErrorCode.STEP_UP_REQUIRED);
    assertThat(snapshot(call)).isEqualTo(before);
    expire.run();
    assertError(call.send().call(), ErrorCode.STEP_UP_REQUIRED);
    assertThat(snapshot(call)).isEqualTo(before);

    reauthenticate.execute();
    call.send().call().andExpect(call.success());
    String after = snapshot(call);
    assertThat(after).isNotEqualTo(before);
    assertError(call.send().call(), call.replay());
    assertThat(snapshot(call)).isEqualTo(after);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = ?",
                Long.class,
                call.auditAction()))
        .isEqualTo(1);
  }

  public void rejectsWhenAuthorityIsLostWhileWaiting(Call call) throws Exception {
    String before = snapshot(call);
    assertError(
        sendAndWait(
            call,
            () ->
                doThrow(new BusinessException(ErrorCode.STEP_UP_REQUIRED))
                    .when(stepUp)
                    .require(any())),
        ErrorCode.STEP_UP_REQUIRED);
    reset(stepUp);
    assertThat(snapshot(call)).isEqualTo(before);

    assertError(
        sendAndWait(
            call,
            () ->
                jdbc.update(
                    "DELETE FROM operator_role_assignment WHERE operator_account_id = ?",
                    call.operatorId())),
        ErrorCode.FORBIDDEN);
    assertThat(snapshot(call)).isEqualTo(before);
  }

  private ResultActions sendAndWait(Call call, Runnable whileHoldingLock) throws Exception {
    try (var pool = Executors.newSingleThreadExecutor()) {
      Future<ResultActions> response =
          transaction.execute(
              status -> {
                jdbc.queryForList(call.lock());
                var running = pool.submit(call.send());
                LockWaits.awaitBlockedByCurrentTransaction(jdbc, running);
                whileHoldingLock.run();
                return running;
              });
      return response.get(60, TimeUnit.SECONDS);
    }
  }

  private String snapshot(Call call) {
    return jdbc.queryForObject(
        "SELECT to_jsonb(t)::text || ' audits=' || (SELECT count(*) FROM ops_audit_log) FROM "
            + call.table()
            + " t WHERE t.id = ?",
        String.class,
        call.id());
  }
}
