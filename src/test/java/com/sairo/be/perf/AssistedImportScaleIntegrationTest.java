package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportMonthlyPolicy;
import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.SupportIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@IntegrationTest
@Tag("perf")
@EnabledIfEnvironmentVariable(
    named = "PERF_ASSISTED_IMPORT_ROWS",
    matches = "[1-9][0-9]{0,5}|1000000")
class AssistedImportScaleIntegrationTest extends SupportIntegrationTestBase {
  @Test
  void 대표가_승인한_이전_지원_배치를_같은_사무소에_저장하고_재조회한다() throws Exception {
    int total = Integer.parseInt(System.getenv("PERF_ASSISTED_IMPORT_ROWS"));
    var staff = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(staff);
    long operator = insertOperator("합성 이전담당");
    useUpMonthlyQuota(staff, ImportMonthlyPolicy.LEGACY_REMAINING);
    Instant started = Instant.now();

    for (int offset = 0; offset < total; offset += SpreadsheetParser.MAX_ROWS) {
      Instant batchStarted = Instant.now();
      int rows = Math.min(SpreadsheetParser.MAX_ROWS, total - offset);
      String[] data =
          IntStream.range(offset, offset + rows)
              .mapToObj(i -> "SUPPORT-SCALE-" + i + ",합성 고객 " + i + ",,,")
              .toArray(String[]::new);
      long batchId = uploadCustomers(cookie, data);
      long requestId = requestSupport(cookie, batchId, rows);
      operatorService.quote(requestId, 220_000, "합성 원본 묶음");
      confirmPayment(
          cookie, requestId, acceptQuote(cookie, requestId), "stub-support-" + requestId);
      operatorService.start(requestId, operator);
      submitMapping(requestId, operator, CUSTOMER_MAPPING);
      operatorService.submitReview(requestId, operator);
      approve(cookie, requestId);
      operatorService.execute(requestId, operator);
      long timeout = System.nanoTime() + Duration.ofMinutes(5).toNanos();
      String executionStatus = batchStatus(batchId);
      while ("EXECUTING".equals(executionStatus) && System.nanoTime() < timeout) {
        Thread.sleep(Duration.ofSeconds(1));
        executionStatus = batchStatus(batchId);
      }
      assertThat(executionStatus).as("지원 이전 배치 %d 실행 상태", batchId).isEqualTo("COMPLETED");

      var result = supportDetail(cookie, requestId).get("executionResult");
      assertThat(result.get("succeeded").intValue()).isEqualTo(rows);
      assertThat(result.get("failed").intValue()).isZero();
      assertThat(result.get("skippedDuplicate").intValue()).isZero();
      assertThat(result.get("unprocessed").intValue()).isZero();
      operatorService.deliver(requestId, operator);
      assertThat(supportDetail(cookie, requestId).get("status").asString()).isEqualTo("DELIVERED");
      PerfReport.line(
          "- 납품 구간 행 %,d~%,d, %d밀리초."
              .formatted(
                  offset + 1,
                  offset + rows,
                  Duration.between(batchStarted, Instant.now()).toMillis()));
    }

    long officeId = staff.office().getId();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id = ?", Long.class, officeId))
        .isEqualTo(total);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id <> ?", Long.class, officeId))
        .isZero();
    List<Long> reconciledCounts =
        jdbcTemplate.queryForObject(
            """
            SELECT count(*), count(DISTINCT link.source_id), count(DISTINCT c.id)
            FROM import_record_link link
            JOIN customer c ON c.id = link.target_entity_id AND c.office_id = link.office_id
            JOIN import_support_request support
              ON support.import_batch_id = link.batch_id AND support.office_id = link.office_id
            WHERE link.office_id = ? AND link.target_entity_type = 'CUSTOMER'
              AND support.status = 'DELIVERED'
            """,
            (row, index) -> List.of(row.getLong(1), row.getLong(2), row.getLong(3)),
            officeId);
    assertThat(reconciledCounts).containsExactly((long) total, (long) total, (long) total);
    PerfReport.line(
        "- 승인된 합성 이전 지원 %,d행 저장부터 납품까지 %d밀리초."
            .formatted(total, Duration.between(started, Instant.now()).toMillis()));
  }

  private long requestSupport(Cookie cookie, long batchId, int rows) throws Exception {
    var result =
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/import-support-requests",
                    "{\"importBatchId\":%d,\"sourceSystem\":\"합성 파일\",\"estimatedRowCount\":%d}"
                        .formatted(batchId, rows),
                    cookie))
            .andExpect(status().isOk())
            .andReturn();
    return AuthFlowSupport.json(result).get("requestId").longValue();
  }
}
