package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.export.standard-workbooks-enabled=true",
      "sairo.migration.new-fields-enabled=false"
    })
class StandardWorkbookOnlyIntegrationTest extends ExportIntegrationTestBase {

  private static final String BOOK = "reimport/SAIRO-1.xlsx";

  @Test
  void 표준_파일만_켜면_고객과_매물_시트만_더하고_다른_사무소로_다시_가져올_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    insertCustomer(office, manager, "합성고객");
    long archived = insertCustomer(office, manager, "보관고객");
    insertCustomer(other.office().getId(), other.membership().getId(), "타사합성");
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);
    long property = createProperty(cookie, "합성매물", categoryIdOf("APARTMENT"));
    insertOffer(property, "MONTHLY", "AVAILABLE", null, 0L, 990000L);

    grantStepUp(cookie);
    long id = createExport(cookie, "{\"scope\":\"FULL\"}");
    assertThat(exportStatus(id)).isEqualTo("COMPLETED");
    Map<String, byte[]> files = unzipExport(id);

    assertThat(files.keySet().stream().filter(name -> name.startsWith("re")))
        .containsExactlyInAnyOrder("relations.csv", BOOK);
    JsonNode manifest = JsonMapper.builder().build().readTree(files.get("manifest.json"));
    assertThat(manifest.has("workbooksV2")).isFalse();
    JsonNode counts = manifest.get("standardWorkbooks").get("counts");
    assertThat(counts.get("customer.written").asInt()).isOne();
    assertThat(counts.get("customer.excluded.archived").asInt()).isOne();
    assertThat(counts.get("property.written").asInt()).isOne();

    byte[] book = files.get(BOOK);
    assertThat(
            SpreadsheetParser.parse(book, "s.xlsx", "고객").find("고객").orElseThrow().rows().stream()
                .map(row -> row.cell(1)))
        .containsExactly("합성고객");
    Cookie receiver = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (String outcome : List.of("succeeded", "skippedDuplicate")) {
      assertThat(bringBack(receiver, book, "CUSTOMER", 7).get(outcome).asInt()).isOne();
      assertThat(bringBack(receiver, book, "PROPERTY", 16).get(outcome).asInt()).isOne();
    }
    assertError(
        mockMvc.perform(jsonPostAs("/api/import-relations/preview", "{}", receiver)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(unzipExport(createExport(cookie, tablesBody("CUSTOMER", "PROPERTY"))))
        .doesNotContainKey(BOOK);
  }

  private JsonNode bringBack(Cookie cookie, byte[] book, String type, int columns)
      throws Exception {
    long id = uploadBatch(cookie, "standard.xlsx", book, type);
    String path = "/api/import-batches/" + id;
    JsonNode suggestion =
        body(
            mockMvc
                .perform(authedGet(path + "/mapping-suggestion", cookie))
                .andExpect(status().isOk()));
    var selected = JsonNodeFactory.instance.objectNode().put("sourceSystem", "SAIRO");
    var mappings = selected.putArray("mappings");
    for (JsonNode match : suggestion.get("suggestedMappings")) {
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
}
