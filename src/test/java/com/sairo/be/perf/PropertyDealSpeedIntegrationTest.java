package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@Import(SqlRecordingConfiguration.class)
@TestPropertySource(
    properties = {
      "sairo.migration.new-fields-enabled=false",
      "sairo.migration.property-deal-fields-enabled=true",
      "sairo.migration.property-manager-field-enabled=true"
    })
class PropertyDealSpeedIntegrationTest extends ImportIntegrationTestBase {

  private static final int STAFF = 20;
  private static final String HEADER = "매물번호,매물명,주소,매물메모,건물명,거래유형,매매가(만원),보증금(만원),월세(만원),담당자";
  private static final String BASE =
      "{\"sourceSystem\":\"양셀\",\"mappings\":["
          + "{\"sourceColumn\":\"매물번호\",\"targetField\":\"propertySourceId\"},"
          + "{\"sourceColumn\":\"매물명\",\"targetField\":\"propertyName\"},"
          + "{\"sourceColumn\":\"주소\",\"targetField\":\"propertyAddress\"},"
          + "{\"sourceColumn\":\"매물메모\",\"targetField\":\"propertyMemo\"}";
  private static final String MEMO = BASE + "]}";
  private static final String DEAL =
      BASE
          + ",{\"sourceColumn\":\"건물명\",\"targetField\":\"propertyBuildingName\"},"
          + "{\"sourceColumn\":\"거래유형\",\"targetField\":\"propertyDealType\"},"
          + "{\"sourceColumn\":\"매매가(만원)\",\"targetField\":\"propertySalePrice\"},"
          + "{\"sourceColumn\":\"보증금(만원)\",\"targetField\":\"propertyDepositAmount\"},"
          + "{\"sourceColumn\":\"월세(만원)\",\"targetField\":\"propertyMonthlyRentAmount\"},"
          + "{\"sourceColumn\":\"담당자\",\"targetField\":\"propertyManagerName\"}]}";

  @Test
  void 매물_만_줄을_메모로_남길_때와_칸에_저장할_때의_시간을_번갈아_잰다() throws Exception {
    run("예열", false, 1_000);
    run("예열", true, 1_000);
    for (boolean deal : List.of(false, true, true, false)) {
      run("측정", deal, 10_000);
    }
  }

  private void run(String phase, boolean deal, int rows) throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    for (int i = 0; i < STAFF; i++) {
      var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
      jdbcTemplate.update(
          "UPDATE app_user SET name = ? WHERE id = ?", "합성직원" + i, agent.principal().userId());
    }
    Cookie cookie = cookieOf(owner);
    String[] data = IntStream.range(0, rows).mapToObj(i -> row(i)).toArray(String[]::new);
    long batch = uploadBatch(cookie, "매물.csv", csvWith(HEADER, data), "PROPERTY");
    confirmMapping(cookie, batch, deal ? DEAL : MEMO);
    long started = System.nanoTime();
    mockMvc
        .perform(authedGet("/api/import-batches/" + batch + "/preview?page=0&size=25", cookie))
        .andExpect(status().isOk());
    SqlRecorder.Scenario scenario = SqlRecorder.begin(phase);
    long previewed = System.nanoTime();
    executeBatch(cookie, batch);
    long finished = System.nanoTime();
    SqlRecorder.end();

    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    assertThat(number("SELECT count(*) FROM property WHERE office_id = ?", office)).isEqualTo(rows);
    assertThat(
            number(
                "SELECT count(*) FROM property p JOIN property_offer o ON o.property_id = p.id"
                    + " WHERE p.office_id = ? AND p.building_name IS NOT NULL",
                office))
        .isEqualTo(deal ? rows : 0);
    assertThat(
            number(
                "SELECT count(DISTINCT managing_membership_id) FROM property WHERE office_id = ?",
                office))
        .isEqualTo(deal ? STAFF : 1);
    Files.writeString(
        Path.of("build/deal-speed.txt"),
        "%s %s rows=%d previewMs=%d executeMs=%d%n"
            .formatted(
                phase,
                deal ? "칸" : "메모",
                rows,
                (previewed - started) / 1_000_000,
                (finished - previewed) / 1_000_000),
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND);
    List<SqlRecorder.Stat> stats = scenario.byTotalTime();
    StringBuilder lines =
        new StringBuilder(
            "  SQL 합계 %.0f ms, 문장 %d개%n"
                .formatted(
                    stats.stream().mapToDouble(SqlRecorder.Stat::totalMillis).sum(),
                    scenario.statementCount()));
    for (SqlRecorder.Stat stat : stats.stream().limit(25).toList()) {
      String text = stat.sql.replaceAll("\\s+", " ");
      lines.append(
          "  SQL %8.0f ms %6d회 | %s%n"
              .formatted(
                  stat.totalMillis(), stat.count, text.substring(0, Math.min(150, text.length()))));
    }
    Files.writeString(
        Path.of("build/deal-speed.txt"),
        lines,
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND);
  }

  private static String row(int i) {
    String terms =
        switch (i % 3) {
          case 0 -> "매매," + (30_000 + i) + ",,";
          case 1 -> "전세,," + (10_000 + i) + ",";
          default -> "월세,,1000," + (30 + i % 90);
        };
    return "P-"
        + i
        + ",합성매물 "
        + i
        + ",서울 합성로 "
        + i
        + ",합성 메모,합성빌딩 "
        + i % 500
        + ","
        + terms
        + ",합성직원"
        + i % STAFF;
  }

  private long number(String sql, long office) {
    Long value = jdbcTemplate.queryForObject(sql, Long.class, office);
    return value == null ? -1 : value;
  }
}
