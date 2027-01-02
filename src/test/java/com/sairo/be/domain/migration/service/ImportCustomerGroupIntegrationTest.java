package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class ImportCustomerGroupIntegrationTest extends ImportIntegrationTestBase {
  @MockitoSpyBean private CustomerImportService customers;

  private static String[] rows(int n) {
    return IntStream.range(0, n)
        .mapToObj(i -> "group-" + i + ",합성" + i + ",,,")
        .toArray(String[]::new);
  }

  @Test
  void 두_묶음_사이의_중복과_파일_재실행을_따로_대사한다() throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String[] items = rows(30);
    items[8] = items[7];
    long batch = readyCustomerBatch(cookie, items);
    executeBatch(cookie, batch);
    var result = detail(cookie, batch).get("counts");
    assertThat(result.get("succeeded").asInt()).isEqualTo(29);
    assertThat(result.get("skippedByReason").get("duplicateInFile").asInt()).isOne();
    long repeat = readyCustomerBatch(cookie, items);
    executeBatch(cookie, repeat);
    assertThat(detail(cookie, repeat).get("counts").get("skippedDuplicate").asInt()).isEqualTo(30);
    assertThat(count("customer")).isEqualTo(29);
    assertThat(count("import_record_link")).isEqualTo(29);
    assertThat(count("import_row_result")).isEqualTo(60);
  }

  @Test
  void 넷째_고객_거절은_묶음을_롤백하고_줄별_결과를_한번만_기록한다() throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    var calls = new AtomicInteger();
    doAnswer(
            invocation -> {
              int n = calls.incrementAndGet();
              if (n == 4 || n == 8) throw new BusinessException(ErrorCode.INVALID_REQUEST);
              return invocation.callRealMethod();
            })
        .when(customers)
        .create(any(), any(), any());
    long batch = readyCustomerBatch(cookie, rows(8));
    executeBatch(cookie, batch);
    assertThat(calls.get()).isEqualTo(12);
    assertThat(count("customer")).isEqualTo(7);
    assertThat(count("import_record_link")).isEqualTo(7);
    assertThat(count("import_row_result")).isEqualTo(8);
    assertThat(detail(cookie, batch).get("counts").get("failed").asInt()).isOne();
  }

  @Test
  void 접근_거절은_묶음을_롤백하고_개별_재처리하지_않는다() throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    var calls = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (calls.incrementAndGet() == 4) throw new BusinessException(ErrorCode.FORBIDDEN);
              return invocation.callRealMethod();
            })
        .when(customers)
        .create(any(), any(), any());
    long batch = readyCustomerBatch(cookie, rows(16));
    executeBatch(cookie, batch);
    assertThat(calls.get()).isEqualTo(4);
    assertThat(batchStatus(batch)).isEqualTo("FAILED");
    assertThat(count("customer")).isZero();
    assertThat(count("import_record_link")).isZero();
    assertThat(count("import_row_result")).isZero();
  }
}
