package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.service.ImportLargeUploadPolicy;
import com.sairo.be.domain.migration.service.ImportLargeUploadService;
import com.sairo.be.domain.migration.service.ImportPermissions;
import com.sairo.be.domain.migration.service.ImportUploadScheduler;
import com.sairo.be.domain.migration.service.ImportUploadSplitter;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportLargeUploadIntegrationTest extends ImportIntegrationTestBase {

  private static final String UPLOADS = "/api/import-uploads";
  private static final int PART = ImportLargeUploadPolicy.PART_BYTES;

  @Autowired private ImportUploadRepository uploads;
  @Autowired private ImportUploadSplitter splitter;
  @Autowired private ImportLargeUploadService service;
  @Autowired private ImportPermissions permissions;
  @MockitoSpyBean private InMemoryObjectStorage storage;

  @Test
  void 조각을_합치다_권한이_회수되면_시트와_합계가_등록되지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    byte[] content = customerCsv("S-1,합성자료,,,");
    long id = started(member, content).get("uploadId").longValue();
    mockMvc.perform(part(member, id, 0, content)).andExpect(status().isNoContent());
    doAnswer(
            invocation -> {
              Object received = invocation.callRealMethod();
              permissions.set(owner.principal(), agent.membership().getId(), false);
              return received;
            })
        .when(storage)
        .find(anyString());

    mockMvc
        .perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "", member))
        .andExpect(status().isOk());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_code = 'PERMISSION_REVOKED' AND total_rows IS NULL"
                    + " AND total_files IS NULL AND selected_sheet_name IS NULL"
                    + " FROM import_upload WHERE id = ?",
                Boolean.class,
                id))
        .isTrue();
    assertThat(count("import_batch")).isZero();
  }

  @Test
  void 분할_파일을_저장하는_동안_회수하면_새_임시_파일만_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long previous = readyCustomerBatch(member, "A-1,합성기존,,,");
    byte[] content = customerCsv("S-1,합성신규,,,");
    long id = started(member, content).get("uploadId").longValue();
    mockMvc.perform(part(member, id, 0, content)).andExpect(status().isNoContent());
    AtomicReference<String> staged = new AtomicReference<>();
    doAnswer(
            invocation -> {
              invocation.callRealMethod();
              staged.set(invocation.getArgument(0, String.class));
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              permissions.set(owner.principal(), agent.membership().getId(), false);
              return null;
            })
        .when(storage)
        .put(anyString(), any(), anyString());

    mockMvc
        .perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "", member))
        .andExpect(status().isOk());
    assertThat(staged.get()).isNotBlank();
    assertThat(storage.find(staged.get())).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_code FROM import_upload WHERE id = ?", String.class, id))
        .isEqualTo("PERMISSION_REVOKED");
    assertThat(count("import_batch")).isOne();
    mockMvc
        .perform(authedGet("/api/import-batches/" + previous + "/preview", cookieOf(owner)))
        .andExpect(status().isOk());
  }

  @Test
  void 나누다_임시_파일을_읽지_못하면_조각을_두고_다시_나눈다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("S-1,합성자료,,,");
    long id = started(cookie, content).get("uploadId").longValue();
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());
    doAnswer(
            invocation -> {
              Object received = invocation.callRealMethod();
              deleteTemporaryFiles();
              return received;
            })
        .when(storage)
        .find(anyString());

    JsonNode failed = complete(cookie, id);
    assertThat(failed.get("status").asString()).isEqualTo("FAILED");
    assertThat(failed.get("failureCode").asString()).isEqualTo("INTERNAL_ERROR");
    assertThat(failed.get("retryable").asBoolean()).isTrue();
    assertThat(count("import_upload_part")).isOne();

    reset(storage);
    assertThat(complete(cookie, id).get("status").asString()).isEqualTo("COMPLETED");
    assertThat(count("import_batch")).isOne();
  }

  private static void deleteTemporaryFiles() throws IOException {
    String prefix = "sairo-import-" + ProcessHandle.current().pid() + "-";
    Path directory = Path.of(System.getProperty("java.io.tmpdir"));
    try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, prefix + "*.part")) {
      for (Path file : files) {
        Files.deleteIfExists(file);
      }
    }
  }

  @Test
  void 등록한_줄이나_파일_수가_잰_값과_다르면_완료하지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (String total : List.of("total_rows", "total_files")) {
      byte[] content = customerCsv("S-1," + total + ",,,");
      long id = started(cookie, content).get("uploadId").longValue();
      mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());
      doAnswer(
              invocation -> {
                jdbcTemplate.update(
                    "UPDATE import_upload SET " + total + " = " + total + " + 1 WHERE id = ?", id);
                return invocation.callRealMethod();
              })
          .when(storage)
          .put(anyString(), any(), anyString());

      JsonNode result = complete(cookie, id);
      reset(storage);

      assertThat(result.get("status").asString()).as(total).isEqualTo("FAILED");
      assertThat(result.get("failureCode").asString()).as(total).isEqualTo("INTERNAL_ERROR");
      assertThat(result.get("retryable").asBoolean()).as(total).isTrue();
      assertThat(count("import_upload_part")).as(total).isOne();
      long batches = count("import_batch");

      jdbcTemplate.update(
          "UPDATE import_upload SET " + total + " = " + total + " - 1 WHERE id = ?", id);
      assertThat(complete(cookie, id).get("status").asString()).as(total).isEqualTo("COMPLETED");
      assertThat(count("import_batch")).as(total).isEqualTo(batches);
      assertThat(count("import_upload_part")).as(total).isZero();
    }
  }

  @Test
  void 본문을_받는_사이_가져오기_권한이_회수되면_조각을_등록하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    byte[] bytes = customerCsv("R1,합성,,,");
    long id = started(cookieOf(agent), bytes).get("uploadId").longValue();
    var body =
        new ByteArrayInputStream(bytes) {
          @Override
          public byte[] readNBytes(int len) throws java.io.IOException {
            byte[] result = super.readNBytes(len);
            permissions.set(owner.principal(), agent.membership().getId(), false);
            return result;
          }
        };
    assertThatThrownBy(() -> service.part(agent.principal(), id, 0, body, bytes.length))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
    assertThat(count("import_upload_part")).isZero();
    assertThat(count("import_batch")).isZero();
  }

  @Test
  void 접수_후_저장이_제한되면_조각을_쓰기_전에_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    byte[] bytes = customerCsv("R2,합성,,,");
    long id = started(cookieOf(owner), bytes).get("uploadId").longValue();
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id,plan,status) VALUES (?, 'SOLO','SUSPENDED')",
        owner.office().getId());
    var body = new ByteArrayInputStream(bytes);
    assertThatThrownBy(() -> service.part(owner.principal(), id, 0, body, bytes.length))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.OFFICE_WRITE_RESTRICTED));
    assertThat(body.available()).isEqualTo(bytes.length);
    assertThat(count("import_upload_part")).isZero();
  }

  private static byte[] bigCsv(int rows) {
    String[] lines = new String[rows];
    String memo = "합성 메모 ".repeat(12);
    for (int index = 0; index < rows; index++) {
      lines[index] = "C-" + index + ",가람,,," + memo;
    }
    return customerCsv(lines);
  }

  private ResultActions start(Cookie cookie, byte[] content, String fileName, String sha256)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            UPLOADS,
            "{\"fileName\":\""
                + fileName
                + "\",\"size\":"
                + content.length
                + ",\"sha256\":\""
                + sha256
                + "\",\"targetType\":\"CUSTOMER\"}",
            cookie));
  }

  private JsonNode started(Cookie cookie, byte[] content) throws Exception {
    return AuthFlowSupport.json(
        start(cookie, content, "고객.csv", HmacSupport.sha256Hex(content))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private static RequestBuilder part(Cookie cookie, long uploadId, int index, byte[] content) {
    int from = Math.min(content.length, index * PART);
    return raw(
        cookie,
        uploadId,
        index,
        Arrays.copyOfRange(content, from, Math.min(content.length, from + PART)));
  }

  private static RequestBuilder raw(Cookie cookie, long uploadId, int index, byte[] body) {
    return put(UPLOADS + "/" + uploadId + "/parts/" + index)
        .contentType(MediaType.APPLICATION_OCTET_STREAM)
        .content(body)
        .cookie(cookie)
        .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
  }

  private JsonNode complete(Cookie cookie, long uploadId) throws Exception {
    mockMvc
        .perform(jsonPostAs(UPLOADS + "/" + uploadId + "/complete", "", cookie))
        .andExpect(status().isOk());
    return view(cookie, uploadId);
  }

  private JsonNode view(Cookie cookie, long uploadId) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet(UPLOADS + "/" + uploadId, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  @Test
  void 조각을_순서와_상관없이_이어_받아_만_줄씩_나누고_같은_완료를_다시_불러도_늘지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = bigCsv(20_500);
    assertThat(content.length).isBetween(PART + 1, 2 * PART);
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(jsonPath("$.largeUpload.partBytes").value(PART));
    JsonNode created = started(cookie, content);
    long id = created.get("uploadId").longValue();
    long sessionId = created.get("sessionId").longValue();
    assertThat(created.get("partCount").asInt()).isEqualTo(2);

    mockMvc.perform(part(cookie, id, 1, content)).andExpect(status().isNoContent());
    mockMvc.perform(part(cookie, id, 1, content)).andExpect(status().isNoContent());
    assertError(
        mockMvc.perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    JsonNode again = started(cookie, content);
    assertThat(again.get("uploadId").longValue()).isEqualTo(id);
    assertThat(again.get("receivedParts").toString()).isEqualTo("[1]");
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());

    JsonNode done = complete(cookie, id);
    assertThat(done.get("status").asString()).isEqualTo("COMPLETED");
    assertThat(done.get("totalRows").asInt()).isEqualTo(20_500);
    assertThat(done.get("totalFiles").asInt()).isEqualTo(3);
    assertThat(done.get("createdRows").asInt()).isEqualTo(20_500);
    complete(cookie, id);
    assertThat(count("import_batch")).isEqualTo(3);
    assertThat(count("import_upload_part")).isZero();

    List<Long> batches =
        jdbcTemplate.queryForList("SELECT id FROM import_batch ORDER BY id", Long.class);
    confirmMapping(cookie, batches.get(0), CUSTOMER_MAPPING);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/import-sessions/" + sessionId + "/mapping",
                "{\"batchId\":" + batches.get(0) + "}",
                cookie))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.applied", contains(batches.get(1).intValue(), batches.get(2).intValue())));
    mockMvc
        .perform(authedGet("/api/import-sessions/" + sessionId, cookie))
        .andExpect(jsonPath("$.summary.ready").value(3))
        .andExpect(jsonPath("$.summary.rows").value(20_500))
        .andExpect(jsonPath("$.files[1].batch.fileName").value("고객 10002-20001행.csv"))
        .andExpect(jsonPath("$.uploads[0].status").value("COMPLETED"));
  }

  private long sentWorkbook(Cookie cookie) throws Exception {
    byte[] content =
        xlsx(
            sheets(
                "표지",
                List.of(row("안내"), row("합성 자료입니다")),
                "고객",
                List.of(row("고객번호", "성명"), row("C-1", "가람"), row("C-2", "나래")),
                "빈 시트",
                List.of(row("고객번호", "성명"))));
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            UPLOADS,
                            "{\"fileName\":\"고객.xlsx\",\"size\":"
                                + content.length
                                + ",\"sha256\":\""
                                + HmacSupport.sha256Hex(content)
                                + "\",\"targetType\":\"CUSTOMER\"}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("uploadId")
            .longValue();
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());
    return id;
  }

  @Test
  void 줄이_있는_시트가_여럿이면_고른_시트만_나눈다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = sentWorkbook(cookie);

    JsonNode waiting = complete(cookie, id);
    assertThat(waiting.get("status").asString()).isEqualTo("FAILED");
    assertThat(waiting.get("failureCode").asString()).isEqualTo("SHEET_REQUIRED");
    assertThat(waiting.get("retryable").asBoolean()).isTrue();
    assertThat(waiting.get("sheetNames")).hasSize(2);
    assertThat(waiting.get("sheetNames").get(1).asString()).isEqualTo("고객");
    assertThat(count("import_batch")).isZero();
    assertError(
        mockMvc.perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "", cookie)),
        ErrorCode.INVALID_REQUEST);

    mockMvc
        .perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "{\"sheetName\":\"고객\"}", cookie))
        .andExpect(status().isOk());
    JsonNode done = view(cookie, id);
    assertThat(done.get("status").asString()).isEqualTo("COMPLETED");
    assertThat(done.get("createdRows").asInt()).isEqualTo(2);
    assertThat(jdbcTemplate.queryForList("SELECT file_name FROM import_batch", String.class))
        .containsExactly("고객 고객 2-3행.csv");
  }

  private JsonNode startIn(Cookie cookie, byte[] content, Long sessionId) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(
                jsonPostAs(
                    UPLOADS,
                    "{\"fileName\":\"고객.xlsx\",\"size\":"
                        + content.length
                        + ",\"sha256\":\""
                        + HmacSupport.sha256Hex(content)
                        + "\",\"targetType\":\"CUSTOMER\",\"sessionId\":"
                        + sessionId
                        + "}",
                    cookie))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private long session(Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/import-sessions", "{\"name\":\"합성 묶음\"}", cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("sessionId")
        .longValue();
  }

  @Test
  void 같은_파일이라도_묶음이_다르면_먼저_올리던_것을_바꾸지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("C-1,가람,,,");
    long roomA = session(cookie);
    long roomB = session(cookie);
    JsonNode first = startIn(cookie, content, roomA);
    long id = first.get("uploadId").longValue();

    JsonNode other = startIn(cookie, content, roomB);
    assertThat(other.get("uploadId").longValue()).isNotEqualTo(id);
    assertThat(other.get("sessionId").longValue()).isEqualTo(roomB);
    assertThat(view(cookie, id).get("sessionId").longValue()).isEqualTo(roomA);
    assertThat(startIn(cookie, content, roomA).get("uploadId").longValue()).isEqualTo(id);
  }

  @Test
  void 파일_이름과_같은_이름으로_직접_만든_묶음에는_묶음_없이_올린_파일을_넣지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("C-1,가람,,,");
    long room =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs("/api/import-sessions", "{\"name\":\"고객.csv\"}", cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("sessionId")
            .longValue();
    JsonNode inRoom =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        UPLOADS,
                        "{\"fileName\":\"고객.csv\",\"size\":"
                            + content.length
                            + ",\"sha256\":\""
                            + HmacSupport.sha256Hex(content)
                            + "\",\"targetType\":\"CUSTOMER\",\"sessionId\":"
                            + room
                            + "}",
                        cookie))
                .andExpect(status().isCreated())
                .andReturn());

    JsonNode alone = started(cookie, content);

    assertThat(alone.get("uploadId").longValue()).isNotEqualTo(inRoom.get("uploadId").longValue());
    assertThat(alone.get("sessionId").longValue()).isNotEqualTo(room);
    assertThat(started(cookie, content).get("uploadId").longValue())
        .isEqualTo(alone.get("uploadId").longValue());
  }

  @Test
  void 나누기를_시작한_뒤에_다른_시트를_고르면_거절한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = sentWorkbook(cookie);
    mockMvc
        .perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "{\"sheetName\":\"고객\"}", cookie))
        .andExpect(status().isOk());
    assertThat(view(cookie, id).get("status").asString()).isEqualTo("COMPLETED");

    assertError(
        mockMvc.perform(
            jsonPostAs(UPLOADS + "/" + id + "/complete", "{\"sheetName\":\"표지\"}", cookie)),
        ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "{\"sheetName\":\"고객\"}", cookie))
        .andExpect(status().isOk());
  }

  @Test
  void 실패한_올리기를_다시_나눌_때도_사무소의_동시_두_건_한도를_지킨다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long waiting = sentWorkbook(cookie);
    assertThat(complete(cookie, waiting).get("failureCode").asString()).isEqualTo("SHEET_REQUIRED");
    long one = started(cookie, customerCsv("C-1,가람,,,")).get("uploadId").longValue();
    started(cookie, customerCsv("C-2,나래,,,"));
    String url = UPLOADS + "/" + waiting + "/complete";

    assertError(
        mockMvc.perform(jsonPostAs(url, "{\"sheetName\":\"고객\"}", cookie)), ErrorCode.RATE_LIMITED);
    assertThat(view(cookie, waiting).get("status").asString()).isEqualTo("FAILED");

    mockMvc.perform(deleteAs(UPLOADS + "/" + one, cookie)).andExpect(status().isNoContent());
    mockMvc.perform(jsonPostAs(url, "{\"sheetName\":\"고객\"}", cookie)).andExpect(status().isOk());
    assertThat(view(cookie, waiting).get("status").asString()).isEqualTo("COMPLETED");
  }

  @Test
  void 처음에_고른_시트는_이어서_나눌_때도_그대로_쓴다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long id = sentWorkbook(cookie);
    jdbcTemplate.update(
        "UPDATE import_upload SET status = 'SPLITTING', total_rows = 2, total_files = 1,"
            + " selected_sheet_name = '고객', run_token = 1, run_attempts = 1,"
            + " heartbeat_at = now() - interval '5 minutes'"
            + " WHERE id = ?",
        id);

    splitter.dispatch(id);

    assertThat(view(cookie, id).get("status").asString()).isEqualTo("COMPLETED");
    assertThat(jdbcTemplate.queryForList("SELECT file_name FROM import_batch", String.class))
        .containsExactly("고객 고객 2-3행.csv");
  }

  @Test
  void 나누다_멈춘_작업은_이미_만든_파일_다음부터_이어간다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = bigCsv(20_500);
    long id = started(cookie, content).get("uploadId").longValue();
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());
    mockMvc.perform(part(cookie, id, 1, content)).andExpect(status().isNoContent());
    jdbcTemplate.update(
        "UPDATE import_upload SET status = 'SPLITTING', total_rows = 20500, total_files = 3,"
            + " created_files = 1, created_rows = 10000, run_token = 1, run_attempts = 1,"
            + " heartbeat_at = now() WHERE id = ?",
        id);
    splitter.dispatch(id);
    assertThat(count("import_batch")).isZero();

    jdbcTemplate.update(
        "UPDATE import_upload SET heartbeat_at = now() - interval '5 minutes' WHERE id = ?", id);
    assertThat(uploads.findStalled(Instant.now().minusSeconds(180), 10)).containsExactly(id);
    splitter.dispatch(id);

    assertThat(view(cookie, id).get("status").asString()).isEqualTo("COMPLETED");
    assertThat(view(cookie, id).get("createdRows").asInt()).isEqualTo(20_500);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT file_name FROM import_batch ORDER BY id", String.class))
        .containsExactly("고객 10002-20001행.csv", "고객 20002-20501행.csv");
  }

  @Test
  void 저장소_오류는_다시_시도할_수_있고_내용이_다르거나_읽을_수_없으면_조각을_지운다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("C-1,가람,,,", "C-2,나래,,,");
    long id = started(cookie, content).get("uploadId").longValue();
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());
    String key =
        jdbcTemplate.queryForObject("SELECT object_key FROM import_upload_part", String.class);
    objectStorage.delete(key);
    JsonNode failed = complete(cookie, id);
    assertThat(failed.get("failureCode").asString()).isEqualTo("INTERNAL_ERROR");
    assertThat(failed.get("retryable").asBoolean()).isTrue();
    objectStorage.put(key, content, "application/octet-stream");
    assertThat(complete(cookie, id).get("status").asString()).isEqualTo("COMPLETED");
    assertThat(count("import_batch")).isEqualTo(1);

    long wrong =
        AuthFlowSupport.json(
                start(cookie, content, "고객.csv", "0".repeat(64))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("uploadId")
            .longValue();
    mockMvc.perform(part(cookie, wrong, 0, content)).andExpect(status().isNoContent());
    assertThat(complete(cookie, wrong).get("failureCode").asString()).isEqualTo("CONTENT_MISMATCH");
    byte[] empty = CUSTOMER_HEADER.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    long none = started(cookie, empty).get("uploadId").longValue();
    mockMvc.perform(part(cookie, none, 0, empty)).andExpect(status().isNoContent());
    assertThat(complete(cookie, none).get("failureCode").asString()).isEqualTo("NO_ROWS");
    assertThat(count("import_upload_part")).isZero();
    assertError(
        mockMvc.perform(jsonPostAs(UPLOADS + "/" + none + "/complete", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 크기와_형식과_동시_두_건_한도를_지키고_취소하면_자리가_난다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] first = customerCsv("C-1,가람,,,");
    byte[] second = customerCsv("C-2,나래,,,");
    byte[] third = customerCsv("C-3,다온,,,");
    assertError(
        start(cookie, first, "고객.xls", HmacSupport.sha256Hex(first)),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertError(start(cookie, first, "고객.csv", "ABC"), ErrorCode.INVALID_REQUEST);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                UPLOADS,
                "{\"fileName\":\"고객.csv\",\"size\":52428801,\"sha256\":\""
                    + "0".repeat(64)
                    + "\",\"targetType\":\"CUSTOMER\"}",
                cookie)),
        ErrorCode.FILE_TOO_LARGE);
    long one = started(cookie, first).get("uploadId").longValue();
    started(cookie, second);
    assertError(
        start(cookie, third, "고객.csv", HmacSupport.sha256Hex(third)), ErrorCode.RATE_LIMITED);

    assertError(mockMvc.perform(raw(cookie, one, 0, new byte[] {1})), ErrorCode.INVALID_REQUEST);
    assertError(mockMvc.perform(raw(cookie, one, 1, first)), ErrorCode.INVALID_REQUEST);
    mockMvc.perform(raw(cookie, one, 0, first)).andExpect(status().isNoContent());
    assertError(mockMvc.perform(raw(cookie, one, 0, second)), ErrorCode.INVALID_TRANSITION);

    mockMvc.perform(deleteAs(UPLOADS + "/" + one, cookie)).andExpect(status().isNoContent());
    assertThat(view(cookie, one).get("status").asString()).isEqualTo("CANCELLED");
    assertThat(count("import_upload_part")).isZero();
    assertError(mockMvc.perform(raw(cookie, one, 0, first)), ErrorCode.INVALID_TRANSITION);
    started(cookie, third);
  }

  @Test
  void aPreviousContractUploadIsNotVisibleWithOnlyDeputyImportAccess() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var member = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    permissions.set(owner.principal(), member.membership().getId(), true);
    Cookie cookie = cookieOf(member);
    long id = started(cookie, customerCsv("C-1,합성,,,")).get("uploadId").longValue();
    assertThat(service.get(member.principal(), id).uploadId()).isEqualTo(id);
    // 과거에 허용된 역할로 올렸던 파일이 남아 있는 상태를 만든다.
    assertThat(
            jdbcTemplate.update(
                "UPDATE import_upload SET target_type = 'CONTRACT' WHERE id = ?", id))
        .isOne();
    assertError(mockMvc.perform(authedGet(UPLOADS + "/" + id, cookie)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(deleteAs(UPLOADS + "/" + id, cookie)), ErrorCode.FORBIDDEN);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM import_upload WHERE id = ?", String.class, id))
        .isEqualTo("UPLOADING");
  }

  @Test
  void anEarlierControllerCheckDoesNotPermitReadingAfterRevocation() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var member = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long id = started(cookieOf(member), customerCsv("C-2,합성,,,")).get("uploadId").longValue();
    permissions.require(member.principal(), null);
    permissions.set(owner.principal(), member.membership().getId(), false);
    assertThatThrownBy(() -> service.get(member.principal(), id))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
    permissions.set(owner.principal(), member.membership().getId(), true);
    assertThat(service.get(member.principal(), id).uploadId()).isEqualTo(id);
  }

  @Test
  void 올린_본인만_이어_올리고_권한이_회수되면_나누지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    byte[] content = customerCsv("C-1,가람,,,");
    long id = started(member, content).get("uploadId").longValue();
    for (Cookie other : List.of(boss, cookieOf(newStaff(OfficeMembershipRole.OWNER)))) {
      assertError(
          mockMvc.perform(authedGet(UPLOADS + "/" + id, other)), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(mockMvc.perform(part(other, id, 0, content)), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(
          mockMvc.perform(deleteAs(UPLOADS + "/" + id, other)), ErrorCode.RESOURCE_NOT_FOUND);
    }
    mockMvc.perform(part(member, id, 0, content)).andExpect(status().isNoContent());
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + agent.membership().getId(),
                "{\"allowed\":false}",
                boss,
                null))
        .andExpect(status().isOk());
    assertError(
        mockMvc.perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "", member)),
        ErrorCode.FORBIDDEN);
    jdbcTemplate.update("UPDATE import_upload SET status = 'SPLITTING' WHERE id = ?", id);
    splitter.dispatch(id);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_code FROM import_upload WHERE id = ?", String.class, id))
        .isEqualTo("PERMISSION_REVOKED");
    assertThat(count("import_batch")).isZero();
  }

  @Test
  void 하루_동안_이어지지_않은_올리기는_취소하고_남은_조각을_지운다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("C-1,가람,,,");
    long id = started(cookie, content).get("uploadId").longValue();
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());
    Instant now = Instant.now();
    assertThat(uploads.cancelIdle(now.minusSeconds(3600), now)).isZero();
    assertThat(uploads.findWithLeftoverParts(10)).isEmpty();
    assertThat(uploads.cancelIdle(now.plusSeconds(60), now)).isEqualTo(1);
    assertThat(uploads.findWithLeftoverParts(10)).containsExactly(id);
    String key =
        jdbcTemplate.queryForObject("SELECT object_key FROM import_upload_part", String.class);
    splitter.deleteParts(id);
    assertThat(objectStorage.find(key)).isEmpty();
    assertThat(count("import_upload_part")).isZero();
  }

  @Test
  void 쓰기가_막힌_사무소의_큰_파일은_나누지_않고_이유를_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    byte[] content = customerCsv("C-1,가람,,,");
    long id = started(cookie, content).get("uploadId").longValue();
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO', 'SUSPENDED')",
        owner.office().getId());
    jdbcTemplate.update("UPDATE import_upload SET status = 'SPLITTING' WHERE id = ?", id);

    splitter.dispatch(id);

    assertThat(count("import_batch")).isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_code FROM import_upload WHERE id = ?", String.class, id))
        .isEqualTo("OFFICE_WRITE_RESTRICTED");
  }

  @Test
  void 하루가_지난_실패는_다시_시도할_수_없게_닫은_뒤에_조각을_지운다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("C-1,가람,,,");
    long id = started(cookie, content).get("uploadId").longValue();
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());
    jdbcTemplate.update(
        "UPDATE import_upload SET status = 'FAILED', failure_code = 'INTERNAL_ERROR' WHERE id = ?",
        id);
    var scheduler = new ImportUploadScheduler(uploads, splitter, Clock.systemUTC());
    scheduler.purge();
    assertThat(view(cookie, id).get("retryable").asBoolean()).isTrue();
    assertThat(count("import_upload_part")).isEqualTo(1);

    jdbcTemplate.update(
        "UPDATE import_upload SET updated_at = now() - interval '25 hours' WHERE id = ?", id);
    scheduler.purge();

    assertThat(count("import_upload_part")).isZero();
    JsonNode expired = view(cookie, id);
    assertThat(expired.get("failureCode").asString()).isEqualTo("EXPIRED");
    assertThat(expired.get("retryable").asBoolean()).isFalse();
    assertError(
        mockMvc.perform(jsonPostAs(UPLOADS + "/" + id + "/complete", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  private ResultActions declare(Cookie cookie, String fileName, long size) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            UPLOADS,
            "{\"fileName\":\""
                + fileName
                + "\",\"size\":"
                + size
                + ",\"sha256\":\""
                + "0".repeat(64)
                + "\",\"targetType\":\"CUSTOMER\"}",
            cookie));
  }

  @Test
  void 설정이_없으면_CSV와_XLSX를_50MB까지_받는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(jsonPath("$.largeUpload.maxBytes").value(50 * 1024 * 1024));
    for (String fileName : List.of("고객.csv", "고객.xlsx")) {
      declare(cookie, fileName, 50L * 1024 * 1024).andExpect(status().isCreated());
      assertError(declare(cookie, fileName, 50L * 1024 * 1024 + 1), ErrorCode.FILE_TOO_LARGE);
    }
  }

  private static byte[] workbookOverTheLimit() throws Exception {
    var output = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(output)) {
      zip.putNextEntry(new ZipEntry("xl/styles.xml"));
      byte[] blank = new byte[1024 * 1024];
      Arrays.fill(blank, (byte) ' ');
      for (int written = 0; written < 64; written++) {
        zip.write(blank);
      }
      zip.write(' ');
      zip.closeEntry();
    }
    return output.toByteArray();
  }

  @Test
  void 압축을_푼_XLSX가_너무_크면_CSV로_저장하라고_알린다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = workbookOverTheLimit();
    long id =
        AuthFlowSupport.json(
                start(cookie, content, "고객.xlsx", HmacSupport.sha256Hex(content))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("uploadId")
            .longValue();
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());

    JsonNode failed = complete(cookie, id);

    assertThat(failed.get("status").asString()).isEqualTo("FAILED");
    assertThat(failed.get("failureCode").asString()).isEqualTo("XLSX_TOO_LARGE");
    assertThat(failed.get("retryable").asBoolean()).isFalse();
    assertThat(count("import_batch")).isZero();
    assertThat(count("import_upload_part")).isZero();
    ResultActions direct = mockMvc.perform(uploadRequest(cookie, "고객.xlsx", content, "CUSTOMER"));
    assertError(direct, ErrorCode.IMPORT_LIMIT_EXCEEDED);
    direct
        .andExpect(jsonPath("$.fieldErrors[0].field").value("content"))
        .andExpect(jsonPath("$.fieldErrors[0].message").value(containsString("CSV로 저장")));
  }

  private long reservations() {
    return count("deletion_pending_object WHERE target_type = 'UPLOAD_PART'");
  }

  @Test
  void 나눈_파일을_저장한_뒤_응답이_끊기고_지우지도_못하면_기록이_남아_나중에_지운다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("C-1,가람,,,");
    long id = started(cookie, content).get("uploadId").longValue();
    mockMvc.perform(part(cookie, id, 0, content)).andExpect(status().isNoContent());
    long before = reservations();
    AtomicReference<String> lost = new AtomicReference<>();
    doAnswer(
            invocation -> {
              invocation.callRealMethod();
              lost.set(invocation.getArgument(0, String.class));
              throw new IllegalStateException("응답을 받지 못함");
            })
        .when(storage)
        .put(anyString(), any(), anyString());
    doThrow(new IllegalStateException("삭제하지 못함")).when(storage).delete(anyString());

    JsonNode failed = complete(cookie, id);

    assertThat(failed.get("failureCode").asString()).isEqualTo("INTERNAL_ERROR");
    assertThat(storage.find(lost.get())).isPresent();
    assertThat(reservations()).isEqualTo(before + 1);

    reset(storage);
    jdbcTemplate.update(
        "UPDATE deletion_pending_object SET next_attempt_at = now() WHERE object_key = ?",
        lost.get());
    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();
    assertThat(storage.find(lost.get())).isEmpty();
    assertThat(reservations()).isEqualTo(before);

    assertThat(complete(cookie, id).get("status").asString()).isEqualTo("COMPLETED");
    jdbcTemplate.update("UPDATE deletion_pending_object SET next_attempt_at = now()");
    new ImportUploadScheduler(uploads, splitter, Clock.systemUTC()).purge();
    assertThat(
            storage.find(
                jdbcTemplate.queryForObject(
                    "SELECT file_object_key FROM import_batch", String.class)))
        .isPresent();
    assertThat(reservations()).isEqualTo(before);
  }
}
