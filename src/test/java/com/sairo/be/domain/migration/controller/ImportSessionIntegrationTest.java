package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportSessionRunner;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.RequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportSessionIntegrationTest extends ImportIntegrationTestBase {

  private static final String SESSIONS = "/api/import-sessions";

  @Autowired private ImportSessionRunner runner;

  @Test
  void 보조원으로_바뀐_뒤_다시_허용해도_계약_파일은_묶음과_목록에서_보이지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long session = session(member);
    long visible = add(member, session, customerCsv("A-1,합성자료,,,"), "CUSTOMER");
    confirmMapping(member, visible, CUSTOMER_MAPPING);
    long contract = add(member, session, csvWith("계약번호,거래유형", "K-1,매매"), "CONTRACT");
    long id = agent.membership().getId();
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'DEPUTY', qualification_number = NULL,"
            + " version = version + 1 WHERE id = ?",
        id);
    Cookie boss = cookieOf(owner);
    mockMvc
        .perform(jsonPutAs("/api/import-permissions/" + id, "{\"allowed\":true}", boss, null))
        .andExpect(status().isOk());
    Cookie deputy =
        cookieOf(
            new TestData.Staff(
                agent.user(),
                agent.office(),
                officeMembershipRepository.findById(id).orElseThrow()));

    JsonNode detail = view(deputy, session);
    assertThat(detail.get("summary").get("files").asInt()).isOne();
    assertThat(detail.get("files")).hasSize(1);
    assertThat(detail.get("files").get(0).get("batch").get("batchId").asLong()).isEqualTo(visible);
    mockMvc
        .perform(
            jsonPostAs(
                SESSIONS + "/" + session + "/mapping", "{\"batchId\":" + visible + "}", deputy))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.skipped").isEmpty());
    mockMvc
        .perform(authedGet("/api/import-batches?page=0&size=25", deputy))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].batchId").value(visible));
    assertError(
        mockMvc.perform(authedGet("/api/import-batches/" + contract, deputy)), ErrorCode.FORBIDDEN);
    assertThat(view(boss, session).get("files")).hasSize(2);
  }

  private long session(Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(SESSIONS, "{\"name\":\"합성 묶음\"}", cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("sessionId")
        .longValue();
  }

  private static RequestBuilder addRequest(
      Cookie cookie, long sessionId, byte[] content, String type) {
    return addRequest(cookie, sessionId, "자료.csv", content, type);
  }

  private static RequestBuilder addRequest(
      Cookie cookie, long sessionId, String fileName, byte[] content, String type) {
    return multipart("/api/import-batches")
        .file(new MockMultipartFile("file", fileName, "application/octet-stream", content))
        .param("targetType", type)
        .param("sessionId", String.valueOf(sessionId))
        .cookie(cookie)
        .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
  }

  private long add(Cookie cookie, long sessionId, byte[] content, String type) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(addRequest(cookie, sessionId, content, type))
                .andExpect(status().isOk())
                .andReturn())
        .get("batchId")
        .longValue();
  }

  private JsonNode view(Cookie cookie, long sessionId) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet(SESSIONS + "/" + sessionId, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  @Test
  void 여러_파일의_열_연결을_한_번에_적용하고_차례대로_실행한_뒤_실패한_줄만_다시_처리한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long properties = add(cookie, id, propertyCsv("P1,첫째,서울 합성로 1,101호,,,,"), "PROPERTY");
    long first = add(cookie, id, customerCsv("C-1,가람,,,"), "CUSTOMER");
    long second = add(cookie, id, customerCsv("C-2,나래,,,", "C-3,,,,"), "CUSTOMER");
    long different = add(cookie, id, csvWith("고객번호,성명", "C-9,다온"), "CUSTOMER");
    confirmMapping(cookie, first, CUSTOMER_MAPPING);

    mockMvc
        .perform(
            jsonPostAs(SESSIONS + "/" + id + "/mapping", "{\"batchId\":" + first + "}", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.applied", contains((int) second)))
        .andExpect(jsonPath("$.skipped[0].batchId").value(properties))
        .andExpect(jsonPath("$.skipped[0].reason").value("TYPE_MISMATCH"))
        .andExpect(jsonPath("$.skipped[1].batchId").value(different))
        .andExpect(jsonPath("$.skipped[1].reason").value("HEADER_MISMATCH"));
    confirmMapping(cookie, properties, PROPERTY_MAPPING);
    assertThat(view(cookie, id).get("summary").get("ready").asInt()).isEqualTo(3);

    mockMvc
        .perform(
            jsonPostAs(
                SESSIONS + "/" + id + "/execute", sessionFiles(first, second, properties), cookie))
        .andExpect(status().isOk());

    JsonNode done = view(cookie, id);
    assertThat(done.get("status").asString()).isEqualTo("IDLE");
    assertThat(done.get("stoppedReason").isNull()).isTrue();
    assertThat(done.get("summary").get("completed").asInt()).isEqualTo(3);
    assertThat(done.get("summary").get("waitingMapping").asInt()).isEqualTo(1);
    assertThat(done.get("summary").get("succeededRows").asInt()).isEqualTo(3);
    assertThat(done.get("summary").get("failedRows").asInt()).isEqualTo(1);
    assertThat(done.get("files").get(0).get("sourceSystem").asString()).isEqualTo("양셀");
    assertThat(done.get("files").get(3).get("sourceSystem").isNull()).isTrue();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT id FROM import_batch WHERE executed_at IS NOT NULL ORDER BY executed_at,"
                    + " id",
                Long.class))
        .containsExactly(first, second, properties);

    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-batches/" + second + "/rows/3/correction",
                "{\"values\":{\"customerName\":\"다솜\"}}",
                cookie,
                null))
        .andExpect(status().isOk());
    mockMvc
        .perform(jsonPostAs(SESSIONS + "/" + id + "/retry-failed", sessionFiles(second), cookie))
        .andExpect(status().isOk());
    assertThat(count("customer")).isEqualTo(3);
    assertThat(view(cookie, id).get("summary").get("failedRows").asInt()).isZero();
    assertError(
        mockMvc.perform(
            jsonPostAs(SESSIONS + "/" + id + "/retry-failed", sessionFiles(second), cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(deleteAs(SESSIONS + "/" + id + "/files/" + first, cookie)),
        ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(deleteAs(SESSIONS + "/" + id + "/files/" + different, cookie))
        .andExpect(status().isNoContent());
    assertThat(view(cookie, id).get("files")).hasSize(3);
    assertThat(batchStatus(different)).isEqualTo("UPLOADED");
  }

  @Test
  void 고칠_수_없는_실패만_남아도_다시_처리는_한_번씩만_돌고_끝난다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long batchId = add(cookie, id, customerCsv("C-1,,,,"), "CUSTOMER");
    confirmMapping(cookie, batchId, CUSTOMER_MAPPING);
    mockMvc
        .perform(jsonPostAs(SESSIONS + "/" + id + "/execute", sessionFiles(batchId), cookie))
        .andExpect(status().isOk());
    assertThat(batchStatus(batchId)).isEqualTo("FAILED");
    mockMvc
        .perform(jsonPostAs(SESSIONS + "/" + id + "/retry-failed", sessionFiles(batchId), cookie))
        .andExpect(status().isOk());
    assertThat(view(cookie, id).get("status").asString()).isEqualTo("IDLE");
    assertThat(batchStatus(batchId)).isEqualTo("FAILED");
  }

  @Test
  void 자리가_없으면_기다렸다가_이어_실행하고_권한이_회수되면_멈춘다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long busyA = readyCustomerBatch(boss, "B-1,가람,,,");
    long busyB = readyCustomerBatch(boss, "B-2,나래,,,");
    forceStatus(busyA, "EXECUTING");
    forceStatus(busyB, "EXECUTING");
    long id = session(member);
    long first = add(member, id, customerCsv("C-1,다온,,,"), "CUSTOMER");
    confirmMapping(member, first, CUSTOMER_MAPPING);

    mockMvc
        .perform(jsonPostAs(SESSIONS + "/" + id + "/execute", sessionFiles(first), member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RUNNING"));
    assertThat(view(member, id).get("status").asString()).isEqualTo("RUNNING");
    assertThat(batchStatus(first)).isEqualTo("MAPPING");
    assertError(
        mockMvc.perform(jsonPostAs(SESSIONS + "/" + id + "/execute", sessionFiles(first), member)),
        ErrorCode.INVALID_TRANSITION);

    forceStatus(busyA, "COMPLETED");
    runner.advanceAll(List.of(id));
    assertThat(batchStatus(first)).isEqualTo("COMPLETED");
    assertThat(view(member, id).get("status").asString()).isEqualTo("IDLE");

    long second = add(member, id, customerCsv("C-2,라온,,,"), "CUSTOMER");
    confirmMapping(member, second, CUSTOMER_MAPPING);
    forceStatus(busyA, "EXECUTING");
    mockMvc
        .perform(jsonPostAs(SESSIONS + "/" + id + "/execute", sessionFiles(second), member))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + agent.membership().getId(),
                "{\"allowed\":false}",
                boss,
                null))
        .andExpect(status().isOk());
    forceStatus(busyA, "COMPLETED");
    runner.advanceAll(List.of(id));

    assertThat(batchStatus(second)).isEqualTo("MAPPING");
    JsonNode stopped = view(boss, id);
    assertThat(stopped.get("status").asString()).isEqualTo("IDLE");
    assertThat(stopped.get("stoppedReason").asString()).isEqualTo("PERMISSION_REVOKED");
    assertThat(stopped.get("stoppedBatchId").longValue()).isEqualTo(second);
    assertError(mockMvc.perform(authedGet(SESSIONS + "/" + id, member)), ErrorCode.FORBIDDEN);
  }

  @Test
  void 직원은_자기_묶음만_보고_다른_사무소_묶음에는_올릴_수_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    Cookie stranger = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long bossSession = session(boss);
    long memberSession = session(member);

    mockMvc
        .perform(authedGet(SESSIONS, member))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].sessionId").value(memberSession))
        .andExpect(jsonPath("$.items[0].files").doesNotExist())
        .andExpect(jsonPath("$.hasNext").value(false));
    mockMvc.perform(authedGet(SESSIONS, boss)).andExpect(jsonPath("$.items.length()").value(2));
    mockMvc
        .perform(authedGet("/api/import-batches", member))
        .andExpect(jsonPath("$.sessions").value(true));
    for (Cookie other : List.of(member, stranger)) {
      assertError(
          mockMvc.perform(authedGet(SESSIONS + "/" + bossSession, other)),
          ErrorCode.RESOURCE_NOT_FOUND);
      assertError(
          mockMvc.perform(addRequest(other, bossSession, customerCsv("C-1,가람,,,"), "CUSTOMER")),
          ErrorCode.RESOURCE_NOT_FOUND);
      assertError(
          mockMvc.perform(
              jsonPostAs(
                  SESSIONS + "/" + bossSession + "/execute",
                  "{\"files\":[{\"batchId\":1,\"version\":1}]}",
                  other)),
          ErrorCode.RESOURCE_NOT_FOUND);
    }
    assertThat(count("import_batch")).isZero();
    assertError(
        mockMvc.perform(jsonPostAs(SESSIONS + "/" + bossSession + "/execute", "", boss)),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 시트를_바꾼_뒤_다시_확정하지_않은_열_연결은_다른_파일에_옮기지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    List<Object> header = row("고객번호", "성명", "연락처", "이메일", "메모");
    List<Object> swapped = row("고객번호", "연락처", "성명", "이메일", "메모");
    byte[] content =
        xlsx(
            sheets(
                "처음", List.of(header, row("C-1", "가람", "", "", "")),
                "다음", List.of(swapped, row("C-2", "", "나래", "", ""))));
    long source =
        AuthFlowSupport.json(
                mockMvc
                    .perform(addRequest(cookie, id, "자료.xlsx", content, "CUSTOMER"))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("batchId")
            .longValue();
    long target = add(cookie, id, csvWith("고객번호,연락처,성명,이메일,메모", "C-3,,다온,,"), "CUSTOMER");
    confirmMapping(cookie, source, CUSTOMER_MAPPING);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-batches/" + source + "/sheet",
                "{\"sheetName\":\"다음\"}",
                cookie,
                batchVersion(source)))
        .andExpect(status().isOk());

    assertError(
        mockMvc.perform(
            jsonPostAs(SESSIONS + "/" + id + "/mapping", "{\"batchId\":" + source + "}", cookie)),
        ErrorCode.INVALID_TRANSITION);

    assertThat(batchStatus(target)).isEqualTo("UPLOADED");
  }

  @Test
  void 실행_중인_파일의_진행_건수도_묶음_합계에_보인다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = session(cookie);
    long batchId = add(cookie, id, customerCsv("C-1,가람,,,", "C-2,나래,,,"), "CUSTOMER");
    confirmMapping(cookie, batchId, CUSTOMER_MAPPING);
    forceStatus(batchId, "EXECUTING");
    jdbcTemplate.update(
        "INSERT INTO import_row_result (batch_id, office_id, source_row_number, result)"
            + " VALUES (?, ?, 2, 'SUCCEEDED')",
        batchId,
        owner.office().getId());

    JsonNode running = view(cookie, id);

    assertThat(running.get("files").get(0).get("batch").get("succeededCount").asInt()).isEqualTo(1);
    assertThat(running.get("summary").get("succeededRows").asInt()).isEqualTo(1);
    mockMvc
        .perform(authedGet(SESSIONS, cookie))
        .andExpect(jsonPath("$.items[0].summary.succeededRows").value(1));
  }

  @Test
  void 이어_처리하는_설정이_꺼져_있으면_새_주소와_새_필드를_내지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = session(cookie);
    long file = add(cookie, id, customerCsv("C-1,가람,,,"), "CUSTOMER");
    confirmMapping(cookie, file, CUSTOMER_MAPPING);

    JsonNode view = view(cookie, id);
    assertThat(view.has("canAddToRun")).isFalse();
    assertThat(view.has("skippedFiles")).isFalse();
    assertError(
        mockMvc.perform(
            jsonPostAs(
                SESSIONS + "/" + id + "/run-files",
                "{\"runGeneration\":0," + sessionFiles(file).substring(1),
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 쓰기가_막히면_다음_파일을_시작하지_않고_이유를_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long busyA = readyCustomerBatch(cookie, "B-1,가람,,,");
    long busyB = readyCustomerBatch(cookie, "B-2,나래,,,");
    forceStatus(busyA, "EXECUTING");
    forceStatus(busyB, "EXECUTING");
    long id = session(cookie);
    long waiting = add(cookie, id, customerCsv("C-1,다온,,,"), "CUSTOMER");
    confirmMapping(cookie, waiting, CUSTOMER_MAPPING);
    mockMvc
        .perform(jsonPostAs(SESSIONS + "/" + id + "/execute", sessionFiles(waiting), cookie))
        .andExpect(status().isOk());
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO', 'SUSPENDED')",
        owner.office().getId());
    forceStatus(busyA, "COMPLETED");

    runner.advanceAll(List.of(id));

    assertThat(batchStatus(waiting)).isEqualTo("MAPPING");
    JsonNode stopped = view(cookie, id);
    assertThat(stopped.get("status").asString()).isEqualTo("IDLE");
    assertThat(stopped.get("stoppedReason").asString()).isEqualTo("OFFICE_WRITE_RESTRICTED");
  }

  @Test
  void 대표도_직원의_가져오기_묶음에는_자기_파일을_섞지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    long id = session(member);
    assertError(
        mockMvc.perform(addRequest(boss, id, customerCsv("C-1,가람,,,"), "CUSTOMER")),
        ErrorCode.FORBIDDEN);
    assertThat(count("import_batch")).isZero();
  }
}
