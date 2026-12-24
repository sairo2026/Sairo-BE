package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "app.import.preservation-cutover=2999-01-01T00:00:00Z")
class ImportPreservationLegacyIntegrationTest extends ImportIntegrationTestBase {

  private static final String MAPPING =
      "{\"sourceSystem\":\"양셀\",\"mappings\":["
          + "{\"sourceColumn\":\"고객번호\",\"targetField\":\"customerSourceId\"},"
          + "{\"sourceColumn\":\"성명\",\"targetField\":\"customerName\"}]}";

  private static final String MAPPING_WITH_EMAIL =
      "{\"sourceSystem\":\"양셀\",\"mappings\":["
          + "{\"sourceColumn\":\"고객번호\",\"targetField\":\"customerSourceId\"},"
          + "{\"sourceColumn\":\"성명\",\"targetField\":\"customerName\"},"
          + "{\"sourceColumn\":\"이메일\",\"targetField\":\"customerEmail\"}]}";

  @Test
  void 구버전_배치의_실패_행은_연결하지_않았던_열도_고쳐서_재시도할_수_있고_기존_성공_행은_미검증으로_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId =
        uploadBatch(
            cookie,
            "고객.csv",
            csvWith("고객번호,성명,이메일,비고", "C-1,홍길동,,급매", "C-2,김철수,이메일아님,주차"),
            "CUSTOMER");
    confirmMapping(cookie, batchId, MAPPING_WITH_EMAIL);
    executeBatch(cookie, batchId);
    jdbcTemplate.update(
        "DELETE FROM import_mapping_item WHERE source_column = '비고'"
            + " AND mapping_version_id IN (SELECT id FROM import_mapping_version"
            + " WHERE import_batch_id = ?)",
        batchId);
    String base = "/api/import-batches/" + batchId;

    mockMvc
        .perform(
            jsonPutAs(
                base + "/rows/3/correction",
                "{\"values\":{\"customerEmail\":\"fixed@example.com\",\"extra:비고\":\"주차 가능\"}}",
                cookie,
                null))
        .andExpect(status().isOk());
    mockMvc.perform(jsonPostAs(base + "/retry-failed", "", cookie)).andExpect(status().isOk());

    MvcResult result =
        mockMvc
            .perform(authedGet(base + "/preservation", cookie))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode report = AuthFlowSupport.json(result);
    JsonNode note = null;
    for (JsonNode column : report.get("columns")) {
      if (column.get("sourceColumn").asString().equals("비고")) {
        note = column;
      }
    }
    assertThat(note).isNotNull();
    assertThat(note.get("nonEmptyRows").asInt()).isEqualTo(2);
    assertThat(note.get("notPreservedRows").asInt()).isEqualTo(2);
    assertThat(report.get("completeness").asString()).isEqualTo("INCOMPLETE_LEGACY_UNVERIFIED");
  }

  @Test
  void 보존_기능_적용_전에_만든_배치는_행이_모두_성공해도_완료로_표시하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = uploadBatch(cookie, "고객.csv", csvWith("고객번호,성명,비고", "C-1,홍길동,급매"), "CUSTOMER");
    confirmMapping(cookie, batchId, MAPPING);
    executeBatch(cookie, batchId);

    MvcResult result =
        mockMvc
            .perform(authedGet("/api/import-batches/" + batchId + "/preservation", cookie))
            .andExpect(status().isOk())
            .andReturn();
    JsonNode report = AuthFlowSupport.json(result);

    assertThat(report.get("succeededRows").asInt()).isEqualTo(1);
    assertThat(report.get("completeness").asString()).isEqualTo("INCOMPLETE_LEGACY_UNVERIFIED");
  }
}
