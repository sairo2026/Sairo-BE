package com.sairo.be.domain.migration.service;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.import.monthly-limit=1")
class ImportMonthlyPolicyIntegrationTest extends ImportIntegrationTestBase {

  @Autowired private ImportBatchJdbcRepository batches;
  @Autowired private ImportMonthlyPolicy policy;

  @Test
  void 제한을_복구하면_목록과_실행의_판정이_일치하고_같은_묶음은_이중_차감하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long office = owner.office().getId();
    long next = readyCustomerBatch(cookie, "R-1,합성,,,");
    var other = newStaff(OfficeMembershipRole.OWNER);
    insertExecutedBatch(other, "another");
    assertThat(policy.remaining(office)).isEqualTo(1);
    long partial = insertExecutedBatch(owner, "partial");
    forceStatus(partial, "FAILED");
    policy.requireAvailable(office, partial);
    for (String url :
        List.of(
            "/api/import-batches",
            "/api/import-batches?page=0&size=25",
            "/api/import-batches?page=2&size=25")) {
      mockMvc
          .perform(authedGet(url, cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.monthlyLimitUnlimited").value(false))
          .andExpect(jsonPath("$.remainingThisMonth").value(0));
    }
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-batches/" + next + "/execute", "", cookie)),
        ErrorCode.IMPORT_QUOTA_EXCEEDED);
    assertThat(batchStatus(next)).isEqualTo("MAPPING");
    jdbcTemplate.update("DELETE FROM import_record_link WHERE batch_id = ?", partial);
    assertThat(policy.remaining(office)).isEqualTo(1);
    batches.markCancelled(partial, Instant.now(), 1, List.of());
    assertThat(policy.remaining(office)).isZero();
  }

  @Test
  void 한국시간_월경계와_연경계에서_진행_중인_작업만_다음_달에도_자리를_예약한다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long batch = insertExecutedBatch(owner, "boundary");
    var boundary = Instant.parse("2026-12-31T15:00:00Z");
    var before = boundary.minusSeconds(1);
    var december = new ImportMonthlyPolicy(batches, Clock.fixed(before, ZoneOffset.UTC), 1);
    var january = new ImportMonthlyPolicy(batches, Clock.fixed(boundary, ZoneOffset.UTC), 1);
    jdbcTemplate.update(
        "UPDATE import_batch SET executed_at = ?, cancellable_until = ? WHERE id = ?",
        Timestamp.from(before),
        Timestamp.from(before.plusSeconds(86400)),
        batch);
    assertThat(december.remaining(office)).isZero();
    assertThat(january.remaining(office)).isEqualTo(1);
    forceStatus(batch, "EXECUTING");
    assertThat(january.remaining(office)).isZero();
    forceStatus(batch, "COMPLETED");
    jdbcTemplate.update(
        "UPDATE import_batch SET executed_at = ?, cancellable_until = ? WHERE id = ?",
        Timestamp.from(boundary),
        Timestamp.from(boundary.plusSeconds(86400)),
        batch);
    assertThat(december.remaining(office)).isEqualTo(1);
    assertThat(january.remaining(office)).isZero();
    assertThatThrownBy(() -> new ImportMonthlyPolicy(batches, Clock.systemUTC(), -1))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
