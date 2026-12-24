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
