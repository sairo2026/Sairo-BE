package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

@IntegrationTest
class BulkActivationReadIntegrationTest extends ImportIntegrationTestBase {

  private static final int ROWS = 400;

  @MockitoSpyBean private BulkJobRepository jobs;

  private long linkReads() {
    return jdbcTemplate.queryForObject(
        "SELECT coalesce(sum(coalesce(seq_tup_read, 0) + coalesce(idx_tup_fetch, 0)), 0)"
            + " FROM pg_stat_xact_user_tables WHERE relname = 'import_record_link'",
        Long.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"IMPORT_BATCH", "FILTER"})
  void 일괄_활성화는_매물마다_묶음의_연결_줄을_모두_읽지_않는다(String selection) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch =
        readyPropertyBatch(
            cookie,
            IntStream.rangeClosed(1, ROWS)
                .mapToObj(i -> "P-" + i + ",합성초안" + i + ",,,,,,")
                .toArray(String[]::new));
    executeBatch(cookie, batch);
    jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id");
    jdbcTemplate.execute("ANALYZE import_record_link");
    AtomicLong before = new AtomicLong();
    List<Long> reads = new ArrayList<>();
    BulkJobRepository target = AopTestUtils.getUltimateTargetObject(jobs);
    doAnswer(
            invocation -> {
              before.set(linkReads());
              return invocation.callRealMethod();
            })
        .when(target)
        .lock(anyLong());
    doAnswer(
            invocation -> {
              reads.add(linkReads() - before.get());
              return invocation.callRealMethod();
            })
        .when(target)
        .record(anyLong(), anyInt(), anyInt(), any(), any(), any(), any(), any());

    String detail =
        "FILTER".equals(selection)
            ? "\"property\":{\"registrationStage\":\"DRAFT\"}"
            : "\"batchId\":" + batch;
    mockMvc
        .perform(
            jsonPostAs(
                "/api/bulk-jobs",
                "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\""
                    + selection
                    + "\","
                    + detail
                    + "}}",
                cookie))
        .andExpect(status().isCreated());

    assertThat(reads).hasSize(ROWS).allMatch(read -> read <= 2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_record_link l JOIN property p"
                    + " ON p.id = l.target_entity_id AND p.registration_stage = 'ACTIVE'"
                    + " WHERE l.batch_id = ?"
                    + " AND CAST(l.saved_values->'activation'->>'version' AS bigint) = p.version",
                Integer.class,
                batch))
        .isEqualTo(ROWS);
  }
}
