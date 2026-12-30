package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportFollowUpIntegrationTest extends ImportIntegrationTestBase {

  private static final String SESSIONS = "/api/import-sessions";
  private static final String BATCHES = "/api/import-batches/";

  private ResultActions post(Cookie cookie, String url, String body, String key) throws Exception {
    return mockMvc.perform(jsonPostAs(url, body, cookie).header(IdempotentRequests.HEADER, key));
  }

  private static JsonNode json(ResultActions result) throws Exception {
    return AuthFlowSupport.json(result.andReturn());
  }

  private long add(Cookie cookie, long sessionId, byte[] content, String type) throws Exception {
    return json(mockMvc
            .perform(
                multipart("/api/import-batches")
                    .file(
                        new MockMultipartFile(
                            "file", "자료.csv", "application/octet-stream", content))
                    .param("targetType", type)
                    .param("sessionId", String.valueOf(sessionId))
                    .cookie(cookie)
                    .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                    .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
            .andExpect(status().isOk()))
        .get("batchId")
        .longValue();
  }

  @Test
  void 묶음_만들기와_실행은_같은_키로_다시_보내도_한_번만_된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    long id =
        json(post(cookie, SESSIONS, "{\"name\":\"합성\"}", "make-1").andExpect(status().isCreated()))
            .get("sessionId")
            .longValue();
    post(cookie, SESSIONS, "{\"name\":\"합성\"}", "make-1")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.sessionId").value(id))
        .andExpect(jsonPath("$.canAddFiles").value(true));
    assertError(post(cookie, SESSIONS, "{\"name\":\"다름\"}", "make-1"), ErrorCode.INVALID_REQUEST);
    post(agent, SESSIONS, "{\"name\":\"합성\"}", "make-1").andExpect(status().isCreated());
    assertThat(count("import_session")).isEqualTo(2);

    long batchId = add(cookie, id, customerCsv("C-1,가람,,,", "C-2,,,,"), "CUSTOMER");
    confirmMapping(cookie, batchId, CUSTOMER_MAPPING);
    assertThat(detail(cookie, batchId).get("sessionId").longValue()).isEqualTo(id);
    String url = SESSIONS + "/" + id;
    String chosen = sessionFiles(batchId);
    post(cookie, url + "/execute", chosen, "run-1").andExpect(status().isOk());
    post(cookie, url + "/execute", chosen, "run-1")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("IDLE"))
        .andExpect(jsonPath("$.summary.succeededRows").value(1));
    assertError(
        post(cookie, url + "/execute", sessionFiles(batchId), "run-2"),
        ErrorCode.INVALID_TRANSITION);
    String again = sessionFiles(batchId);
    post(cookie, url + "/retry-failed", again, "again-1").andExpect(status().isOk());
    post(cookie, url + "/retry-failed", again, "again-1")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.summary.failedRows").value(1));
    assertThat(count("customer")).isEqualTo(1);
    assertError(post(agent, url + "/execute", chosen, "run-1"), ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 큰_파일_시작도_같은_키면_취소한_뒤에도_새로_만들지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String body =
        "{\"fileName\":\"고객.csv\",\"size\":100,\"sha256\":\"%s\",\"targetType\":\"CUSTOMER\"}"
            .formatted("a".repeat(64));
    long id =
        json(post(cookie, "/api/import-uploads", body, "up-1").andExpect(status().isCreated()))
            .get("uploadId")
            .longValue();
    mockMvc
        .perform(deleteAs("/api/import-uploads/" + id, cookie))
        .andExpect(status().isNoContent());
    post(cookie, "/api/import-uploads", body, "up-1")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.uploadId").value(id))
        .andExpect(jsonPath("$.status").value("CANCELLED"));
    assertThat(count("import_upload")).isEqualTo(1);
    post(cookie, "/api/import-uploads", body, "up-2").andExpect(status().isCreated());
    assertThat(count("import_upload")).isEqualTo(2);
  }

  @Test
  void 앞자리_0은_제안만_하고_사용자가_고친_값을_보내야_저장한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batchId = readyCustomerBatch(cookie, "C-1,가람,1012345678,,", "C-2,나래,101234567,,");
    mockMvc
        .perform(authedGet(BATCHES + batchId + "/preview?page=0&size=25", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rows[0].normalizedValues.customerPhone").value("1012345678"))
        .andExpect(jsonPath("$.rows[0].warnings[0].suggestedValue").value("010-1234-5678"))
        .andExpect(jsonPath("$.rows[1].warnings[0].code").value("PHONE_LEADING_ZERO_MISSING"))
        .andExpect(jsonPath("$.rows[1].warnings[0].suggestedValue").isEmpty());
    executeBatch(cookie, batchId);
    assertThat(count("customer")).isZero();

    JsonNode rows =
        json(mockMvc.perform(authedGet(BATCHES + batchId + "/rows?outcome=FAILED", cookie)))
            .get("rows");
    for (JsonNode field : rows.get(0).get("fields")) {
      boolean phone = field.get("field").asString().equals("customerPhone");
      assertThat(field.get("suggestedValue").isNull()).isEqualTo(!phone);
      if (phone) {
        assertThat(field.get("value").asString()).isEqualTo("1012345678");
      }
    }
    mockMvc
        .perform(
            jsonPutAs(
                BATCHES + batchId + "/rows/2/correction",
                "{\"values\":{\"customerPhone\":\"010-1234-5678\"}}",
                cookie,
                null))
        .andExpect(status().isOk());
    mockMvc
        .perform(jsonPostAs(BATCHES + batchId + "/retry-failed", "", cookie))
        .andExpect(status().isOk());
    assertThat(jdbcTemplate.queryForList("SELECT phone FROM customer", String.class))
        .containsExactly("010-1234-5678");
  }

  @Test
  void 내선은_전화번호와_나누고_원본을_메모에_남긴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batchId = readyCustomerBatch(cookie, "C-1,가람,02-1234-5678 내선 123,,합성 메모");
    mockMvc
        .perform(authedGet(BATCHES + batchId + "/preview?page=0&size=25", cookie))
        .andExpect(jsonPath("$.rows[0].warnings[0].code").value("PHONE_EXTENSION_SEPARATED"))
        .andExpect(jsonPath("$.rows[0].sourceValues.연락처").value("02-1234-5678 내선 123"));
    executeBatch(cookie, batchId);
    assertThat(jdbcTemplate.queryForObject("SELECT phone FROM customer", String.class))
        .isEqualTo("02-1234-5678");
    assertThat(jdbcTemplate.queryForObject("SELECT memo FROM customer", String.class))
        .contains("합성 메모", "02-1234-5678 내선 123");
  }

  @Test
  void 다른_사람이_다시_처리해도_처음_실행과_같은_담당자이고_맡을_수_없으면_누른_사람이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long batchId = readyCustomerBatch(member, "C-1,가람,,,", "C-2,,,,", "C-3,,,,");
    executeBatch(member, batchId);

    for (int row : List.of(3, 4)) {
      mockMvc
          .perform(
              jsonPutAs(
                  BATCHES + batchId + "/rows/" + row + "/correction",
                  "{\"values\":{\"customerName\":\"나래" + row + "\"}}",
                  boss,
                  null))
          .andExpect(status().isOk());
      mockMvc
          .perform(jsonPostAs(BATCHES + batchId + "/retry-failed", "", boss))
          .andExpect(status().isOk());
      jdbcTemplate.update(
          "UPDATE office_membership SET role = 'DEPUTY' WHERE id = ?", agent.membership().getId());
    }
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT managing_membership_id FROM customer ORDER BY id", Long.class))
        .containsExactly(
            agent.membership().getId(), agent.membership().getId(), owner.membership().getId());
  }

  @Test
  void 읽기만_가능한_사무소도_멈출_수_있고_다시_시작은_막는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batchId = readyCustomerBatch(cookie, "C-1,가람,,,");
    forceStatus(batchId, "EXECUTING");
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO', 'SUSPENDED')",
        owner.office().getId());

    mockMvc
        .perform(jsonPostAs(BATCHES + batchId + "/stop", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("FAILED"));
    assertError(
        mockMvc.perform(jsonPostAs(BATCHES + batchId + "/retry-failed", "", cookie)),
        ErrorCode.OFFICE_WRITE_RESTRICTED);
  }

  @Test
  void 묶음의_파일_수를_넘으면_묶음_번호_오류로_구분한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id =
        json(post(cookie, SESSIONS, "{}", "limit-1").andExpect(status().isCreated()))
            .get("sessionId")
            .longValue();
    long batchId = add(cookie, id, customerCsv("C-1,가람,,,"), "CUSTOMER");
    jdbcTemplate.update(
        "INSERT INTO import_batch (office_id, uploaded_by_membership_id, source_system,"
            + " target_type, file_object_key, file_name, status, session_id)"
            + " SELECT office_id, uploaded_by_membership_id, source_system, target_type,"
            + " file_object_key || g, file_name, status, session_id"
            + " FROM import_batch, generate_series(1, 199) g WHERE id = ?",
        batchId);
    mockMvc
        .perform(authedGet(SESSIONS + "/" + id, cookie))
        .andExpect(jsonPath("$.canAddFiles").value(false));
    assertError(
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/import-uploads",
                    "{\"fileName\":\"고객.csv\",\"size\":100,\"sha256\":\""
                        + "b".repeat(64)
                        + "\",\"targetType\":\"CUSTOMER\",\"sessionId\":"
                        + id
                        + "}",
                    cookie))
            .andExpect(jsonPath("$.fieldErrors[0].field").value("sessionId")),
        ErrorCode.IMPORT_LIMIT_EXCEEDED);
  }
}
