package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(properties = "sairo.migration.sheet-files-enabled=true")
class ImportSheetFileIntegrationTest extends ImportIntegrationTestBase {

  @Test
  void 받은_파일의_다른_시트로_다시_올리지_않고_종류를_달리해_가져온다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long first = uploadBatch(cookie, "자료.xlsx", book(), "CUSTOMER");
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(jsonPath("$.sheetFiles").value(true));
    String key = UUID.randomUUID().toString();
    long second = added(add(cookie, first, "물건", "PROPERTY", key));
    assertThat(second).isNotEqualTo(first);
    assertThat(added(add(cookie, first, "물건", "PROPERTY", key))).isEqualTo(second);
    assertThat(count("import_batch")).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(DISTINCT file_object_key) FROM import_batch", Integer.class))
        .isEqualTo(2);

    confirmMapping(cookie, second, PROPERTY_MAPPING);
    executeBatch(cookie, second);
    assertThat(jdbcTemplate.queryForList("SELECT name FROM property", String.class))
        .containsExactly("합성상가");
    assertThat(batchStatus(first)).isEqualTo("UPLOADED");
  }

  @Test
  void 없는_시트와_빈_시트와_이미_고른_시트와_다른_사무소의_파일은_거절한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = uploadBatch(cookie, "자료.xlsx", book(), "CUSTOMER");
    assertError(add(cookie, batch, "없음", "PROPERTY", null), ErrorCode.INVALID_REQUEST);
    assertError(add(cookie, batch, "빈시트", "PROPERTY", null), ErrorCode.INVALID_REQUEST);
    assertError(add(cookie, batch, "손님", "CUSTOMER", null), ErrorCode.INVALID_REQUEST);
    assertError(add(cookie, batch, "", "CUSTOMER", null), ErrorCode.INVALID_REQUEST);
    assertError(
        add(cookieOf(newStaff(OfficeMembershipRole.OWNER)), batch, "물건", "PROPERTY", null),
        ErrorCode.RESOURCE_NOT_FOUND);
    jdbcTemplate.update("UPDATE import_batch SET file_deleted_at = now() WHERE id = ?", batch);
    assertError(add(cookie, batch, "물건", "PROPERTY", null), ErrorCode.IMPORT_FILE_DELETED);
    assertThat(count("import_batch")).isEqualTo(1);
  }

  private ResultActions add(Cookie cookie, long batch, String sheet, String type, String key)
      throws Exception {
    var request =
        jsonPostAs(
            "/api/import-batches/" + batch + "/sheet-files",
            "{\"sheetName\":\"%s\",\"targetType\":\"%s\"}".formatted(sheet, type),
            cookie);
    return mockMvc.perform(key == null ? request : request.header("Idempotency-Key", key));
  }

  private long added(ResultActions response) throws Exception {
    return AuthFlowSupport.json(response.andExpect(status().isOk()).andReturn())
        .get("batchId")
        .longValue();
  }

  private static byte[] book() throws IOException {
    try (XSSFWorkbook book = new XSSFWorkbook();
        ByteArrayOutputStream output = new ByteArrayOutputStream()) {
      fill(book, "손님", CUSTOMER_HEADER, "C-1,가람,,,");
      fill(book, "물건", PROPERTY_HEADER, "P-1,합성상가,서울 합성로 1,,,,,");
      fill(book, "빈시트", CUSTOMER_HEADER);
      book.write(output);
      return output.toByteArray();
    }
  }

  private static void fill(XSSFWorkbook book, String name, String... lines) {
    var sheet = book.createSheet(name);
    for (int row = 0; row < lines.length; row++) {
      String[] cells = lines[row].split(",", -1);
      var target = sheet.createRow(row);
      for (int column = 0; column < cells.length; column++) {
        target.createCell(column).setCellValue(cells[column]);
      }
    }
  }
}
