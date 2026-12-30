package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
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
    mockMvc
        .perform(
            jsonPutAs(
                path + "/sheet", "{\"sheetName\":\"" + sheet + "\"}", cookie, batchVersion(id)))
        .andExpect(status().isOk());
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
