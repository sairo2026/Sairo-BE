package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItems;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.PropertyManagerLinker;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.PropertyInputParser;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class PropertyDealImportIntegrationTest extends ImportIntegrationTestBase {

  private static final String HEADER = "매물번호,매물명,주소,거래유형,매매가(만원),보증금(만원),월세(만원),담당자";
  private static final String MAPPING =
      "{\"sourceSystem\":\"양셀\",\"mappings\":["
          + "{\"sourceColumn\":\"매물번호\",\"targetField\":\"propertySourceId\"},"
          + "{\"sourceColumn\":\"매물명\",\"targetField\":\"propertyName\"},"
          + "{\"sourceColumn\":\"주소\",\"targetField\":\"propertyAddress\"},"
          + "{\"sourceColumn\":\"거래유형\",\"targetField\":\"propertyDealType\"},"
          + "{\"sourceColumn\":\"매매가(만원)\",\"targetField\":\"propertySalePrice\"},"
          + "{\"sourceColumn\":\"보증금(만원)\",\"targetField\":\"propertyDepositAmount\"},"
          + "{\"sourceColumn\":\"월세(만원)\",\"targetField\":\"propertyMonthlyRentAmount\"},"
          + "{\"sourceColumn\":\"담당자\",\"targetField\":\"propertyManagerName\"}]}";

  @MockitoSpyBean private PropertyManagerLinker linker;

  private long ready(Cookie cookie, String... rows) throws Exception {
    long batch = uploadBatch(cookie, "매물.csv", csvWith(HEADER, rows), "PROPERTY");
    confirmMapping(cookie, batch, MAPPING);
    return batch;
  }

  private void rename(TestData.Staff staff, String name) {
    jdbcTemplate.update(
        "UPDATE app_user SET name = ? WHERE id = ?", name, staff.principal().userId());
  }

  private JsonNode get(Cookie cookie, String url) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn());
  }

  private JsonNode preview(Cookie cookie, long batch) throws Exception {
    return get(cookie, "/api/import-batches/" + batch + "/preview?page=0&size=25").get("rows");
  }

  private Map<String, Object> saved(String name) {
    return jdbcTemplate.queryForMap(
        "SELECT p.managing_membership_id, p.version, o.deal_type, o.status, o.sale_price,"
            + " o.deposit_amount, o.monthly_rent_amount FROM property p"
            + " LEFT JOIN property_offer o ON o.property_id = p.id WHERE p.name = ?",
        name);
  }

  @Test
  void 거래_조건과_담당자를_저장하고_원본과_맞춰_보고_취소까지_된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    rename(owner, "합성대표");
    rename(agent, "합성직원");
    Cookie cookie = cookieOf(owner);
    long batch =
        ready(
            cookie,
            "P1,첫째,서울 합성로 1,매매,5억,,,합성 직원",
            "P2,둘째,서울 합성로 2,전세,,20000,0,",
            "P3,셋째,서울 합성로 3,월세,,1000,50,합성대표",
            "P4,넷째,서울 합성로 4,,,,,");

    executeBatch(cookie, batch);

    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    assertThat(saved("첫째"))
        .containsEntry("managing_membership_id", agent.membership().getId())
        .containsEntry("deal_type", "SALE")
        .containsEntry("status", "AVAILABLE")
        .containsEntry("sale_price", 500_000_000L)
        .containsEntry("version", 1L);
    assertThat(saved("둘째"))
        .containsEntry("managing_membership_id", owner.membership().getId())
        .containsEntry("deal_type", "JEONSE")
        .containsEntry("deposit_amount", 200_000_000L)
        .containsEntry("monthly_rent_amount", null);
    assertThat(saved("셋째"))
        .containsEntry("deal_type", "MONTHLY")
        .containsEntry("deposit_amount", 10_000_000L)
        .containsEntry("monthly_rent_amount", 500_000L);
    assertThat(saved("넷째")).containsEntry("deal_type", null);

    JsonNode report = get(cookie, "/api/import-batches/" + batch + "/reconciliation");
    assertThat(report.get("matched").asBoolean()).isTrue();
    assertThat(report.get("offers")).hasSize(3);
    JsonNode sale = report.get("offers").get(2);
    assertThat(sale.get("dealType").asString()).isEqualTo("SALE");
    assertThat(sale.get("source").get("salePrice").longValue()).isEqualTo(500_000_000L);
    assertThat(sale.get("source")).isEqualTo(sale.get("saved"));
    assertThat(report.get("managers").get("sourceRows").asInt()).isEqualTo(2);
    assertThat(report.get("managers").get("savedRows").asInt()).isEqualTo(2);

    Long second =
        jdbcTemplate.queryForObject("SELECT id FROM property WHERE name = '둘째'", Long.class);
    insertOffer(second, "SALE", "AVAILABLE", 1L, null, null);
    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batch + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.notCancelled.length()").value(1));
    assertThat(jdbcTemplate.queryForList("SELECT name FROM property", String.class))
        .containsExactly("둘째");
  }

  @Test
  void 모두_켜면_거래_조건과_건물명과_담당자를_목록과_제안에_모두_넣는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch =
        uploadBatch(
            cookie,
            "매물.csv",
            csvWith(HEADER + ",건물명", "P1,가,서울 합성로 1,매매,50000,,,합성대표,합성빌딩"),
            "PROPERTY");
    String[] fields = {
      "propertyBuildingName",
      "propertyDealType",
      "propertySalePrice",
      "propertyDepositAmount",
      "propertyMonthlyRentAmount",
      "propertyManagerName"
    };
    mockMvc
        .perform(authedGet("/api/import-batches/" + batch + "/mapping-suggestion", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.availableTargetFields[*].field", hasItems(fields)))
        .andExpect(jsonPath("$.suggestedMappings[*].targetField", hasItems(fields)));
  }

  @Test
  void 저장한_금액이_원본과_다르면_대조에서_드러난다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = ready(cookie, "P1,첫째,서울 합성로 1,매매,50000,,,");
    executeBatch(cookie, batch);
    jdbcTemplate.update(
        "UPDATE import_record_link SET saved_values ="
            + " jsonb_set(saved_values, '{salePrice}', '1') WHERE batch_id = ?",
        batch);

    JsonNode report = get(cookie, "/api/import-batches/" + batch + "/reconciliation");

    assertThat(report.get("matched").asBoolean()).isFalse();
    assertThat(report.get("offers").get(0).get("saved").get("salePrice").longValue()).isEqualTo(1);
  }

  @Test
  void 섞인_거래와_맞지_않는_금액은_매물만_저장하고_거래를_비운_까닭과_원본_값을_남긴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    List<String> codes =
        List.of(
            "MULTIPLE_DEAL_TYPES",
            "MULTIPLE_DEAL_TYPES",
            "DEAL_VALUE_MISMATCH",
            "DEAL_VALUE_MISMATCH",
            "REQUIRED_VALUE_MISSING",
            "REQUIRED_VALUE_MISSING",
            "INVALID_DEAL_TYPE",
            "INVALID_NUMBER");
    long batch =
        ready(
            cookie,
            "P1,가,서울 합성로 1,매매/전세,50000,20000,,",
            "P2,나,서울 합성로 2,전월세,,20000,50,",
            "P3,다,서울 합성로 3,매매,50000,20000,,",
            "P4,라,서울 합성로 4,전세,,20000,50,",
            "P5,마,서울 합성로 5,월세,,1000,,",
            "P6,바,서울 합성로 6,,50000,,,",
            "P7,사,서울 합성로 7,교환,,,,",
            "P8,아,서울 합성로 8,매매,5억~6억,,,");
    JsonNode rows = preview(cookie, batch);
    for (int index = 0; index < codes.size(); index++) {
      assertThat(severity(rows.get(index), codes.get(index))).as("%d", index).isEqualTo("WARNING");
      assertThat(rows.get(index).get("warnings").toString()).doesNotContain("ERROR");
      assertThat(rows.get(index).get("unitConversions")).as("%d", index).isEmpty();
    }
    assertThat(summary(cookie, batch).get("errorRowCount").asInt()).isZero();
    assertThat(summary(cookie, batch).get("dealNotSavedCount").asInt()).isEqualTo(8);
    assertThat(summary(cookie, batch).get("managerUnresolvedCount").asInt()).isZero();

    executeBatch(cookie, batch);

    assertThat(count("property")).isEqualTo(8);
    assertThat(count("property_offer")).isZero();
    assertThat(memo("가"))
        .contains("거래유형(원본값): 매매/전세", "매매가(만원)(원본값): 50000", "보증금(만원)(원본값): 20000")
        .doesNotContain("월세(만원)(원본값)");
    assertThat(memo("아")).contains("거래유형(원본값): 매매", "매매가(만원)(원본값): 5억~6억");
    JsonNode detail = detail(cookie, batch);
    assertThat(detail.get("counts").get("succeeded").asInt()).isEqualTo(8);
    assertThat(detail.get("counts").get("failed").asInt()).isZero();
    assertThat(detail.get("needsCheck").get("dealNotSaved").asInt()).isEqualTo(8);
    assertThat(detail.get("needsCheck").get("managerUnresolved").asInt()).isZero();
    JsonNode report = get(cookie, "/api/import-batches/" + batch + "/reconciliation");
    assertThat(report.get("matched").asBoolean()).isFalse();
    assertThat(report.get("offers")).isEmpty();
    assertThat(report.get("dealNotSavedRows").asInt()).isEqualTo(8);
  }

  @Test
  void 읽지_못한_금액에_민감한_번호가_있으면_메모로도_옮기지_않고_그_줄을_실패로_남긴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch =
        ready(
            cookie,
            "P1,가,서울 합성로 1,매매,900101-1234567,,,",
            "P2,나,서울 합성로 2,900101-1234567,50000,,,",
            "P3,다,서울 합성로 3,매매,50000,,,");

    executeBatch(cookie, batch);

    assertThat(jdbcTemplate.queryForList("SELECT name FROM property", String.class))
        .containsExactly("다");
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT failure_reason FROM import_row_result WHERE result = 'FAILED'",
                String.class))
        .hasSize(2)
        .allSatisfy(reason -> assertThat(reason).doesNotContain("900101"));
  }

  private static String severity(JsonNode row, String code) {
    for (JsonNode warning : row.get("warnings")) {
      if (code.equals(warning.get("code").asString())) {
        return warning.get("severity").asString();
      }
    }
    return null;
  }

  private JsonNode summary(Cookie cookie, long batch) throws Exception {
    return get(cookie, "/api/import-batches/" + batch + "/preview?page=0&size=25").get("summary");
  }

  private String memo(String name) {
    return jdbcTemplate.queryForObject(
        "SELECT memo FROM property WHERE name = ?", String.class, name);
  }

  @Test
  void 담당자를_정할_수_없으면_매물은_저장하고_담당자를_비운_까닭과_이름을_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var first = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var twin = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var gone = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    rename(owner, "합성대표");
    rename(first, "동명");
    rename(twin, "동명");
    rename(gone, "퇴사자");
    rename(deputy, "보조원");
    rename(stranger, "남의대표");
    var suspended = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    rename(suspended, "정지자");
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED', suspended_at = now() WHERE id = ?",
        suspended.membership().getId());
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'REVOKED', revoked_at = now(), revoked_by_type ="
            + " 'OWNER' WHERE id = ?",
        gone.membership().getId());
    Cookie cookie = cookieOf(owner);
    long batch =
        ready(
            cookie,
            "P1,가,서울 합성로 1,,,,,동명",
            "P2,나,서울 합성로 2,,,,,퇴사자",
            "P3,다,서울 합성로 3,,,,,보조원",
            "P4,라,서울 합성로 4,,,,,남의대표",
            "P5,마,서울 합성로 5,,,,,정지자",
            "P6,바,서울 합성로 6,매매,50000,,,합성대표",
            "P7,사,서울 합성로 7,,,,,");
    JsonNode rows = preview(cookie, batch);
    assertThat(severity(rows.get(0), "MANAGER_AMBIGUOUS")).isEqualTo("WARNING");
    assertThat(severity(rows.get(1), "MANAGER_UNAVAILABLE")).isEqualTo("WARNING");
    assertThat(severity(rows.get(2), "MANAGER_UNAVAILABLE")).isEqualTo("WARNING");
    assertThat(severity(rows.get(3), "MANAGER_NOT_FOUND")).isEqualTo("WARNING");
    assertThat(severity(rows.get(4), "MANAGER_UNAVAILABLE")).isEqualTo("WARNING");
    assertThat(rows.get(5).get("warnings")).isEmpty();
    assertThat(summary(cookie, batch).get("newCount").asInt()).isEqualTo(7);
    assertThat(summary(cookie, batch).get("managerUnresolvedCount").asInt()).isEqualTo(5);

    mockMvc
        .perform(
            jsonPostAs(
                "/api/import-batches/"
                    + batch
                    + "/execute?managingMembershipId="
                    + first.membership().getId(),
                "",
                cookie))
        .andExpect(status().isOk());

    for (String name : List.of("가", "나", "다", "라", "마")) {
      assertThat(saved(name)).as(name).containsEntry("managing_membership_id", null);
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT registration_stage FROM property WHERE name = ?", String.class, name))
          .isEqualTo("DRAFT");
    }
    assertThat(memo("가")).endsWith("담당자(원본값): 동명");
    assertThat(memo("라")).endsWith("담당자(원본값): 남의대표");
    assertThat(memo("바")).isNull();
    assertThat(saved("바"))
        .containsEntry("managing_membership_id", owner.membership().getId())
        .containsEntry("sale_price", 500_000_000L);
    assertThat(saved("사")).containsEntry("managing_membership_id", first.membership().getId());
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT l.saved_values->>'managerIssue' FROM import_record_link l"
                    + " JOIN property p ON p.id = l.target_entity_id WHERE l.batch_id = ?"
                    + " ORDER BY p.name COLLATE \"C\"",
                String.class,
                batch))
        .containsExactly(
            "MANAGER_AMBIGUOUS",
            "MANAGER_UNAVAILABLE",
            "MANAGER_UNAVAILABLE",
            "MANAGER_NOT_FOUND",
            "MANAGER_UNAVAILABLE",
            null,
            null);
    assertThat(detail(cookie, batch).get("needsCheck").get("managerUnresolved").asInt())
        .isEqualTo(5);
    JsonNode report = get(cookie, "/api/import-batches/" + batch + "/reconciliation");
    assertThat(report.get("matched").asBoolean()).isFalse();
    JsonNode managers = report.get("managers");
    assertThat(managers.get("sourceRows").asInt()).isEqualTo(6);
    assertThat(managers.get("savedRows").asInt()).isEqualTo(1);
    assertThat(managers.get("unresolvedRows").asInt()).isEqualTo(5);
    assertThat(managers.get("notFoundRows").asInt()).isEqualTo(1);
    assertThat(managers.get("ambiguousRows").asInt()).isEqualTo(1);
    assertThat(managers.get("unavailableRows").asInt()).isEqualTo(3);

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batch + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.notCancelled.length()").value(0));
    assertThat(count("property")).isZero();
  }

  @Test
  void 담당자와_거래를_모두_읽지_못해도_한_메모에_원본_값을_함께_남긴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = ready(cookie, "P1,가,서울 합성로 1,교환,50000,,,없는사람");

    executeBatch(cookie, batch);

    assertThat(memo("가"))
        .isEqualTo("[이전 자료 원본 열]\n거래유형(원본값): 교환\n매매가(만원)(원본값): 50000\n담당자(원본값): 없는사람");
    JsonNode check = detail(cookie, batch).get("needsCheck");
    assertThat(check.get("managerUnresolved").asInt()).isEqualTo(1);
    assertThat(check.get("dealNotSaved").asInt()).isEqualTo(1);
  }

  @Test
  void 처리하는_사이_같은_이름의_직원이_생기면_그_줄은_저장하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var twin = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    rename(agent, "합성직원");
    rename(twin, "다른직원");
    Cookie cookie = cookieOf(owner);
    long batch = ready(cookie, "P1,가,서울 합성로 1,,,,,합성직원", "P2,나,서울 합성로 2,,,,,");
    doAnswer(
            invocation -> {
              Object linked = invocation.callRealMethod();
              CompletableFuture.runAsync(() -> rename(twin, "합성 직원")).join();
              return linked;
            })
        .when(linker)
        .link(anyLong(), anyList());

    executeBatch(cookie, batch);

    assertThat(jdbcTemplate.queryForList("SELECT name FROM property", String.class))
        .containsExactly("나");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_reason FROM import_row_result WHERE result = 'FAILED'",
                String.class))
        .startsWith("MANAGER_AMBIGUOUS(propertyManagerName)");
  }

  @Test
  void 담당자를_확인한_줄을_저장하는_동안에는_같은_이름으로_바꿀_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var twin = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    rename(agent, "합성직원");
    rename(twin, "다른직원");
    Cookie cookie = cookieOf(owner);
    long batch = ready(cookie, "P1,가,서울 합성로 1,,,,,합성직원");
    AtomicBoolean changedBeforeSave = new AtomicBoolean();
    AtomicReference<CompletableFuture<Void>> renaming = new AtomicReference<>();
    PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
    doAnswer(
            invocation -> {
              invocation.callRealMethod();
              CompletableFuture<Void> change =
                  CompletableFuture.runAsync(() -> rename(twin, "합성 직원"));
              renaming.set(change);
              Awaitility.await()
                  .atMost(Duration.ofSeconds(20))
                  .until(() -> change.isDone() || waitingForRename());
              changedBeforeSave.set(change.isDone());
              return null;
            })
        .when(target)
        .requireUnchanged(anyLong(), any());

    executeBatch(cookie, batch);
    renaming.get().join();

    assertThat(changedBeforeSave).isFalse();
    assertThat(saved("가").get("managing_membership_id")).isEqualTo(agent.membership().getId());
  }

  private boolean waitingForRename() {
    return CompletableFuture.supplyAsync(
            () ->
                Boolean.TRUE.equals(
                    jdbcTemplate.queryForObject(
                        "SELECT EXISTS (SELECT FROM pg_stat_activity"
                            + " WHERE wait_event_type = 'Lock'"
                            + " AND query LIKE 'UPDATE app_user SET name%')",
                        Boolean.class)))
        .join();
  }

  @Test
  void 건물명은_매물이_받을_수_있을_때만_연결할_수_있고_매물명과_따로_저장한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch =
        uploadBatch(cookie, "매물.csv", csvWith("매물명,건물명,주소", "가,합성타워,서울 합성로 1"), "PROPERTY");
    String mapping =
        "{\"sourceSystem\":\"양셀\",\"mappings\":["
            + "{\"sourceColumn\":\"매물명\",\"targetField\":\"propertyName\"},"
            + "{\"sourceColumn\":\"건물명\",\"targetField\":\"propertyBuildingName\"},"
            + "{\"sourceColumn\":\"주소\",\"targetField\":\"propertyAddress\"}]}";
    if (!PropertyInputParser.accepts("buildingName")) {
      mockMvc
          .perform(
              jsonPutAs(
                  "/api/import-batches/" + batch + "/mapping",
                  mapping,
                  cookie,
                  batchVersion(batch)))
          .andExpect(status().isBadRequest());
      return;
    }
    confirmMapping(cookie, batch, mapping);
    executeBatch(cookie, batch);
    assertThat(jdbcTemplate.queryForMap("SELECT name, building_name FROM property"))
        .containsEntry("name", "가")
        .containsEntry("building_name", "합성타워");
  }

  @Test
  void 새_항목을_연결하지_않은_기존_양식은_열_값을_메모에_그대로_둔다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch =
        uploadBatch(
            cookie, "매물.csv", csvWith("매물명,주소,거래유형,매매가(억)", "가,서울 합성로 1,매매/전세,5"), "PROPERTY");
    confirmMapping(
        cookie,
        batch,
        "{\"sourceSystem\":\"양셀\",\"mappings\":["
            + "{\"sourceColumn\":\"매물명\",\"targetField\":\"propertyName\"},"
            + "{\"sourceColumn\":\"주소\",\"targetField\":\"propertyAddress\"}]}");

    executeBatch(cookie, batch);

    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    assertThat(jdbcTemplate.queryForObject("SELECT memo FROM property", String.class))
        .contains("거래유형: 매매/전세", "매매가(억): 5");
    assertThat(count("property_offer")).isZero();
    JsonNode report = get(cookie, "/api/import-batches/" + batch + "/reconciliation");
    assertThat(report.get("offers")).isEmpty();
    assertThat(report.get("managers").isNull()).isTrue();
  }
}
