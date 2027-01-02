package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.migration.session-max-files=250")
class ImportSessionLimitIntegrationTest extends ImportIntegrationTestBase {

  private static final String SESSIONS = "/api/import-sessions";

  @Test
  void 확인이_필요한_줄은_처리_중이거나_되돌린_파일을_빼고_50개씩_나눠_센다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = session(cookie);
    fill(owner, id, 52);
    List<Long> files =
        jdbcTemplate.queryForList(
            "SELECT id FROM import_batch WHERE session_id = ? ORDER BY id", Long.class, id);
    mark(owner, files.get(0), "{\"managerIssue\":\"MANAGER_NOT_FOUND\"}", 2);
    mark(owner, files.get(0), "{\"managerIssue\":\"MANAGER_AMBIGUOUS\",\"dealIssue\":\"X\"}", 1);
    mark(owner, files.get(0), "{\"dealType\":\"SALE\"}", 1);
    mark(owner, files.get(1), "{\"dealIssue\":\"X\"}", 1);
    forceStatus(files.get(1), "EXECUTING");
    mark(owner, files.get(2), "{\"dealIssue\":\"X\"}", 1);
    forceStatus(files.get(2), "CANCELLED");
    mark(owner, files.get(51), "{\"customerIssue\":\"CUSTOMER_LINK_REQUIRED\"}", 3);
    mark(owner, files.get(51), "{\"customerIssue\":\"CUSTOMER_NOT_LINKED\"}", 1);

    String url = SESSIONS + "/" + id + "/needs-check";
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.files.length()").value(1))
        .andExpect(jsonPath("$.files[0].batchId").value(files.get(0)))
        .andExpect(jsonPath("$.files[0].managerUnresolved").value(3))
        .andExpect(jsonPath("$.files[0].dealNotSaved").value(1))
        .andExpect(jsonPath("$.files[0].customerLinkRequired").value(0))
        .andExpect(jsonPath("$.nextFileAfter").value(files.get(49)));
    mockMvc
        .perform(authedGet(url + "?fileAfter=" + files.get(49), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.files.length()").value(1))
        .andExpect(jsonPath("$.files[0].batchId").value(files.get(51)))
        .andExpect(jsonPath("$.files[0].customerLinkRequired").value(3))
        .andExpect(jsonPath("$.files[0].customerNameOnly").value(1))
        .andExpect(jsonPath("$.nextFileAfter").doesNotExist());
    assertError(
        mockMvc.perform(authedGet(url + "?fileAfter=-1", cookie)), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(authedGet(url, cookieOf(newStaff(OfficeMembershipRole.OWNER)))),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  private void mark(TestData.Staff owner, long batchId, String saved, int count) {
    jdbcTemplate.update(
        "INSERT INTO import_record_link (batch_id, office_id, source_system, source_type,"
            + " source_id, target_entity_type, target_entity_id, created_at, saved_values)"
            + " SELECT ?, ?, '합성', 'CUSTOMER', gen_random_uuid()::text, 'CUSTOMER',"
            + " nextval('import_record_link_id_seq'), now(), CAST(? AS jsonb)"
            + " FROM generate_series(1, ?)",
        batchId,
        owner.office().getId(),
        saved,
        count);
  }

  @Test
  void 묶음의_파일은_200개씩_나눠_읽고_합계는_전체를_보여_준다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = session(cookie);
    fill(owner, id, 200);
    assertThat(view(cookie, id, null).has("nextFileAfter")).isFalse();
    fill(owner, id, 5);

    JsonNode first = view(cookie, id, null);
    assertThat(first.get("files")).hasSize(200);
    assertThat(first.get("summary").get("files").asInt()).isEqualTo(205);
    assertThat(first.get("sessionMaxFiles").asInt()).isEqualTo(250);
    JsonNode second = view(cookie, id, first.get("nextFileAfter").longValue());
    assertThat(second.get("files")).hasSize(5);
    assertThat(second.get("summary").get("files").asInt()).isEqualTo(205);
    assertThat(second.has("nextFileAfter")).isFalse();
    List<Long> read = new ArrayList<>(files(first));
    read.addAll(files(second));
    assertThat(read)
        .containsExactlyElementsOf(
            jdbcTemplate.queryForList(
                "SELECT id FROM import_batch WHERE session_id = ? ORDER BY id", Long.class, id));

    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessionMaxFiles").value(250));
    assertError(
        mockMvc.perform(authedGet(SESSIONS + "/" + id + "?fileAfter=-1", cookie)),
        ErrorCode.INVALID_REQUEST);
  }

  @Test
  void 보조원이_나눠_읽어도_계약_파일은_빠진다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + deputy.membership().getId(),
                "{\"allowed\":true}",
                cookieOf(owner),
                null))
        .andExpect(status().isOk());
    Cookie cookie = cookieOf(deputy);
    long id = session(cookie);
    fill(deputy, id, 203);
    jdbcTemplate.update(
        "UPDATE import_batch SET target_type = 'CONTRACT' WHERE id IN"
            + " (SELECT id FROM import_batch WHERE session_id = ? ORDER BY id LIMIT 2)",
        id);

    JsonNode first = view(cookie, id, null);
    assertThat(first.get("files")).hasSize(200);
    JsonNode second = view(cookie, id, first.get("nextFileAfter").longValue());
    assertThat(second.get("files")).hasSize(1);
    assertThat(first.toString() + second).doesNotContain("CONTRACT");
  }

  @Test
  void 정한_수까지_넣고_한_번에_실행할_수_있다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long id = session(cookie);
    fill(owner, id, 249);
    assertThat(view(cookie, id, null).get("canAddFiles").asBoolean()).isTrue();
    upload(cookie, id).andExpect(status().isOk());
    assertThat(view(cookie, id, null).get("canAddFiles").asBoolean()).isFalse();
    assertError(upload(cookie, id), ErrorCode.IMPORT_LIMIT_EXCEEDED);

    assertError(execute(cookie, id, 250), ErrorCode.INVALID_TRANSITION);
    fill(owner, id, 1);
    assertError(execute(cookie, id, 251), ErrorCode.INVALID_REQUEST);
  }

  private ResultActions execute(Cookie cookie, long id, int files) throws Exception {
    String body =
        jdbcTemplate
            .query(
                "SELECT id, version FROM import_batch WHERE session_id = ? ORDER BY id LIMIT ?",
                (rs, row) ->
                    "{\"batchId\":%d,\"version\":%d}".formatted(rs.getLong(1), rs.getLong(2)),
                id,
                files)
            .stream()
            .collect(Collectors.joining(",", "{\"files\":[", "]}"));
    return mockMvc.perform(jsonPostAs(SESSIONS + "/" + id + "/execute", body, cookie));
  }

  private void fill(TestData.Staff staff, long session, int files) {
    jdbcTemplate.update(
        "INSERT INTO import_batch (office_id, uploaded_by_membership_id, source_system,"
            + " target_type, file_object_key, file_name, status, session_id)"
            + " SELECT ?, ?, '합성', 'CUSTOMER', 'k' || ? || '-' || gen_random_uuid(), 'f.csv',"
            + " 'UPLOADED', ? FROM generate_series(1, ?)",
        staff.office().getId(),
        staff.membership().getId(),
        session,
        session,
        files);
  }

  private static List<Long> files(JsonNode view) {
    List<Long> ids = new ArrayList<>();
    view.get("files").forEach(file -> ids.add(file.get("batch").get("batchId").longValue()));
    return ids;
  }

  private long session(Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(SESSIONS, "{}", cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("sessionId")
        .longValue();
  }

  private ResultActions upload(Cookie cookie, long session) throws Exception {
    return mockMvc.perform(
        multipart("/api/import-batches")
            .file(
                new MockMultipartFile(
                    "file", "자료.csv", "application/octet-stream", customerCsv("C-1,가람,,,")))
            .param("targetType", "CUSTOMER")
            .param("sessionId", String.valueOf(session))
            .cookie(cookie)
            .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
            .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE));
  }

  private JsonNode view(Cookie cookie, long id, Long after) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(
                authedGet(
                    SESSIONS + "/" + id + (after == null ? "" : "?fileAfter=" + after), cookie))
            .andExpect(status().isOk())
            .andReturn());
  }
}
