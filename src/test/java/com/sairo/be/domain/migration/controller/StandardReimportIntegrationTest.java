package com.sairo.be.domain.migration.controller;

import static com.sairo.be.domain.migration.ImportWorkbookFixture.filled;
import static com.sairo.be.domain.migration.ImportWorkbookFixture.template;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

@IntegrationTest
@TestPropertySource(properties = "sairo.export.standard-workbooks-enabled=true")
class StandardReimportIntegrationTest extends ExportIntegrationTestBase {

  private JsonNode bringBack(Cookie cookie, byte[] book, String type, String sheet, int columns)
      throws Exception {
    long id = uploadBatch(cookie, "standard.xlsx", book, type);
    String path = "/api/import-batches/" + id;
    assertThat(detail(cookie, id).get("selectedSheetName").asString()).isEqualTo(sheet);
    var suggestion =
        body(
            mockMvc
                .perform(authedGet(path + "/mapping-suggestion", cookie))
                .andExpect(status().isOk()));
    var selected = JsonNodeFactory.instance.objectNode().put("sourceSystem", "SAIRO");
    var mappings = selected.putArray("mappings");
    for (var match : suggestion.get("suggestedMappings")) {
      mappings
          .addObject()
          .put("sourceColumn", match.get("sourceColumn").asString())
          .put("targetField", match.get("targetField").asString());
    }
    assertThat(mappings.size()).isEqualTo(columns);
    confirmMapping(cookie, id, selected.toString());
    mockMvc.perform(authedGet(path + "/preview", cookie)).andExpect(status().isOk());
    executeBatch(cookie, id);
    return detail(cookie, id).get("counts");
  }

  @ParameterizedTest
  @ValueSource(strings = {"simple", "standard"})
  void 두_양식에서_단독_시트별로_저장하고_같은_자료는_건너뛴다(String variant) throws Exception {
    var target = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(target);
    boolean simple = variant.equals("simple");
    List<Object> customer =
        simple
            ? List.of("0008", "합성고객", "01000000000", "", "", "합성메모")
            : List.of("0008", "합성고객", "아니오", "01000000000", "", "", "합성메모");
    byte[] customers = filled(variant, List.of(customer), List.of());
    byte[] properties =
        filled(
            variant,
            List.of(),
            List.of(List.of("0008", "합성매물", "", "", 32.5, "", "", "", "", "", "아니오", 0)));
    for (String outcome : List.of("succeeded", "skippedDuplicate")) {
      assertThat(
              bringBack(cookie, customers, "CUSTOMER", "고객", customer.size()).get(outcome).asInt())
          .isOne();
      assertThat(bringBack(cookie, properties, "PROPERTY", "매물", 16).get(outcome).asInt()).isOne();
    }
    long office = target.office().getId();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id=? AND NOT is_corporation AND"
                    + " phone='010-0000-0000' AND memo='합성메모'",
                Long.class,
                office))
        .isOne();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id=? AND exclusive_area_sqm=32.5 AND"
                    + " maintenance_fee_amount=0",
                Long.class,
                office))
        .isOne();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT source_type FROM import_record_link WHERE office_id=? AND source_id='0008'",
                String.class,
                office))
        .containsExactlyInAnyOrder("CUSTOMER", "PROPERTY");
  }

  @Test
  void 기존_법인에_공란이나_법인열_없는_양식을_다시_가져와도_기존값을_보존한다() throws Exception {
    var target = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(target);
    var original =
        filled("standard", List.of(List.of("001", "합성법인", "예", "01000000000")), List.of());
    var blank = filled("standard", List.of(List.of("001", "합성법인", " ")), List.of());
    var simple = filled("simple", List.of(List.of("002", "합성법인", "01000000000")), List.of());
    assertThat(bringBack(cookie, original, "CUSTOMER", "고객", 7).get("succeeded").asInt()).isOne();
    assertThat(
            bringBack(cookie, blank, "CUSTOMER", "고객", 7)
                .get("skippedByReason")
                .get("alreadyImported")
                .asInt())
        .isOne();
    assertThat(
            bringBack(cookie, simple, "CUSTOMER", "고객", 6)
                .get("skippedByReason")
                .get("duplicateExisting")
                .asInt())
        .isOne();
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT is_corporation FROM customer WHERE office_id=?",
                Boolean.class,
                target.office().getId()))
        .containsExactly(true);
  }

  @Test
  void 빈_양식은_저장하지_않고_이름이_빠진_행은_실패로_집계한다() throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    mockMvc
        .perform(uploadRequest(cookie, "blank.xlsx", template("simple"), "CUSTOMER"))
        .andExpect(status().isBadRequest());
    assertThat(count("import_batch")).isZero();
    var unnamed = filled("simple", List.of(List.of("01", " ")), List.of(List.of("02", " ")));
    assertThat(bringBack(cookie, unnamed, "CUSTOMER", "고객", 6).get("failed").asInt()).isOne();
    assertThat(bringBack(cookie, unnamed, "PROPERTY", "매물", 16).get("failed").asInt()).isOne();
    assertThat(count("import_record_link")).isZero();
  }

  @Test
  void 전체_회수의_두_시트를_빈_사무소로_가져오고_같은_자료를_재실행해도_한_건씩이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    var cookie = cookieOf(owner);
    long id = insertCustomer(owner.office().getId(), owner.membership().getId(), "합성고객");
    insertCustomer(other.office().getId(), other.membership().getId(), "타사합성");
    jdbcTemplate.update("UPDATE customer SET phone='010-0000-0000',memo='=2+3' WHERE id=?", id);
    long property = createProperty(cookie, "합성매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET common_area_sqm=NULL,maintenance_fee_amount=120000 WHERE id=?",
        property);
    grantStepUp(cookie);
    var files = unzipExport(createExport(cookie, "{\"scope\":\"FULL\"}"));
    String path = "reimport/SAIRO-1.xlsx";
    assertThat(files).containsKeys(path, "data/customer.csv", "data/property.csv", "manifest.json");
    assertThat(new String(files.get("manifest.json"), StandardCharsets.UTF_8))
        .contains("standardWorkbooks", "customer.written", "property.written", path);
    byte[] book = files.get(path);
    var parsed = SpreadsheetParser.parse(book, "standard.xlsx", "고객");
    assertThat(parsed.sheets()).hasSize(2);
    var customers = parsed.find("고객").orElseThrow().rows();
    assertThat(customers).hasSize(1);
    assertThat(customers.getFirst().cell(3)).isEqualTo("010-0000-0000");
    assertThat(customers.getFirst().cell(6)).isEqualTo("=2+3");
    var target = newStaff(OfficeMembershipRole.OWNER);
    var receiver = cookieOf(target);
    for (int run = 0; run < 2; run++) {
      var customerCounts = bringBack(receiver, book, "CUSTOMER", "고객", 7);
      var propertyCounts = bringBack(receiver, book, "PROPERTY", "매물", 16);
      String field = run == 0 ? "succeeded" : "skippedDuplicate";
      assertThat(customerCounts.get(field).asInt()).isOne();
      assertThat(propertyCounts.get(field).asInt()).isOne();
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM customer WHERE office_id=? AND memo='=2+3'",
                Long.class,
                target.office().getId()))
        .isOne();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property WHERE office_id=? AND common_area_sqm IS NULL AND"
                    + " maintenance_fee_amount=120000",
                Long.class,
                target.office().getId()))
        .isOne();
    assertThat(unzipExport(createExport(cookie, tablesBody("CUSTOMER")))).doesNotContainKey(path);
  }
}
