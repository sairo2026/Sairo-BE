package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockWaits;
import com.sairo.be.support.LockWaits.Lock;
import java.time.OffsetDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class DeletionRecordLossIntegrationTest extends DeletionRecordLossTestBase {

  @Autowired private TransactionTemplate transaction;

  @Test
  void 파기가_끝난_뒤_기록_연결이_끊겨도_누가_무엇을_지웠는지_남는다() throws Exception {
    executeAndLoseRecordConnection();

    assertThat(queueAudits()).isEqualTo(1);
  }

  @Test
  void 결과_기록이_빠진_파기_건은_취소할_수_없다() throws Exception {
    executeAndLoseRecordConnection();

    assertError(
        post(QUEUE + queueId + "/cancel", "{\"reason\":\"늦은 취소\"}", cookie),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 결과_기록이_빠진_파기_건은_보류할_수_없다() throws Exception {
    executeAndLoseRecordConnection();
    OffsetDateTime hold = OffsetDateTime.now().plusMonths(3);

    assertError(
        post(
            QUEUE + queueId + "/exclude",
            "{\"exclusionReason\":\"분쟁\",\"holdExpiresAt\":\""
                + hold
                + "\",\"exclusionReviewedAt\":\""
                + hold.minusMonths(1)
                + "\",\"approvedByOperatorId\":"
                + operator("승인담당", OperatorRole.PRIVACY).id()
                + "}",
            cookie),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 결과_기록이_빠진_파기_건은_다시_실행하지_않는다() throws Exception {
    executeAndLoseRecordConnection();
    org.mockito.Mockito.reset(storage);

    assertError(post(QUEUE + queueId + "/execute", "", cookie), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 파기가_끝나기_전에_기록_연결이_끊기면_지우지_않는다() throws Exception {
    Lock memberRow = Lock.row("app_user", userId);

    try (var pool = Executors.newSingleThreadExecutor()) {
      var response =
          transaction.execute(
              status -> {
                memberRow.hold(jdbcTemplate);
                var running = pool.submit(() -> post(QUEUE + queueId + "/execute", "", cookie));
                LockWaits.awaitWaiter(jdbcTemplate, running, memberRow);
                disconnectRecorder();
                return running;
              });
      response.get(60, TimeUnit.SECONDS).andExpect(status().is5xxServerError());
    }

    assertThat(personalDataLeft()).isTrue();
    assertThat(storage.find(exportKey)).isPresent();
    assertThat(queueAudits()).isZero();
  }
}
