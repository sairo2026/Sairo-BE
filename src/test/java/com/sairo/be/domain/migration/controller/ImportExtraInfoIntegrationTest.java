package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "app.import.preservation-cutover=1970-01-01T00:00:00Z")
class ImportExtraInfoIntegrationTest extends ImportIntegrationTestBase {

  private static final String HEADER = "고객번호,성명,연락처,급매,비고,주민등록번호,빈열";
  private static final String PARTIAL_MAPPING =
      "{\"sourceSystem\":\"양셀\",\"mappings\":["
          + "{\"sourceColumn\":\"고객번호\",\"targetField\":\"customerSourceId\"},"
          + "{\"sourceColumn\":\"성명\",\"targetField\":\"customerName\"},"
          + "{\"sourceColumn\":\"연락처\",\"targetField\":\"customerPhone\"}]}";

  private long upload(Cookie cookie, String... rows) throws Exception {
    return uploadBatch(cookie, "고객.csv", csvWith(HEADER, rows), "CUSTOMER");
  }

  private JsonNode get(Cookie cookie, String url) throws Exception {
    MvcResult result =
        mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn();
    return AuthFlowSupport.json(result);
  }

  @Test
  void 연결하지_않은_열은_서버가_자동으로_보존하고_저장_제한_열과_빈_열은_제외한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = upload(cookie, "C-1,홍길동,01012345678,예,집주인과 협의 필요,,");

    JsonNode before = get(cookie, "/api/import-batches/" + batchId + "/mapping-suggestion");
    assertThat(before.get("capabilities").get("extraInfo").asBoolean()).isTrue();
    assertThat(before.get("capabilities").get("excludeReasons").size()).isEqualTo(4);

    confirmMapping(cookie, batchId, PARTIAL_MAPPING);

    List<Map<String, Object>> items =
        jdbcTemplate.queryForList(
            "SELECT source_column, target_field FROM import_mapping_item ORDER BY id");
    assertThat(items)
        .contains(
            Map.of("source_column", "급매", "target_field", "EXTRA_INFO"),
            Map.of("source_column", "비고", "target_field", "EXTRA_INFO"),
            Map.of("source_column", "주민등록번호", "target_field", "EXCLUDED:SENSITIVE"),
            Map.of("source_column", "빈열", "target_field", "EXCLUDED:EMPTY"));

    JsonNode suggestion = get(cookie, "/api/import-batches/" + batchId + "/mapping-suggestion");
    assertThat(suggestion.get("sourceColumns").get(3).get("disposition").asString())
        .isEqualTo("EXTRA_INFO");
    assertThat(suggestion.get("sourceColumns").get(5).get("excludedReason").asString())
        .isEqualTo("SENSITIVE");
  }

  @Test
  void 실행하면_원본_열_이름과_값이_메모에_남고_대사표가_보존_건수를_보여준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = upload(cookie, "C-1,홍길동,01012345678,예,집주인과 협의 필요,,", "C-2,김철수,,아니오,,,");
    confirmMapping(cookie, batchId, PARTIAL_MAPPING);

    JsonNode beforeRun = get(cookie, "/api/import-batches/" + batchId + "/preservation");
    assertThat(column(beforeRun, "급매").get("disposition").asString()).isEqualTo("EXTRA_INFO");
    assertThat(beforeRun.get("executed").asBoolean()).isFalse();
    assertThat(beforeRun.get("completeness").asString()).isEqualTo("NOT_EXECUTED");

    executeBatch(cookie, batchId);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT memo FROM customer WHERE name = '홍길동'", String.class))
        .isEqualTo("[이전 자료 원본 열]\n급매: 예\n비고: 집주인과 협의 필요");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT memo FROM customer WHERE name = '김철수'", String.class))
        .isEqualTo("[이전 자료 원본 열]\n급매: 아니오");

    JsonNode report = get(cookie, "/api/import-batches/" + batchId + "/preservation");
    assertThat(report.get("executed").asBoolean()).isTrue();
    assertThat(report.get("totalRows").asInt()).isEqualTo(2);
    assertThat(report.get("succeededRows").asInt()).isEqualTo(2);
    assertThat(report.get("completeness").asString()).isEqualTo("COMPLETE");
    JsonNode urgent = column(report, "급매");
    assertThat(urgent.get("disposition").asString()).isEqualTo("EXTRA_INFO");
    assertThat(urgent.get("nonEmptyRows").asInt()).isEqualTo(2);
    assertThat(urgent.get("preservedRows").asInt()).isEqualTo(2);
    JsonNode note = column(report, "비고");
    assertThat(note.get("nonEmptyRows").asInt()).isEqualTo(1);
    assertThat(note.get("preservedRows").asInt()).isEqualTo(1);
    assertThat(column(report, "연락처").get("disposition").asString()).isEqualTo("MAPPED");
  }

  @Test
  void 저장_제한_열의_값이_있으면_제외로_보고하고_전체_완료로_표시하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = upload(cookie, "C-1,홍길동,01012345678,예,메모,900101-1234567,");
    confirmMapping(cookie, batchId, PARTIAL_MAPPING);
    executeBatch(cookie, batchId);

    JsonNode report = get(cookie, "/api/import-batches/" + batchId + "/preservation");

    assertThat(report.get("completeness").asString()).isEqualTo("COMPLETE_WITH_EXCLUDED_COLUMNS");
    JsonNode excluded = column(report, "주민등록번호");
    assertThat(excluded.get("disposition").asString()).isEqualTo("EXCLUDED");
    assertThat(excluded.get("excludedReason").asString()).isEqualTo("SENSITIVE");
    assertThat(excluded.get("notPreservedRows").asInt()).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT memo FROM customer WHERE name = '홍길동'", String.class))
        .doesNotContain("900101");
  }

  @Test
  void 저장_제한_열을_보존으로_지정하거나_알_수_없는_제외_사유를_보내면_400이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = upload(cookie, "C-1,홍길동,01012345678,예,메모,,");
    String url = "/api/import-batches/" + batchId + "/mapping";
    long version = batchVersion(batchId);

    mockMvc
        .perform(
            jsonPutAs(
                url,
                "{\"sourceSystem\":\"a\",\"mappings\":["
                    + "{\"sourceColumn\":\"성명\",\"targetField\":\"customerName\"},"
                    + "{\"sourceColumn\":\"주민등록번호\",\"targetField\":\"EXTRA_INFO\"}]}",
                cookie,
                version))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.fieldErrors[0].field").value("mappings[].targetField"));
    mockMvc
        .perform(
            jsonPutAs(
                url,
                "{\"sourceSystem\":\"a\",\"mappings\":["
                    + "{\"sourceColumn\":\"성명\",\"targetField\":\"customerName\"},"
                    + "{\"sourceColumn\":\"비고\",\"targetField\":\"EXCLUDED:UNKNOWN\"}]}",
                cookie,
                version))
        .andExpect(status().isBadRequest());
  }

  @Test
  void 여러_열을_고객_메모에_연결하면_열_이름과_함께_모두_저장한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = upload(cookie, "C-1,홍길동,01012345678,예,둘째 메모,,");
    confirmMapping(
        cookie,
        batchId,
        "{\"sourceSystem\":\"양셀\",\"mappings\":["
            + "{\"sourceColumn\":\"성명\",\"targetField\":\"customerName\"},"
            + "{\"sourceColumn\":\"급매\",\"targetField\":\"customerMemo\"},"
            + "{\"sourceColumn\":\"비고\",\"targetField\":\"customerMemo\"}]}");
    executeBatch(cookie, batchId);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT memo FROM customer WHERE name = '홍길동'", String.class))
        .startsWith("급매: 예\n비고: 둘째 메모")
        .contains("[이전 자료 원본 열]")
        .contains("고객번호: C-1")
        .contains("연락처: 01012345678");
  }

  @Test
  void 추가_정보_열에서_실패한_줄은_열_단위로_고쳐_다시_이전하면_고친_값이_메모에_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = upload(cookie, "C-1,홍길동,01012345678,예,<b>급히</b>,,");
    confirmMapping(cookie, batchId, PARTIAL_MAPPING);
    executeBatch(cookie, batchId);
    String base = "/api/import-batches/" + batchId;

    assertThat(count("customer")).isZero();
    JsonNode rows = get(cookie, base + "/rows?outcome=FAILED");
    boolean listed = false;
    for (JsonNode field : rows.get("rows").get(0).get("fields")) {
      if (field.get("field").asString().equals("extra:비고")) {
        listed = true;
      }
    }
    assertThat(listed).isTrue();

    mockMvc
        .perform(
            jsonPutAs(
                base + "/rows/2/correction", "{\"values\":{\"extra:없는열\":\"x\"}}", cookie, null))
        .andExpect(status().isBadRequest());
    mockMvc
        .perform(
            jsonPutAs(
                base + "/rows/2/correction",
                "{\"values\":{\"extra:비고\":\"900101-1234567\"}}",
                cookie,
                null))
        .andExpect(status().isBadRequest());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_row_result WHERE batch_id = ? AND corrected_values IS NOT NULL",
                Long.class,
                batchId))
        .isZero();
    mockMvc
        .perform(
            jsonPutAs(
                base + "/rows/2/correction", "{\"values\":{\"extra:비고\":\"급히 처리\"}}", cookie, null))
        .andExpect(status().isOk());
    mockMvc.perform(jsonPostAs(base + "/retry-failed", "", cookie)).andExpect(status().isOk());

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT memo FROM customer WHERE name = '홍길동'", String.class))
        .contains("비고: 급히 처리")
        .contains("급매: 예");
    JsonNode report = get(cookie, base + "/preservation");
    assertThat(report.get("completeness").asString()).isEqualTo("COMPLETE");
    assertThat(column(report, "비고").get("preservedRows").asInt()).isEqualTo(1);
  }

  private static JsonNode column(JsonNode report, String name) {
    for (JsonNode column : report.get("columns")) {
      if (column.get("sourceColumn").asString().equals(name)) {
        return column;
      }
    }
    throw new AssertionError(name + " 열이 대사표에 없다");
  }
}
