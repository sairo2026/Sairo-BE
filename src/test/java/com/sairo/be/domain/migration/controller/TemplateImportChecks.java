package com.sairo.be.domain.migration.controller;

import static com.sairo.be.domain.migration.ImportWorkbookFixture.filled;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xlsx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

abstract class TemplateImportChecks extends ImportIntegrationTestBase {

  protected static final List<Object> PROPERTY_COLUMNS =
      row(
          "매물번호", "매물명", "기본주소", "상세주소", "전용면적", "공용면적", "공급면적", "대지면적", "연면적", "입주가능일", "입주협의",
          "관리비", "관리비포함항목", "점유상태", "매물설명", "매물메모");

  private static final List<List<Object>> TYPED_PROPERTIES =
      List.of(
          row(
              "EX-P001",
              "예시빌라 101호",
              "서울특별시 중구 예시로 1",
              "101호",
              59.9,
              12.1,
              72,
              null,
              null,
              LocalDate.of(2027, 2, 1),
              "불가",
              70000,
              "수도, 인터넷",
              "공실",
              "합성 예시 설명",
              "합성 예시"),
          row(
              "EX-P002",
              "예시상가",
              "서울특별시 중구 예시로 2",
              "1층",
              33,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              null,
              "임차"),
          row(
              "EX-P003",
              "예시주택",
              "서울특별시 중구 예시로 3",
              null,
              84.5,
              null,
              null,
              120,
              95,
              LocalDate.of(2027, 3, 15),
              "불가",
              0,
              null,
              "자가"));

  private static final String PROPERTY_CSV =
      "매물번호,매물명,기본주소,상세주소,전용면적,공용면적,공급면적,대지면적,연면적,입주가능일,입주협의,관리비,관리비포함항목,점유상태,매물설명,매물메모\n"
          + "EX-P001,예시빌라 101호,서울특별시 중구 예시로 1,101호,59.9,12.1,72,,,2027-02-01,불가,70000,"
          + "\"수도, 인터넷\",공실,합성 예시 설명,합성 예시\n"
          + "EX-P002,예시상가,서울특별시 중구 예시로 2,1층,33,,,,,,,,,임차,,\n"
          + "EX-P003,예시주택,서울특별시 중구 예시로 3,,84.5,,,120,95,2027-03-15,불가,0,,자가,,\n";

  private static final String CUSTOMER_CSV =
      "고객번호,고객명,연락처,보조연락처,이메일,고객메모\n"
          + "EX-C001,예시고객 하나,010-0000-0001,,sample1@example.com,합성 예시\n"
          + "EX-C002,예시고객 둘,010-0000-0002,02-000-0002,,합성 예시\n"
          + "EX-C003,예시고객 셋,010-0000-0003,,,\n";

  private static final String CORPORATION_CSV =
      "고객번호,고객명,법인여부,연락처,보조연락처,이메일,고객메모\n"
          + "EX-C101,예시법인,예,02-000-0101,,sample101@example.com,고객이 법인인 경우\n"
          + "EX-C102,예시개인,아니오,010-0000-0102,,,합성 예시\n";

  private static final String FAILING_CSV =
      "고객번호,고객명,연락처,보조연락처,이메일,고객메모\n"
          + "EX-C201,예시고객 정상,010-0000-0201,,,\n"
          + "EX-C202,,010-0000-0202,,,이름이 비어 실패해야 하는 줄\n"
          + "EX-C203,예시고객 번호,1000000203,,,전화번호 앞 0이 빠진 줄\n";

  protected static byte[] csvFile(String content) {
    return ("\uFEFF" + content).getBytes(StandardCharsets.UTF_8);
  }

  protected static byte[] typedWorkbook() {
    List<List<Object>> properties = new ArrayList<>();
    properties.add(PROPERTY_COLUMNS);
    properties.addAll(TYPED_PROPERTIES);
    return xlsx(
        sheets(
            "고객",
            List.of(
                row("고객번호", "고객명", "연락처", "보조연락처", "이메일", "고객메모"),
                row("EX-C001", "예시고객 하나", "010-0000-0001", null, "sample1@example.com", "합성 예시"),
                row("EX-C002", "예시고객 둘", "010-0000-0002", "02-000-0002", null, "합성 예시"),
                row("EX-C003", "예시고객 셋", "010-0000-0003")),
            "매물",
            properties));
  }

  private static List<List<Object>> cells(String csv) {
    return csv.lines()
        .map(
            line -> {
              List<Object> cells = new ArrayList<>();
              for (String cell : line.split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)", -1)) {
                String value = cell.replace("\"", "");
                cells.add(value.matches("\\d+(\\.\\d+)?") ? Double.valueOf(value) : value);
              }
              return cells;
            })
        .toList();
  }

  protected static byte[] oneSheetForm(String form, Zip64Mode inline) throws IOException {
    String sheet = form.startsWith("매물") ? "매물" : "고객";
    List<List<Object>> rows =
        cells(
            switch (form) {
              case "고객6" -> CUSTOMER_CSV;
              case "고객7" -> CORPORATION_CSV;
              default -> PROPERTY_CSV;
            });
    return inline != null
        ? inlineForm(sheet, rows, inline)
        : splitForm(form.equals("고객7") ? "standard" : "simple", sheet, rows);
  }

  private static byte[] splitForm(String variant, String sheet, List<List<Object>> rows)
      throws IOException {
    List<List<Object>> data = rows.subList(1, rows.size());
    byte[] both =
        filled(
            variant, sheet.equals("고객") ? data : List.of(), sheet.equals("매물") ? data : List.of());
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(both))) {
      book.removeSheetAt(book.getSheetIndex(sheet.equals("고객") ? "매물" : "고객"));
      return bytes(book);
    }
  }

  private static byte[] inlineForm(String sheet, List<List<Object>> rows, Zip64Mode mode)
      throws IOException {
    try (var book = new SXSSFWorkbook()) {
      book.setZip64Mode(mode);
      var target = book.createSheet(sheet);
      int index = 0;
      for (List<Object> values : rows) {
        var line = target.createRow(index++);
        for (int i = 0; i < values.size(); i++) {
          Cell cell = line.createCell(i);
          if (values.get(i) instanceof Number number) {
            cell.setCellValue(number.doubleValue());
          } else {
            cell.setCellValue((String) values.get(i));
          }
        }
      }
      return bytes(book);
    }
  }

  private static byte[] bytes(Workbook book) throws IOException {
    var out = new ByteArrayOutputStream();
    book.write(out);
    return out.toByteArray();
  }

  protected void mapByHeaders(Cookie cookie, long batch, int columns) throws Exception {
    JsonNode suggestion =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/import-batches/" + batch + "/mapping-suggestion", cookie))
                .andExpect(status().isOk())
                .andReturn());
    List<String> unmapped = new ArrayList<>();
    suggestion
        .get("sourceColumns")
        .forEach(
            column -> {
              if (column.get("mappedTargetField").isNull()) {
                unmapped.add(column.get("name").asString());
              }
            });
    assertThat(unmapped).isEmpty();
    assertThat(suggestion.get("sourceColumns")).hasSize(columns);
    var body = JsonNodeFactory.instance.objectNode().put("sourceSystem", "SAIRO");
    var mappings = body.putArray("mappings");
    suggestion
        .get("suggestedMappings")
        .forEach(
            match -> {
              assertThat(match.get("confidence").doubleValue()).isEqualTo(0.95);
              mappings
                  .addObject()
                  .put("sourceColumn", match.get("sourceColumn").asString())
                  .put("targetField", match.get("targetField").asString());
            });
    assertThat(mappings.size()).isEqualTo(columns);
    confirmMapping(cookie, batch, body.toString());
  }

  private long imported(Cookie cookie, String name, byte[] file, String type, int columns)
      throws Exception {
    long batch = uploadBatch(cookie, name, file, type);
    mapByHeaders(cookie, batch, columns);
    executeBatch(cookie, batch);
    return batch;
  }

  protected void assertCounts(Cookie cookie, long batch, int saved, int skipped, int failed)
      throws Exception {
    JsonNode counts = detail(cookie, batch).get("counts");
    assertThat(
            List.of(
                counts.get("succeeded").asInt(),
                counts.get("skippedDuplicate").asInt(),
                counts.get("failed").asInt()))
        .containsExactly(saved, skipped, failed);
  }

  private JsonNode property(Cookie cookie, String name) throws Exception {
    Long id =
        jdbcTemplate.queryForObject("SELECT id FROM property WHERE name = ?", Long.class, name);
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet("/api/properties/" + id, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private static void assertNumbers(JsonNode property, String... expected) {
    List<String> fields =
        List.of(
            "exclusiveAreaSqm",
            "commonAreaSqm",
            "supplyAreaSqm",
            "landAreaSqm",
            "grossFloorAreaSqm",
            "maintenanceFeeAmount");
    for (int i = 0; i < expected.length; i++) {
      JsonNode value = property.get(fields.get(i));
      if (expected[i] == null) {
        assertThat(value.isNull()).as(fields.get(i)).isTrue();
      } else {
        assertThat(value.decimalValue()).as(fields.get(i)).isEqualByComparingTo(expected[i]);
      }
    }
  }

  private static List<String> texts(JsonNode property) {
    List<String> found = new ArrayList<>();
    for (String field :
        List.of(
            "address",
            "addressDetail",
            "moveInDate",
            "moveInNegotiable",
            "maintenanceFeeItems",
            "occupancyStatus",
            "description",
            "memo")) {
      JsonNode value = property.get(field);
      found.add(value.isNull() ? null : value.asString());
    }
    return found;
  }

  protected void assertExampleProperties(Cookie cookie) throws Exception {
    JsonNode villa = property(cookie, "예시빌라 101호");
    assertNumbers(villa, "59.9", "12.1", "72", null, null, "70000");
    assertThat(texts(villa))
        .containsExactly(
            "서울특별시 중구 예시로 1",
            "101호",
            "2027-02-01",
            "false",
            "수도, 인터넷",
            "VACANT",
            "합성 예시 설명",
            "합성 예시");
    JsonNode store = property(cookie, "예시상가");
    assertNumbers(store, "33", null, null, null, null, null);
    assertThat(texts(store))
        .containsExactly(
            "서울특별시 중구 예시로 2", "1층", null, "false", null, "TENANT_OCCUPIED", null, null);
    JsonNode house = property(cookie, "예시주택");
    assertNumbers(house, "84.5", null, null, "120", "95", "0");
    assertThat(texts(house))
        .containsExactly(
            "서울특별시 중구 예시로 3", null, "2027-03-15", "false", null, "OWNER_OCCUPIED", null, null);
  }

  protected void assertFormSaved(Cookie cookie, long batch, String form) throws Exception {
    if (form.startsWith("매물")) {
      assertCounts(cookie, batch, 3, 0, 0);
      assertExampleProperties(cookie);
      assertThat(count("customer")).isZero();
      return;
    }
    List<String> expected =
        form.equals("고객6")
            ? List.of(
                "예시고객 하나 010-0000-0001 false",
                "예시고객 둘 010-0000-0002 false",
                "예시고객 셋 010-0000-0003 false")
            : List.of("예시법인 02-000-0101 true", "예시개인 010-0000-0102 false");
    assertCounts(cookie, batch, expected.size(), 0, 0);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT concat_ws(' ', name, phone, is_corporation::text) FROM customer"
                    + " ORDER BY id",
                String.class))
        .isEqualTo(expected);
    assertThat(count("property")).isZero();
  }

  protected static int columns(String form) {
    return form.startsWith("매물") ? 16 : form.equals("고객7") ? 7 : 6;
  }

  protected static String type(String form) {
    return form.startsWith("매물") ? "PROPERTY" : "CUSTOMER";
  }

  @ParameterizedTest
  @CsvSource({"고객6,false", "고객6,true", "고객7,false", "고객7,true", "매물16,false", "매물16,true"})
  void 고객과_매물을_나눈_양식은_열이_저절로_연결되고_그대로_들어간다(String form, boolean inline) throws Exception {
    Cookie cookie = owner();
    long batch =
        imported(
            cookie,
            "나눈 양식.xlsx",
            oneSheetForm(form, inline ? Zip64Mode.Never : null),
            type(form),
            columns(form));
    assertFormSaved(cookie, batch, form);
  }

  @ParameterizedTest
  @ValueSource(strings = {"고객6", "고객7", "매물16"})
  void 이어_쓰기로_압축한_엑셀은_작은_파일로_올리면_형식_오류로_거절된다(String form) throws Exception {
    assertError(
        mockMvc.perform(
            uploadRequest(owner(), "자료.xlsx", oneSheetForm(form, Zip64Mode.Always), type(form))),
        ErrorCode.UNSUPPORTED_FILE_TYPE);
    assertThat(count("import_batch")).isZero();
  }

  private String chosenSheet(
      Cookie cookie, String type, String first, String second, String customerName)
      throws Exception {
    List<Object> customers = row("고객번호", customerName);
    List<Object> properties = row("매물번호", "매물명");
    byte[] book =
        xlsx(
            sheets(
                first,
                List.of(first.startsWith("고객") ? customers : properties, row("EX-1", "예시 하나")),
                second,
                List.of(second.startsWith("고객") ? customers : properties, row("EX-2", "예시 둘"))));
    long batch = uploadBatch(cookie, "두 시트.xlsx", book, type);
    return detail(cookie, batch).get("selectedSheetName").asString();
  }

  @Test
  void 두_시트는_이름과_이름_열이_양식과_같을_때만_종류로_고르고_아니면_앞_시트를_고른다() throws Exception {
    Cookie cookie = owner();
    assertThat(chosenSheet(cookie, "CUSTOMER", "고객", "매물", "고객명")).isEqualTo("고객");
    assertThat(chosenSheet(cookie, "PROPERTY", "고객", "매물", "고객명")).isEqualTo("매물");
    assertThat(chosenSheet(cookie, "CUSTOMER", "매물", "고객", "고객명")).isEqualTo("고객");
    assertThat(chosenSheet(cookie, "PROPERTY", "매물", "고객", "고객명")).isEqualTo("매물");
    assertThat(chosenSheet(cookie, "PROPERTY", "고객목록", "매물", "고객명")).isEqualTo("고객목록");
    assertThat(chosenSheet(cookie, "PROPERTY", "고객", "매물", "성명")).isEqualTo("고객");
    assertThat(chosenSheet(cookie, "CUSTOMER", "매물", "고객", "성명")).isEqualTo("매물");
  }

  protected void assertWrongSheetStops(Cookie cookie, long batch) throws Exception {
    String url = "/api/import-batches/" + batch;
    JsonNode suggestion =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet(url + "/mapping-suggestion", cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(suggestion.get("suggestedMappings")).isEmpty();
    var body = JsonNodeFactory.instance.objectNode().put("sourceSystem", "SAIRO");
    var mappings = body.putArray("mappings");
    suggestion
        .get("sourceColumns")
        .forEach(
            column ->
                mappings
                    .addObject()
                    .put("sourceColumn", column.get("name").asString())
                    .put("targetField", "EXTRA_INFO"));
    for (String content :
        List.of(body.toString(), "{\"sourceSystem\":\"SAIRO\",\"mappings\":[]}")) {
      assertFieldError(
          mockMvc.perform(jsonPutAs(url + "/mapping", content, cookie, batchVersion(batch))),
          "mappings",
          "REQUIRED");
    }
    assertError(mockMvc.perform(authedGet(url + "/preview", cookie)), ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(jsonPostAs(url + "/execute", "", cookie)), ErrorCode.INVALID_TRANSITION);
    assertThat(count("customer")).isZero();
    assertThat(count("property")).isZero();
  }

  private long wrongSheet(Cookie cookie, String type, String sheet) throws Exception {
    long batch = uploadBatch(cookie, "간편.xlsx", typedWorkbook(), type);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-batches/" + batch + "/sheet",
                "{\"sheetName\":\"" + sheet + "\"}",
                cookie,
                batchVersion(batch)))
        .andExpect(status().isOk());
    return batch;
  }

  @ParameterizedTest
  @CsvSource({"CUSTOMER,매물", "PROPERTY,고객"})
  void 종류와_다른_시트를_고르면_이름_열이_연결되지_않아_실행_전에_멈춘다(String type, String sheet) throws Exception {
    Cookie cookie = owner();
    assertWrongSheetStops(cookie, wrongSheet(cookie, type, sheet));
  }

  @ParameterizedTest
  @CsvSource({"CUSTOMER,매물,매물명,customerName,customer", "PROPERTY,고객,고객명,propertyName,property"})
  void 다른_시트의_이름_열을_사람이_직접_연결하면_서버는_막지_않고_저장한다(
      String type, String sheet, String column, String field, String table) throws Exception {
    Cookie cookie = owner();
    long batch = wrongSheet(cookie, type, sheet);
    confirmMapping(
        cookie,
        batch,
        "{\"sourceSystem\":\"SAIRO\",\"mappings\":[{\"sourceColumn\":\""
            + column
            + "\",\"targetField\":\""
            + field
            + "\"}]}");
    executeBatch(cookie, batch);
    assertCounts(cookie, batch, 3, 0, 0);
    assertThat(count(table)).isEqualTo(3);
  }

  private JsonNode failures(Cookie cookie, long batch) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/import-batches/" + batch + "/rows?outcome=FAILED", cookie))
                .andExpect(status().isOk())
                .andReturn())
        .get("rows");
  }

  private static void assertIssue(JsonNode row, int number, String label, String why, String fix) {
    assertThat(row.get("rowNumber").asInt()).isEqualTo(number);
    assertThat(row.get("issues")).hasSize(1);
    JsonNode issue = row.get("issues").get(0);
    assertThat(issue.get("fieldLabel").asString()).isEqualTo(label);
    assertThat(issue.get("message").asString()).startsWith(why);
    assertThat(issue.get("fix").asString()).contains(fix);
    assertThat(issue.get("correctable").asBoolean()).isTrue();
  }

  private void correct(Cookie cookie, long batch, int number, String field, String value)
      throws Exception {
    JsonNode corrected =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPutAs(
                        "/api/import-batches/" + batch + "/rows/" + number + "/correction",
                        "{\"values\":{\"" + field + "\":\"" + value + "\"}}",
                        cookie,
                        null))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(corrected.get("readyToRetry").asBoolean()).isTrue();
  }

  private void retry(Cookie cookie, long batch) throws Exception {
    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batch + "/retry-failed", "", cookie))
        .andExpect(status().isOk());
  }

  private Cookie owner() throws Exception {
    return cookieOf(newStaff(OfficeMembershipRole.OWNER));
  }

  @Test
  void 고객과_매물_시트를_함께_채운_한_파일은_고른_종류의_시트만_저장한다() throws Exception {
    Cookie cookie = owner();
    byte[] book = typedWorkbook();
    long customers = imported(cookie, "간편.xlsx", book, "CUSTOMER", 6);
    assertCounts(cookie, customers, 3, 0, 0);
    assertThat(count("customer")).isEqualTo(3);
    assertThat(count("property")).isZero();

    long properties = imported(cookie, "간편.xlsx", book, "PROPERTY", 16);
    assertCounts(cookie, properties, 3, 0, 0);
    assertThat(count("customer")).isEqualTo(3);
    assertExampleProperties(cookie);

    assertCounts(cookie, imported(cookie, "간편.xlsx", book, "CUSTOMER", 6), 0, 3, 0);
    assertCounts(cookie, imported(cookie, "간편.xlsx", book, "PROPERTY", 16), 0, 3, 0);
    assertThat(count("customer")).isEqualTo(3);
    assertThat(count("property")).isEqualTo(3);
  }

  @Test
  void 배포한_두_양식에_예시를_채워도_모든_열이_저절로_연결된다() throws Exception {
    Cookie cookie = owner();
    List<List<Object>> property =
        List.of(
            List.of(
                "EX-P003",
                "예시주택",
                "서울특별시 중구 예시로 3",
                "",
                84.5,
                "",
                "",
                120,
                95,
                "2027-03-15",
                "불가",
                0,
                "",
                "자가",
                "",
                ""));
    byte[] standard =
        filled(
            "standard",
            List.of(
                List.of(
                    "EX-C101",
                    "예시법인",
                    "예",
                    "02-000-0101",
                    "",
                    "sample101@example.com",
                    "고객이 법인인 경우"),
                List.of("EX-C102", "예시개인", "아니오", "010-0000-0102", "", "", "합성 예시")),
            property);
    byte[] simple =
        filled(
            "simple", List.of(List.of("EX-C003", "예시고객 셋", "010-0000-0003", "", "", "")), property);
    assertCounts(cookie, imported(cookie, "법인열.xlsx", standard, "CUSTOMER", 7), 2, 0, 0);
    assertCounts(cookie, imported(cookie, "법인열.xlsx", standard, "PROPERTY", 16), 1, 0, 0);
    assertCounts(cookie, imported(cookie, "간편.xlsx", simple, "CUSTOMER", 6), 1, 0, 0);
    assertCounts(cookie, imported(cookie, "간편.xlsx", simple, "PROPERTY", 16), 0, 1, 0);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT name || ' ' || is_corporation FROM customer ORDER BY id", String.class))
        .containsExactly("예시법인 true", "예시개인 false", "예시고객 셋 false");
  }

  @Test
  void 예시_CSV_파일은_모든_줄이_제_칸에_들어간다() throws Exception {
    Cookie cookie = owner();
    assertCounts(cookie, imported(cookie, "고객.csv", csvFile(CUSTOMER_CSV), "CUSTOMER", 6), 3, 0, 0);
    assertCounts(
        cookie, imported(cookie, "법인.csv", csvFile(CORPORATION_CSV), "CUSTOMER", 7), 2, 0, 0);
    assertCounts(
        cookie, imported(cookie, "매물.csv", csvFile(PROPERTY_CSV), "PROPERTY", 16), 3, 0, 0);
    assertExampleProperties(cookie);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT concat_ws('|', name, phone, secondary_phone, email, memo) FROM customer"
                    + " ORDER BY id",
                String.class))
        .containsExactly(
            "예시고객 하나|010-0000-0001|sample1@example.com|합성 예시",
            "예시고객 둘|010-0000-0002|02-000-0002|합성 예시",
            "예시고객 셋|010-0000-0003",
            "예시법인|02-000-0101|sample101@example.com|고객이 법인인 경우",
            "예시개인|010-0000-0102|합성 예시");
  }

  @Test
  void 실패_예시는_틀린_줄만_실패하고_고쳐서_다시_처리해도_두_번_들어가지_않는다() throws Exception {
    Cookie cookie = owner();
    byte[] file = csvFile(FAILING_CSV);
    long batch = imported(cookie, "실패.csv", file, "CUSTOMER", 6);
    assertCounts(cookie, batch, 1, 0, 2);
    JsonNode failed = failures(cookie, batch);
    assertThat(failed).hasSize(2);
    assertIssue(failed.get(0), 3, "고객명", "필수 값이 비어 있습니다.", "'고객명' 칸이 비어 있습니다.");
    assertIssue(failed.get(1), 4, "연락처", "앞자리 0이 빠진 휴대전화 번호로 보이", "올바른 번호로 고치고");

    correct(cookie, batch, 3, "customerName", "예시고객 이름");
    correct(cookie, batch, 4, "customerPhone", "010-0000-0203");
    retry(cookie, batch);
    assertCounts(cookie, batch, 3, 0, 0);
    mockMvc.perform(jsonPostAs("/api/import-batches/" + batch + "/retry-failed", "", cookie));
    imported(cookie, "실패.csv", file, "CUSTOMER", 6);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT name || ' ' || phone FROM customer ORDER BY phone", String.class))
        .containsExactly("예시고객 정상 010-0000-0201", "예시고객 이름 010-0000-0202", "예시고객 번호 010-0000-0203");
  }

  @Test
  void 입주협의와_입주가능일을_함께_적은_줄만_실패하고_안내대로_고치면_저장된다() throws Exception {
    Cookie cookie = owner();
    byte[] file =
        csvFile(
            PROPERTY_CSV
                + "EX-P004,예시빌라 102호,서울특별시 중구 예시로 1,102호,59.9,12.1,72,,,2027-02-01,가능,70000,"
                + "\"수도, 인터넷\",공실,합성 예시 설명,합성 예시\n");
    long batch = imported(cookie, "매물.csv", file, "PROPERTY", 16);
    assertCounts(cookie, batch, 3, 0, 1);
    JsonNode failed = failures(cookie, batch);
    assertThat(failed).hasSize(1);
    assertIssue(
        failed.get(0),
        5,
        "입주 가능일",
        "입주일 협의이면 입주 가능일을 함께 쓸 수 없습니다.",
        "입주일 협의 가능 여부를 아니오로 바꾸거나 입주 가능일을 비워 주세요.");

    correct(cookie, batch, 5, "moveInNegotiable", "아니오");
    retry(cookie, batch);
    assertCounts(cookie, batch, 4, 0, 0);
    assertThat(count("property")).isEqualTo(4);
    JsonNode fixed = property(cookie, "예시빌라 102호");
    assertNumbers(fixed, "59.9", "12.1", "72", null, null, "70000");
    assertThat(texts(fixed).subList(2, 6))
        .containsExactly("2027-02-01", "false", "수도, 인터넷", "VACANT");
    assertExampleProperties(cookie);
  }
}
