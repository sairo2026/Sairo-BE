package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static com.sairo.be.support.SpreadsheetFixtures.csv;
import static com.sairo.be.support.SpreadsheetFixtures.csvWithRows;
import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xls;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportMonthlyPolicy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.SpreadsheetFixtures;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ImportUploadIntegrationTest extends ImportIntegrationTestBase {

  @Test
  void CSV를_올리면_업로드_상태의_실행_단위와_시트_정보를_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);

    mockMvc
        .perform(
            uploadRequest(
                cookie, "고객목록.csv", customerCsv("1,홍길동,010-1111-2222,a@b.co,메모"), "CUSTOMER"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UPLOADED"))
        .andExpect(jsonPath("$.fileName").value("고객목록.csv"))
        .andExpect(jsonPath("$.sheets.length()").value(1))
        .andExpect(jsonPath("$.sheets[0].name").value("Sheet1"))
        .andExpect(jsonPath("$.sheets[0].rowCount").value(1))
        .andExpect(jsonPath("$.sheets[0].columnCount").value(5))
        .andExpect(jsonPath("$.selectedSheetName").value("Sheet1"))
        .andExpect(jsonPath("$.officeId").value(owner.office().getId()))
        .andExpect(jsonPath("$.version").value(1))
        .andExpect(jsonPath("$.createdAt").value(matchesPattern(".*\\+09:00$")))
        .andExpect(jsonPath("$.updatedAt").exists());

    Map<String, Object> row = jdbcTemplate.queryForMap("SELECT * FROM import_batch");
    assertThat(row)
        .containsEntry("status", "UPLOADED")
        .containsEntry("target_type", "CUSTOMER")
        .containsEntry("source_system", "UNSPECIFIED")
        .containsEntry("uploaded_by_membership_id", owner.membership().getId());
    assertThat(objectStorage.find((String) row.get("file_object_key"))).isPresent();
  }

  @Test
  void 동시_접수와_응답_분실_뒤_재요청은_한_묶음과_한_번의_실행으로_대사된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var another = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    String receipt = UUID.randomUUID().toString();
    byte[] csv = customerCsv("S-1,합성자료,,,");
    var waiting = new CountDownLatch(2);
    Callable<Long> upload =
        () -> {
          waiting.countDown();
          if (!waiting.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("동시 접수 준비에 실패했습니다.");
          }
          return receiptBatch(cookie, csv, receipt);
        };

    long batchId;
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first = pool.submit(upload);
      var second = pool.submit(upload);
      batchId = first.get(30, TimeUnit.SECONDS);
      assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo(batchId);
    }
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batch", Integer.class))
        .isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT response_body::text FROM idempotency_record WHERE operation = 'POST"
                    + " /api/import-batches'",
                String.class))
        .isEqualTo(Long.toString(batchId));
    confirmMapping(cookie, batchId, CUSTOMER_MAPPING);
    executeBatch(cookie, batchId);

    mockMvc
        .perform(uploadRequest(cookie, "고객.csv", csv, "CUSTOMER", receipt))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.batchId").value(batchId))
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].batchId").value(batchId))
        .andExpect(jsonPath("$.remainingThisMonth").value(ImportMonthlyPolicy.LEGACY_REMAINING));
    assertError(
        mockMvc.perform(authedGet("/api/import-batches/" + batchId, cookieOf(another))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        mockMvc.perform(
            uploadRequest(cookie, "고객.csv", customerCsv("S-2,다른자료,,,"), "CUSTOMER", receipt)),
        "Idempotency-Key",
        "NOT_ALLOWED");
    assertThat(receiptBatch(cookieOf(another), csv, receipt)).isNotEqualTo(batchId);
    assertThat(receiptBatch(cookie, csv, UUID.randomUUID().toString())).isNotEqualTo(batchId);
  }

  private long receiptBatch(Cookie cookie, byte[] content, String receiptKey) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(uploadRequest(cookie, "고객.csv", content, "CUSTOMER", receiptKey))
                .andExpect(status().isOk())
                .andReturn())
        .get("batchId")
        .longValue();
  }

  @Test
  void 여러_시트의_XLSX는_시트_목록을_돌려주고_첫_시트를_고른다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    byte[] content =
        xlsx(
            sheets(
                "고객",
                List.of(row("고객번호", "성명"), row(1, "홍길동"), row(2, "김철수")),
                "메모",
                List.of(row("내용"), row("a"))));

    mockMvc
        .perform(uploadRequest(cookieOf(owner), "고객.xlsx", content, "CUSTOMER"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sheets.length()").value(2))
        .andExpect(jsonPath("$.sheets[0].name").value("고객"))
        .andExpect(jsonPath("$.sheets[0].rowCount").value(2))
        .andExpect(jsonPath("$.sheets[1].name").value("메모"))
        .andExpect(jsonPath("$.selectedSheetName").value("고객"));
  }

  @Test
  void XLS도_업로드할_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    byte[] content = xls(sheets("Sheet1", List.of(row("매물번호", "매물명"), row(1, "빌딩"))));

    mockMvc
        .perform(uploadRequest(cookieOf(owner), "매물.xls", content, "PROPERTY"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sheets[0].columnCount").value(2));
  }

  @Test
  void 모르는_유형은_업로드가_400이고_실행_단위를_만들지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);

    assertFieldError(
        mockMvc.perform(
            uploadRequest(cookieOf(owner), "계약.csv", csv("상담번호,당사자", "1,홍길동"), "CONSULTATION")),
        "targetType",
        "NOT_ALLOWED");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM import_batch", Integer.class))
        .isZero();
  }

  @Test
  void 이번_달_실행이_많아도_파일을_올릴_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    useUpMonthlyQuota(owner, ImportMonthlyPolicy.LEGACY_REMAINING);

    mockMvc
        .perform(uploadRequest(cookieOf(owner), "고객.csv", customerCsv("1,홍길동,,,"), "CUSTOMER"))
        .andExpect(status().isOk());
  }

  @Test
  void 암호화된_파일은_400_ENCRYPTED_FILE_REJECTED다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);

    assertError(
        mockMvc.perform(
            uploadRequest(cookie, "a.xlsx", SpreadsheetFixtures.encryptedOle2(), "CUSTOMER")),
        ErrorCode.ENCRYPTED_FILE_REJECTED);
    assertError(
        mockMvc.perform(
            uploadRequest(cookie, "a.xls", SpreadsheetFixtures.encryptedOle2(), "CUSTOMER")),
        ErrorCode.ENCRYPTED_FILE_REJECTED);
    assertThat(count("import_batch")).isZero();
  }

  @Test
  void 지원하지_않는_형식이나_확장자와_내용이_다른_파일은_400_UNSUPPORTED_FILE_TYPE이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    byte[] xlsxContent = xlsx(sheets("S", List.of(row("a"), row("b"))));

    assertError(
        mockMvc.perform(uploadRequest(cookie, "a.txt", csv("a,b"), "CUSTOMER")),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertError(
        mockMvc.perform(uploadRequest(cookie, "a.pdf", csv("a,b"), "CUSTOMER")),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertError(
        mockMvc.perform(uploadRequest(cookie, "a.xlsx", csv("a,b"), "CUSTOMER")),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertError(
        mockMvc.perform(uploadRequest(cookie, "a.csv", xlsxContent, "CUSTOMER")),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertError(
        mockMvc.perform(uploadRequest(cookie, "a.csv", csv("a,b", "1,\"따옴표\"뒤 글자"), "CUSTOMER")),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertError(
        mockMvc.perform(uploadRequest(cookie, "a.xls", xlsxContent, "CUSTOMER")),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertThat(count("import_batch")).isZero();
  }

  @Test
  void 시트당_1만_행이나_100열을_넘으면_400_IMPORT_LIMIT_EXCEEDED다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);

    assertError(
        mockMvc
            .perform(uploadRequest(cookie, "a.csv", csvWithRows(10_001, 2), "CUSTOMER"))
            .andExpect(jsonPath("$.fieldErrors[0].field").value("rows")),
        ErrorCode.IMPORT_LIMIT_EXCEEDED);
    assertError(
        mockMvc
            .perform(uploadRequest(cookie, "a.csv", csvWithRows(2, 101), "CUSTOMER"))
            .andExpect(jsonPath("$.fieldErrors[0].field").value("columns")),
        ErrorCode.IMPORT_LIMIT_EXCEEDED);
    mockMvc
        .perform(uploadRequest(cookie, "a.csv", csvWithRows(10_000, 100), "CUSTOMER"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sheets[0].rowCount").value(10_000))
        .andExpect(jsonPath("$.sheets[0].columnCount").value(100));
  }

  @Test
  void 파일이_20MB를_넘으면_413_FILE_TOO_LARGE다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    byte[] tooLarge = new byte[20 * 1024 * 1024 + 1];

    assertError(
        mockMvc.perform(uploadRequest(cookieOf(owner), "a.csv", tooLarge, "CUSTOMER")),
        ErrorCode.FILE_TOO_LARGE);
    assertThat(count("import_batch")).isZero();
  }

  @Test
  void 파일이나_유형이_없거나_잘못되면_400_INVALID_REQUEST다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);

    assertFieldError(
        mockMvc.perform(uploadRequest(cookie, "a.csv", null, "CUSTOMER")), "file", "REQUIRED");
    assertFieldError(
        mockMvc.perform(uploadRequest(cookie, "a.csv", csv("a"), null)), "targetType", "REQUIRED");
    assertFieldError(
        mockMvc.perform(uploadRequest(cookie, "a.csv", csv("a"), "ACCOUNT")),
        "targetType",
        "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(uploadRequest(cookie, "a.csv", csv("", ""), "CUSTOMER")),
        "file",
        "INVALID_VALUE");
  }

  @Test
  void 공인중개사_직원은_올릴_수_있고_중개보조원은_403_세션이_없으면_401이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);

    mockMvc
        .perform(uploadRequest(cookieOf(agent), "a.csv", customerCsv("1,a,,,"), "CUSTOMER"))
        .andExpect(status().isOk());
    assertError(
        mockMvc.perform(
            uploadRequest(cookieOf(deputy), "a.csv", customerCsv("1,a,,,"), "CUSTOMER")),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(uploadRequest(null, "a.csv", customerCsv("1,a,,,"), "CUSTOMER")),
        ErrorCode.UNAUTHENTICATED);
    assertThat(count("import_batch")).isEqualTo(1);
  }
}
