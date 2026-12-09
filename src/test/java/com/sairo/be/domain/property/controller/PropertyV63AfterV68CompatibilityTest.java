package com.sairo.be.domain.property.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "spring.flyway.target=63")
class PropertyV63AfterV68CompatibilityTest extends PropertyIntegrationTestBase {
  private static final String SHARED_NAME = "복구 호환 필드";

  private record LockSample(long nanos, String mode) {}

  @Test
  void v68에서도_기존_필드_읽기와_쓰기가_유지되지만_구버전은_사무소간_중복명을_거부한다()
      throws Exception {
    assertThat(currentMigration()).isEqualTo(63);
    var first = newStaff(OfficeMembershipRole.OWNER);
    var second = newStaff(OfficeMembershipRole.OWNER);
    var third = newStaff(OfficeMembershipRole.OWNER);
    Cookie firstCookie = cookieOf(first);
    Cookie secondCookie = cookieOf(second);
    Cookie thirdCookie = cookieOf(third);
    long category = categoryIdOf("APARTMENT");
    String fields = "/api/property-categories/" + category + "/fields";
    long firstField = createCustomField(fields, SHARED_NAME, firstCookie);
    long property = createProperty(firstCookie, "복구 호환 매물", category);
    assertThat(visibleFields(fields, secondCookie)).doesNotContain(firstField);

    migrateTo("66", "property_custom_field_definition");
    migrateTo("67", "customer");
    migrateTo("68", "contract");
    assertThat(currentMigration()).isEqualTo(68);

    Long secondField = jdbcTemplate.queryForObject(
        """
        INSERT INTO property_custom_field_definition (category_id, office_id, field_name, field_type)
        VALUES (?, ?, ?, 'TEXT') RETURNING id
        """, Long.class, category, second.office().getId(), SHARED_NAME);
    assertThat(secondField).isNotNull().isNotEqualTo(firstField);
    assertThat(visibleFields(fields, firstCookie)).contains(firstField).doesNotContain(secondField);
    assertThat(visibleFields(fields, secondCookie)).contains(secondField).doesNotContain(firstField);
    assertThat(visibleFields(fields, thirdCookie)).doesNotContain(firstField, secondField);

    long newField = createCustomField(fields, "새 복구 필드", thirdCookie);
    assertThat(visibleFields(fields, thirdCookie)).contains(newField);
    String value = "/api/properties/" + property + "/fields/" + firstField;
    mockMvc.perform(jsonPutAs(value, "{\"value\":\"유지\"}", firstCookie, 1))
        .andExpect(status().isOk()).andExpect(jsonPath("$.value").value("유지"));
    assertError(mockMvc.perform(jsonPutAs(value, "{\"value\":\"안됨\"}", thirdCookie, 2)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(jsonPostAs(fields, fieldBody(SHARED_NAME), thirdCookie)),
        ErrorCode.FIELD_NAME_DUPLICATED);
    assertError(mockMvc.perform(jsonPostAs(fields, fieldBody(SHARED_NAME), firstCookie)),
        ErrorCode.FIELD_NAME_DUPLICATED);
    System.out.println("COMPATIBILITY_V63_ON_V68 reads=PASS write=PASS tenant-boundary=PASS cross-office-reuse=REJECTED_BY_OLD_CODE");
  }

  private long currentMigration() {
    return jdbcTemplate.queryForObject(
        "SELECT max(version::bigint) FROM flyway_schema_history WHERE success", Long.class);
  }

  private void migrateTo(String target, String table) throws InterruptedException {
    var flyway = Flyway.configure().dataSource(jdbcTemplate.getDataSource()).target(target).load();
    var locks = new ArrayList<LockSample>();
    long rows = jdbcTemplate.queryForObject("SELECT count(*) FROM public." + table, Long.class);
    long started = System.nanoTime();
    try (var sampler = Executors.newSingleThreadScheduledExecutor()) {
      var pending = sampler.scheduleWithFixedDelay(() -> {
        for (String mode : jdbcTemplate.queryForList(
            """
            SELECT mode FROM pg_locks WHERE relation = to_regclass(?) AND granted
              AND mode IN ('ShareLock', 'AccessExclusiveLock')
            """, String.class, "public." + table)) {
          locks.add(new LockSample(System.nanoTime(), mode));
        }
      }, 0, 2, TimeUnit.MILLISECONDS);
      try {
        flyway.migrate();
      } finally {
        pending.cancel(false);
        sampler.shutdown();
        assertThat(sampler.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      }
    }
    long wallMs = (System.nanoTime() - started) / 1_000_000;
    double spanMs = locks.size() < 2 ? 0.0
        : (locks.getLast().nanos() - locks.getFirst().nanos()) / 1_000_000.0;
    System.out.printf("MIGRATION_LOCK version=%s table=%s rows=%d wallMs=%d samples=%d observedSpanMs=%.3f modes=%s%n",
        target, table, rows, wallMs, locks.size(), spanMs,
        locks.stream().map(LockSample::mode).distinct().toList());
  }

  private long createCustomField(String url, String name, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(mockMvc.perform(jsonPostAs(url, fieldBody(name), cookie))
        .andExpect(status().isCreated()).andReturn()).get("fieldDefinitionId").asLong();
  }

  private String fieldBody(String name) {
    return "{\"fieldName\":\"" + name + "\",\"fieldType\":\"TEXT\"}";
  }

  private List<Long> visibleFields(String url, Cookie cookie) throws Exception {
    var response = AuthFlowSupport.json(mockMvc.perform(authedGet(url, cookie))
        .andExpect(status().isOk()).andReturn());
    var ids = new ArrayList<Long>();
    for (var item : response.get("items")) {
      ids.add(item.get("fieldDefinitionId").asLong());
    }
    return ids;
  }
}
